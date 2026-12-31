#include "usb_direct_engine.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>

#if defined(__linux__) || defined(__ANDROID__)
#include <cerrno>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <sys/resource.h>
#define UE_HAS_USBDEVFS 1
#else
#define UE_HAS_USBDEVFS 0
#endif

namespace usb_exclusive {

namespace {

// USB Audio Class standard requests
constexpr uint8_t UAC1_SET_CUR = 0x01;
constexpr uint8_t UAC1_GET_CUR = 0x81;
constexpr uint8_t UAC1_GET_MIN = 0x82;
constexpr uint8_t UAC1_GET_MAX = 0x83;
constexpr uint8_t UAC1_GET_RES = 0x84;

// UAC2 规范 Table A-14：方向仅由 bmRequestType bit 7 决定（OUT=0x21 / IN=0xA1），
// bRequest 固定为 CUR=0x01、RANGE=0x02（不可沿用 UAC1 的 0x81/0x82，否则标准 UAC2 DAC 直接 STALL/-EPIPE）。
constexpr uint8_t UAC2_CS_CUR = 0x01;
constexpr uint8_t UAC2_CS_GET_CUR = 0x01;
constexpr uint8_t UAC2_CS_GET_RANGE = 0x02;

constexpr uint8_t UAC_CS_SAM_FREQ_CONTROL = 0x01;
constexpr uint8_t UAC_FU_MUTE_CONTROL = 0x01;
constexpr uint8_t UAC_FU_VOLUME_CONTROL = 0x02;

constexpr uint8_t USB_REQ_TYPE_OUT_CLASS_IFACE = 0x21;
constexpr uint8_t USB_REQ_TYPE_IN_CLASS_IFACE = 0xA1;
constexpr uint8_t USB_REQ_TYPE_OUT_CLASS_EP = 0x22;
constexpr uint8_t USB_REQ_TYPE_IN_CLASS_EP = 0xA2;

constexpr size_t kNumOutUrbs = 8;
constexpr size_t kPacketsPerUrbHs = 8; // 1ms per URB at High-Speed microframes
constexpr size_t kPacketsPerUrbFs = 4; // 4ms per URB at Full-Speed frames

} // namespace

UsbDirectEngine::~UsbDirectEngine() {
    close();
}

void UsbDirectEngine::setDisconnectCallback(DisconnectCallback cb) {
    std::lock_guard<std::mutex> lock(cbMutex_);
    disconnectCb_ = std::move(cb);
}

std::string UsbDirectEngine::lastError() const {
    std::lock_guard<std::mutex> lock(errMutex_);
    return lastError_;
}

void UsbDirectEngine::setLastError(const std::string& msg) {
    std::lock_guard<std::mutex> lock(errMutex_);
    lastError_ = msg;
    UE_LOGE("UsbDirect: %s", msg.c_str());
}

void UsbDirectEngine::notifyDisconnected(int32_t code) {
    bool expected = false;
    if (!disconnected_.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
        return;
    }
    DisconnectCallback cb;
    {
        std::lock_guard<std::mutex> lock(cbMutex_);
        cb = disconnectCb_;
    }
    if (cb) cb(code);
}

UsbDirectProbeResult UsbDirectEngine::probeDescriptors(const uint8_t* rawDesc, size_t descLen) {
    UsbDirectProbeResult res;
    UacDeviceTopology topo;
    if (!parseUacDescriptors(rawDesc, descLen, topo)) {
        res.status = static_cast<int32_t>(EngineStatus::ERR_INVALID_ARG);
        return res;
    }
    res.status = 0;
    res.uacVersion = topo.uacVersion;
    res.numAltSettings = static_cast<int32_t>(topo.streamingAlts.size());
    res.clockSourceId = topo.defaultClockSourceId();
    if (const auto* fu = topo.findBestVolumeFeatureUnit()) {
        res.featureUnitId = fu->unitId;
        res.hasHwVolume = fu->supportsMasterVolume || fu->supportsChannelVolume;
        res.hasHwMute = fu->supportsMasterMute || fu->supportsChannelMute;
    }
    return res;
}

const UacAltSetting* UsbDirectEngine::selectBestAlt(
    const UacDeviceTopology& topo,
    int32_t channels,
    int32_t bitDepth,
    uint32_t targetRate,
    bool wantRawDsd
) const {
    const UacAltSetting* best = nullptr;
    int bestScore = -1000;

    for (const auto& alt : topo.streamingAlts) {
        if (wantRawDsd) {
            if (!alt.isRawDsd) continue;
        } else {
            if (!alt.isPcm) continue;
        }
        if (alt.channels != channels) continue;
        if (alt.uacVersion == 1 && !alt.supportsUac1Rate(targetRate)) continue;

        int score = 0;
        if (alt.uacVersion == 2) score += 20;
        if (alt.isAsyncOut()) score += 10;
        if (alt.epFeedbackAddress != 0) score += 10;

        if (!wantRawDsd) {
            if (alt.bitResolution == bitDepth) {
                score += 100;
            } else if (alt.bitResolution > bitDepth) {
                // 允许无损高位深容器承载低位深 PCM（如 24bit 放入 32bit slot，低位补 0，绝不截断！）
                score += 60 - (alt.bitResolution - bitDepth);
            } else {
                // 拒绝会截断位深的 altsetting
                continue;
            }
        } else {
            if (alt.subslotSize == 4 && alt.bitResolution == 32) score += 100;
        }

        if (score > bestScore) {
            bestScore = score;
            best = &alt;
        }
    }
    return best;
}

UsbDirectOpenResult UsbDirectEngine::open(
    int32_t usbFd,
    const uint8_t* rawDesc,
    size_t descLen,
    int32_t sampleRateOrDsdRate,
    int32_t bitDepth,
    int32_t channelCount,
    bool isDsd,
    bool preferNativeDsd,
    bool dsdLsbFirst
) {
    close();
    UsbDirectOpenResult result;

#if !UE_HAS_USBDEVFS
    (void)usbFd; (void)rawDesc; (void)descLen;
    (void)sampleRateOrDsdRate; (void)bitDepth; (void)channelCount;
    (void)isDsd; (void)preferNativeDsd; (void)dsdLsbFirst;
    setLastError("Current platform does not support Linux usbdevfs");
    result.status = static_cast<int32_t>(EngineStatus::ERR_OPEN_FAILED);
    return result;
#else
    if (usbFd < 0 || !rawDesc || descLen < 4 || sampleRateOrDsdRate <= 0 || channelCount <= 0) {
        setLastError("Invalid arguments for UsbDirectEngine::open");
        result.status = static_cast<int32_t>(EngineStatus::ERR_INVALID_ARG);
        return result;
    }

    std::lock_guard<std::mutex> lock(apiMutex_);
    // 每次开流重置 USBDAC 风格审计锁存（欠载/丢帧是「整条流」标志，切歌才重新计数）
    clockVerified_.store(false, std::memory_order_release);
    payloadAudited_.store(false, std::memory_order_release);
    lostFramesLatched_.store(false, std::memory_order_release);
    lostFrameCount_.store(0, std::memory_order_release);
    underrunCount_.store(0, std::memory_order_release);
    transferErrors_.store(0, std::memory_order_release);
    payloadBytes_.store(0, std::memory_order_release);
    lastFeedbackMs_.store(0, std::memory_order_release);
    startupVolumeApplied_.store(false, std::memory_order_release);
    flushRequested_.store(false, std::memory_order_release);
    volumeRestoreNeeded_ = false;
    originalVolumeDbX256_ = 0;
    currentVolumeDbX256_ = 0;
    if (!parseUacDescriptors(rawDesc, descLen, topology_)) {
        setLastError("Failed to parse USB Audio Class (UAC1/UAC2) descriptors");
        result.status = static_cast<int32_t>(EngineStatus::ERR_INVALID_ARG);
        return result;
    }

    // 决定 DSD 传输模式与目标硬件采样率
    uint32_t targetRate = static_cast<uint32_t>(sampleRateOrDsdRate);
    int32_t effectiveBitDepth = bitDepth;
    DsdTransferMode mode = DsdTransferMode::NONE;
    const UacAltSetting* chosen = nullptr;

    if (isDsd) {
        if (preferNativeDsd) {
            const uint32_t nativeRate = static_cast<uint32_t>(sampleRateOrDsdRate) / 32u;
            chosen = selectBestAlt(topology_, channelCount, 32, nativeRate, /*wantRawDsd=*/true);
            if (chosen) {
                mode = DsdTransferMode::NATIVE_DSD;
                targetRate = nativeRate;
                effectiveBitDepth = 32;
            }
        }
        if (!chosen) {
            // 自动无损降级为 DoP v1.1（需 >= 24bit PCM altsetting）
            const uint32_t dopRate = static_cast<uint32_t>(sampleRateOrDsdRate) / 16u;
            chosen = selectBestAlt(topology_, channelCount, 24, dopRate, /*wantRawDsd=*/false);
            if (chosen) {
                mode = DsdTransferMode::DOP;
                targetRate = dopRate;
                effectiveBitDepth = chosen->bitResolution;
            } else {
                setLastError("DAC does not expose compatible Native DSD or 24/32-bit DoP altsetting");
                result.status = static_cast<int32_t>(EngineStatus::ERR_UNSUPPORTED_DSD);
                return result;
            }
        }
    } else {
        chosen = selectBestAlt(topology_, channelCount, bitDepth, targetRate, /*wantRawDsd=*/false);
        if (!chosen) {
            setLastError("DAC has no PCM altsetting matching requested rate/bitDepth/channels");
            result.status = static_cast<int32_t>(EngineStatus::ERR_UNSUPPORTED_RATE);
            return result;
        }
        effectiveBitDepth = chosen->bitResolution;
    }

    fd_ = usbFd;
    disconnected_.store(false, std::memory_order_release);
    activeAlt_ = *chosen;
    channels_ = static_cast<uint32_t>(channelCount);
    inputBitDepth_ = static_cast<uint32_t>(bitDepth);
    isDsd_ = isDsd;
    dsdLsbFirst_ = dsdLsbFirst;
    dsdMode_ = mode;
    dsdPacker_.reset();

    // 从内核 snd-usb-audio 夺取 AudioControl 与 AudioStreaming 接口
    acClaimed_ = claimInterfaceDetach(topology_.audioControlInterface);
    asClaimed_ = claimInterfaceDetach(activeAlt_.interfaceNumber);
    if (!asClaimed_) {
        setLastError("USBDEVFS_DISCONNECT_CLAIM failed on AudioStreaming interface");
        // 关键：即使夺取失败，AudioControl 可能已被单独 claim，必须完整归还内核驱动
        releaseClaimedLocked();
        result.status = static_cast<int32_t>(EngineStatus::ERR_CLAIM_FAILED);
        return result;
    }

    // 切换至目标 Alternate Setting
    if (!setInterfaceAlt(activeAlt_.interfaceNumber, activeAlt_.altSetting)) {
        setLastError("Failed to set USB alternate setting");
        releaseClaimedLocked();
        result.status = static_cast<int32_t>(EngineStatus::ERR_CLAIM_FAILED);
        return result;
    }

    // 设定并回读校验 DAC 硬件时钟（probe-request-verify）
    uint32_t verifiedRate = 0;
    bool clockOk = false;
    if (activeAlt_.uacVersion == 2 && activeAlt_.clockSourceId != 0) {
        clockOk = setAndVerifyClockUac2(
            topology_.audioControlInterface,
            activeAlt_.clockSourceId,
            targetRate,
            verifiedRate
        );
    } else {
        clockOk = setAndVerifyClockUac1(activeAlt_.epOutAddress, targetRate, verifiedRate);
    }

    if (!clockOk || verifiedRate != targetRate) {
        setLastError("DAC clock SET_CUR/GET_CUR verify failed: requested=" +
                     std::to_string(targetRate) + "Hz, readback=" + std::to_string(verifiedRate) + "Hz");
        // 关键修复：SET_CUR/GET_CUR 校验失败时也必须把接口还给内核 snd-usb-audio，
        // 否则 USB 音频设备会长期处于「被 App 夺走但驱动未绑定」状态，导致开启独占后
        // 所有音频文件都无法通过任何路线播放（含系统播放回退）。
        releaseClaimedLocked();
        result.status = static_cast<int32_t>(EngineStatus::ERR_UNSUPPORTED_RATE);
        return result;
    }

    activeSampleRate_ = verifiedRate;
    // USBDAC BitPerfectBlocker.CLOCK_UNVERIFIED 的对照：只有 SET_CUR/GET_CUR 回读一致才算已验证
    clockVerified_.store(true, std::memory_order_release);

    // 计算标称每包采样帧数（UAC2 HS: 8000 微帧/秒；UAC1 FS: 1000 帧/秒）
    packetsPerMs_ = (activeAlt_.uacVersion == 2 && activeAlt_.epOutInterval <= 4)
        ? (8u >> (activeAlt_.epOutInterval - 1))
        : 1u;
    if (packetsPerMs_ == 0) packetsPerMs_ = 1u;
    samplesPerPacketNominal_ = static_cast<double>(activeSampleRate_) / (1000.0 * static_cast<double>(packetsPerMs_));
    samplesPerPacketCurrent_.store(samplesPerPacketNominal_, std::memory_order_release);
    sampleFracAccum_ = 0.0;

    // 探测 Feature Unit 硬件音量能力，并按 USBDAC StartupVolume.Attenuate(-40dB) 安全起播
    if (const auto* fu = topology_.findBestVolumeFeatureUnit()) {
        activeFu_ = *fu;
        hasActiveFu_ = true;
        probeHardwareVolume(fu, result);
        if (result.volumeCurValid) {
            currentVolumeDbX256_ = result.curDbX256;
            originalVolumeDbX256_ = result.curDbX256;
        }
        applyStartupVolumeLocked(result);
    }

    // 针对高码率自动扩容环形缓冲（约 0.5 秒余量，上限 4 MiB），防止 384k/768kHz 或 DSD256/512 断播爆音
    const size_t bytesPerSec = static_cast<size_t>(activeSampleRate_) * channels_ * activeAlt_.subslotSize;
    const size_t targetCap = std::min<size_t>(4u * 1024u * 1024u, std::max<size_t>(1024u * 1024u, bytesPerSec));
    if (ring_.capacity() < targetCap) {
        ring_.resize(targetCap);
    } else {
        ring_.clear();
    }

    result.status = 0;
    result.actualSampleRate = static_cast<int32_t>(verifiedRate);
    result.actualBitDepth = effectiveBitDepth;
    result.actualDsdMode = static_cast<int32_t>(dsdMode_);
    result.hasHwVolume = hwVolSupported_;
    result.hasHwMute = hwMuteSupported_;
    result.minDbX256 = minDbX256_;
    result.maxDbX256 = maxDbX256_;
    result.altSetting = activeAlt_.altSetting;
    result.epOut = activeAlt_.epOutAddress;
    result.epFeedback = activeAlt_.epFeedbackAddress;
    result.uacVersion = activeAlt_.uacVersion;

    UE_LOGI(
        "UsbDirect opened | UAC%d iface=%u alt=%u epOut=0x%02x epFb=0x%02x | rate=%uHz | slot=%uB/%ubits | dsdMode=%d | hwVol=%d",
        activeAlt_.uacVersion, activeAlt_.interfaceNumber, activeAlt_.altSetting,
        activeAlt_.epOutAddress, activeAlt_.epFeedbackAddress,
        verifiedRate, activeAlt_.subslotSize, activeAlt_.bitResolution,
        result.actualDsdMode, hwVolSupported_ ? 1 : 0
    );
    return result;
#endif
}

bool UsbDirectEngine::controlTransfer(
    uint8_t requestType,
    uint8_t request,
    uint16_t value,
    uint16_t index,
    uint8_t* data,
    uint16_t length,
    int32_t timeoutMs
) {
#if !UE_HAS_USBDEVFS
    (void)requestType; (void)request; (void)value; (void)index;
    (void)data; (void)length; (void)timeoutMs;
    return false;
#else
    if (fd_ < 0) return false;
    struct usbdevfs_ctrltransfer ctrl{};
    ctrl.bRequestType = requestType;
    ctrl.bRequest = request;
    ctrl.wValue = value;
    ctrl.wIndex = index;
    ctrl.wLength = length;
    ctrl.timeout = static_cast<unsigned int>(timeoutMs);
    ctrl.data = data;
    const int rc = ioctl(fd_, USBDEVFS_CONTROL, &ctrl);
    if (rc < 0) {
        // controlTransfer 在持有 apiMutex_ 时调用，绝不在此同步触发可能重入 close() 的 disconnectCb_
        if (errno == ENODEV || errno == ESHUTDOWN) {
            disconnected_.store(true, std::memory_order_release);
        }
        UE_LOGW("USB control transfer failed: reqType=0x%02x req=0x%02x val=0x%04x idx=0x%04x errno=%d",
                requestType, request, value, index, errno);
        return false;
    }
    return true;
#endif
}

bool UsbDirectEngine::claimInterfaceDetach(uint8_t iface) {
#if !UE_HAS_USBDEVFS
    (void)iface;
    return false;
#else
    if (fd_ < 0) return false;
    struct usbdevfs_disconnect_claim dc{};
    dc.interface = iface;
    dc.flags = 0; // 总是分离内核 snd-usb-audio 驱动以获取全局独占
    std::strncpy(dc.driver, "snd-usb-audio", sizeof(dc.driver) - 1);
    if (ioctl(fd_, USBDEVFS_DISCONNECT_CLAIM, &dc) == 0) {
        return true;
    }
    // 部分旧内核或尚未绑定驱动时回退普通 CLAIMINTERFACE
    unsigned int ifno = iface;
    if (ioctl(fd_, USBDEVFS_CLAIMINTERFACE, &ifno) == 0) {
        return true;
    }
    UE_LOGE("Claim interface %u failed: errno=%d", iface, errno);
    return false;
#endif
}

void UsbDirectEngine::releaseClaimedLocked() {
    if (fd_ < 0) return;
    // USBDAC HandBack.RESTORE_ORIGINAL：交还接口前先把启动保护时压低的硬件音量还给用户
    restoreStartupVolumeLocked();
    if (asClaimed_) {
        // Altsetting 归 0 让 DAC 进入空闲态，无残留爆音
        setInterfaceAlt(activeAlt_.interfaceNumber, 0);
        releaseInterfaceReattach(activeAlt_.interfaceNumber);
        asClaimed_ = false;
    }
    if (acClaimed_) {
        releaseInterfaceReattach(topology_.audioControlInterface);
        acClaimed_ = false;
    }
    // 注意：fd 由 Kotlin UsbDeviceConnection.close() 统一关闭，这里不重复 close(fd_)!
    fd_ = -1;
}

void UsbDirectEngine::releaseInterfaceReattach(uint8_t iface) {
#if UE_HAS_USBDEVFS
    if (fd_ < 0) return;
    unsigned int ifno = iface;
    ioctl(fd_, USBDEVFS_RELEASEINTERFACE, &ifno);

    // 归还给内核驱动，确保系统声音与其它 App 立即可重新使用该 USB DAC
    struct usbdevfs_ioctl cmd{};
    cmd.ifno = iface;
    cmd.ioctl_code = USBDEVFS_CONNECT;
    cmd.data = nullptr;
    ioctl(fd_, USBDEVFS_IOCTL, &cmd);
#else
    (void)iface;
#endif
}

bool UsbDirectEngine::setInterfaceAlt(uint8_t iface, uint8_t alt) {
#if !UE_HAS_USBDEVFS
    (void)iface; (void)alt;
    return false;
#else
    if (fd_ < 0) return false;
    struct usbdevfs_setinterface setif{};
    setif.interface = iface;
    setif.altsetting = alt;
    if (ioctl(fd_, USBDEVFS_SETINTERFACE, &setif) < 0) {
        UE_LOGE("USBDEVFS_SETINTERFACE(%u, %u) failed: errno=%d", iface, alt, errno);
        return false;
    }
    return true;
#endif
}

bool UsbDirectEngine::setAndVerifyClockUac2(
    uint8_t acIface,
    uint8_t clockId,
    uint32_t targetRate,
    uint32_t& verifiedRate
) {
    uint8_t buf[4]{};
    write_u32_le(buf, targetRate);
    const uint16_t wValue = static_cast<uint16_t>(UAC_CS_SAM_FREQ_CONTROL << 8);
    const uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(clockId) << 8) | acIface);

    if (!controlTransfer(USB_REQ_TYPE_OUT_CLASS_IFACE, UAC2_CS_CUR, wValue, wIndex, buf, 4)) {
        return false;
    }
    std::memset(buf, 0, sizeof(buf));
    if (!controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC2_CS_GET_CUR, wValue, wIndex, buf, 4)) {
        return false;
    }
    verifiedRate = read_u32_le(buf);
    return true;
}

bool UsbDirectEngine::setAndVerifyClockUac1(
    uint8_t epOut,
    uint32_t targetRate,
    uint32_t& verifiedRate
) {
    uint8_t buf[3]{};
    write_u24_le(buf, targetRate);
    const uint16_t wValue = static_cast<uint16_t>(UAC_CS_SAM_FREQ_CONTROL << 8);
    const uint16_t wIndex = epOut;

    if (!controlTransfer(USB_REQ_TYPE_OUT_CLASS_EP, UAC1_SET_CUR, wValue, wIndex, buf, 3)) {
        return false;
    }
    std::memset(buf, 0, sizeof(buf));
    if (!controlTransfer(USB_REQ_TYPE_IN_CLASS_EP, UAC1_GET_CUR, wValue, wIndex, buf, 3)) {
        return false;
    }
    verifiedRate = read_u24_le(buf);
    return true;
}

void UsbDirectEngine::probeHardwareVolume(const UacFeatureUnit* fu, UsbDirectOpenResult& out) {
    hwVolSupported_ = false;
    hwMuteSupported_ = false;
    if (!fu) return;

    const uint8_t ch = fu->supportsMasterVolume ? 0 : 1;
    const uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(fu->unitId) << 8) | fu->interfaceNumber);
    const uint16_t volValue = static_cast<uint16_t>((UAC_FU_VOLUME_CONTROL << 8) | ch);

    if (fu->supportsMasterVolume || fu->supportsChannelVolume) {
        if (fu->uacVersion == 2) {
            uint8_t range[8]{};
            if (controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC2_CS_GET_RANGE, volValue, wIndex, range, sizeof(range))) {
                const uint16_t numSub = static_cast<uint16_t>(read_u16_le(range));
                if (numSub >= 1) {
                    minDbX256_ = read_i16_le(range + 2);
                    maxDbX256_ = read_i16_le(range + 4);
                    out.resDbX256 = read_i16_le(range + 6);
                    hwVolSupported_ = (maxDbX256_ > minDbX256_);
                }
            }
            uint8_t cur[2]{};
            // 修复：UAC2 类请求 GET_CUR 必须带 IN 方向位 0x81；此前误用 SET_CUR(0x01)
            // 做 IN 回读，导致「当前硬件音量」永远读不到（如 Apple USB-C 转接头默认 -20dB，
            // App 会误以为 0dB 且无法把硬件音量提到 0dB，听感与系统播放几乎无差别）。
            if (hwVolSupported_ && controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC2_CS_GET_CUR, volValue, wIndex, cur, 2)) {
                out.curDbX256 = read_i16_le(cur);
                out.volumeCurValid = true;
            }
        } else {
            uint8_t bMin[2]{}, bMax[2]{}, bRes[2]{}, bCur[2]{};
            if (controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC1_GET_MIN, volValue, wIndex, bMin, 2) &&
                controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC1_GET_MAX, volValue, wIndex, bMax, 2) &&
                controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC1_GET_RES, volValue, wIndex, bRes, 2)) {
                minDbX256_ = read_i16_le(bMin);
                maxDbX256_ = read_i16_le(bMax);
                out.resDbX256 = read_i16_le(bRes);
                hwVolSupported_ = (maxDbX256_ > minDbX256_);
                if (hwVolSupported_ && controlTransfer(USB_REQ_TYPE_IN_CLASS_IFACE, UAC1_GET_CUR, volValue, wIndex, bCur, 2)) {
                    out.curDbX256 = read_i16_le(bCur);
                    out.volumeCurValid = true;
                }
            }
        }
    }
    hwMuteSupported_ = fu->supportsMasterMute || fu->supportsChannelMute;
}

bool UsbDirectEngine::writeHardwareVolumeDbX256Locked(int32_t dbX256) {
    if (!hasActiveFu_ || !hwVolSupported_ || fd_ < 0) return false;
    const int32_t clamped = std::max(minDbX256_, std::min(maxDbX256_, dbX256));
    uint8_t payload[2]{};
    write_u16_le(payload, static_cast<uint16_t>(static_cast<int16_t>(clamped)));
    const uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(activeFu_.unitId) << 8) | activeFu_.interfaceNumber);
    const uint8_t req = (activeFu_.uacVersion == 2) ? UAC2_CS_CUR : UAC1_SET_CUR;
    bool ok = false;
    if (activeFu_.supportsMasterVolume) {
        const uint16_t wValue = static_cast<uint16_t>((UAC_FU_VOLUME_CONTROL << 8) | 0u);
        ok = controlTransfer(USB_REQ_TYPE_OUT_CLASS_IFACE, req, wValue, wIndex, payload, 2);
    } else {
        // 仅支持分声道音量时，逐声道写入 1..channels_，避免只改左声道造成左右失衡
        const uint32_t chCount = std::max<uint32_t>(1u, channels_);
        bool allOk = true;
        for (uint32_t ch = 1; ch <= chCount; ++ch) {
            const uint16_t wValue = static_cast<uint16_t>((UAC_FU_VOLUME_CONTROL << 8) | (ch & 0xFFu));
            if (!controlTransfer(USB_REQ_TYPE_OUT_CLASS_IFACE, req, wValue, wIndex, payload, 2)) {
                allOk = false;
            }
        }
        ok = allOk;
    }
    if (!ok) return false;
    currentVolumeDbX256_.store(clamped, std::memory_order_release);
    return true;
}

int32_t UsbDirectEngine::setHardwareVolumeDbX256(int32_t dbX256) {
    std::lock_guard<std::mutex> lock(apiMutex_);
    return writeHardwareVolumeDbX256Locked(dbX256) ? 0 : -1;
}

void UsbDirectEngine::applyStartupVolumeLocked(UsbDirectOpenResult& out) {
    // USBDAC: 读不到/验证不了当前硬件音量时不擅自改 DAC 音量，也不假装能交还
    if (!hwVolSupported_ || !hasActiveFu_ || !out.volumeCurValid) return;
    // USBDAC DacConfig.startupVolume = StartupVolume.Attenuate(-40.0)：
    // 首样本之前把 DAC 硬件音量压到至多 -40 dB；若 DAC 衰减范围不足则压到最小（clampedToMinimum）。
    constexpr int32_t kSafeDbX256 = -40 * 256;
    const int32_t ceiling = std::max(minDbX256_, std::min(kSafeDbX256, maxDbX256_));
    if (out.curDbX256 <= ceiling) return;
    if (!writeHardwareVolumeDbX256Locked(ceiling)) {
        setLastError("Startup volume attenuation could not be applied to UAC Feature Unit");
        return;
    }
    startupVolumeApplied_.store(true, std::memory_order_release);
    volumeRestoreNeeded_ = true;
    out.curDbX256 = ceiling;
    UE_LOGI("USBDAC-style safe startup volume: %d/256dB -> %d/256dB (original kept for hand-back)",
            originalVolumeDbX256_.load(std::memory_order_acquire), ceiling);
}

void UsbDirectEngine::restoreStartupVolumeLocked() {
    if (!volumeRestoreNeeded_) return;
    volumeRestoreNeeded_ = false;
    // 交还设备时不能把 DAC 硬件音量恢复到可能是 0dB 满幅的原值：
    // 否则关闭独占 / 自动降级的瞬间，系统音频驱动重新绑定后耳机会突然最大声。
    // 与 Kotlin SafeVolumePolicy.HAND_BACK_CAP_DB 对齐，最多交还到 -24dB。
    constexpr int32_t kHandBackCapDbX256 = -24 * 256;
    const int32_t original = originalVolumeDbX256_.load(std::memory_order_acquire);
    const int32_t safe = std::min(original, kHandBackCapDbX256);
    if (writeHardwareVolumeDbX256Locked(safe)) {
        UE_LOGI("USBDAC-style safe hand-back: volume restored to %d/256dB (original %d/256dB, capped)",
                safe, original);
    }
}

UsbDirectVerdict UsbDirectEngine::verdict() const {
    UsbDirectVerdict v;
    v.streamRunning = running_.load(std::memory_order_acquire) &&
                      !stopRequested_.load(std::memory_order_acquire) &&
                      !disconnected_.load(std::memory_order_acquire);
    v.clockVerified = clockVerified_.load(std::memory_order_acquire);
    v.payloadAudited = payloadAudited_.load(std::memory_order_acquire);
    v.lostFramesLatched = lostFramesLatched_.load(std::memory_order_acquire);
    v.feedbackEndpointPresent = (activeAlt_.epFeedbackAddress != 0 && activeAlt_.epFeedbackMaxPacketSize >= 3);
    v.asyncNeedsFeedback = activeAlt_.isAsyncOut();
    const int64_t nowMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
    const int64_t lastFb = lastFeedbackMs_.load(std::memory_order_acquire);
    // 反馈停止供应超过 750ms 即视为失锁（USBDAC: stale feedback clears the verdict instead of hiding it）
    v.feedbackLocked = v.feedbackEndpointPresent && lastFb > 0 && (nowMs - lastFb) <= 750;
    v.lostFrameCount = static_cast<uint32_t>(std::min<uint64_t>(lostFrameCount_.load(std::memory_order_acquire), UINT32_MAX));
    v.underrunCount = static_cast<uint32_t>(std::min<uint64_t>(underrunCount_.load(std::memory_order_acquire), UINT32_MAX));
    v.transferErrors = static_cast<uint32_t>(std::min<uint64_t>(transferErrors_.load(std::memory_order_acquire), UINT32_MAX));
    v.payloadBytes = static_cast<uint32_t>(std::min<uint64_t>(payloadBytes_.load(std::memory_order_acquire), UINT32_MAX));
    v.startupVolumeApplied = startupVolumeApplied_.load(std::memory_order_acquire);
    v.originalVolumeDbX256 = originalVolumeDbX256_.load(std::memory_order_acquire);
    v.currentVolumeDbX256 = currentVolumeDbX256_.load(std::memory_order_acquire);
    return v;
}

int32_t UsbDirectEngine::setHardwareMute(bool muted) {
    std::lock_guard<std::mutex> lock(apiMutex_);
    if (!hasActiveFu_ || !hwMuteSupported_ || fd_ < 0) return -1;
    uint8_t payload[1]{ static_cast<uint8_t>(muted ? 1 : 0) };
    const uint16_t wIndex = static_cast<uint16_t>((static_cast<uint16_t>(activeFu_.unitId) << 8) | activeFu_.interfaceNumber);
    const uint8_t req = (activeFu_.uacVersion == 2) ? UAC2_CS_CUR : UAC1_SET_CUR;
    if (activeFu_.supportsMasterMute) {
        const uint16_t wValue = static_cast<uint16_t>((UAC_FU_MUTE_CONTROL << 8) | 0u);
        return controlTransfer(USB_REQ_TYPE_OUT_CLASS_IFACE, req, wValue, wIndex, payload, 1) ? 0 : -1;
    }
    const uint32_t chCount = std::max<uint32_t>(1u, channels_);
    bool allOk = true;
    for (uint32_t ch = 1; ch <= chCount; ++ch) {
        const uint16_t wValue = static_cast<uint16_t>((UAC_FU_MUTE_CONTROL << 8) | (ch & 0xFFu));
        if (!controlTransfer(USB_REQ_TYPE_OUT_CLASS_IFACE, req, wValue, wIndex, payload, 1)) {
            allOk = false;
        }
    }
    return allOk ? 0 : -1;
}

int32_t UsbDirectEngine::start() {
#if !UE_HAS_USBDEVFS
    return -1;
#else
    std::lock_guard<std::mutex> lifeLock(lifecycleMutex_);
    std::lock_guard<std::mutex> lock(apiMutex_);
    if (fd_ < 0) return static_cast<int32_t>(EngineStatus::ERR_DISCONNECTED);
    paused_.store(false, std::memory_order_release);
    if (running_.load(std::memory_order_acquire)) return 0;
    if (ioThread_.joinable()) {
        ioThread_.join();
    }

    stopRequested_.store(false, std::memory_order_release);
    flushRequested_.store(false, std::memory_order_release);
    running_.store(true, std::memory_order_release);
    ioThread_ = std::thread(&UsbDirectEngine::ioThreadLoop, this);
    return 0;
#endif
}

int32_t UsbDirectEngine::pause() {
    paused_.store(true, std::memory_order_release);
    return 0;
}

int32_t UsbDirectEngine::flush() {
    // 禁止在 ioThreadLoop 运行时直接跨线程调用 ring_.clear()（会导致 SPSC 指针竞争与无符号下溢）。
    if (running_.load(std::memory_order_acquire)) {
        flushRequested_.store(true, std::memory_order_release);
    } else {
        ring_.clear();
    }
    return 0;
}

void UsbDirectEngine::convertSampleFormatLossless(
    const uint8_t* src,
    size_t srcBytes,
    std::vector<uint8_t>& out
) {
    out.clear();
    if (isDsd_) {
        if (dsdMode_ == DsdTransferMode::NATIVE_DSD) {
            out.resize(srcBytes);
            const size_t n = dsdPacker_.packNativeDsd32(src, srcBytes, channels_, dsdLsbFirst_, out.data());
            out.resize(n);
        } else {
            // DoP v1.1 填入 32-bit 或 24-bit subslot
            const size_t frames = srcBytes / (channels_ * 2);
            out.resize(frames * channels_ * activeAlt_.subslotSize);
            size_t n = 0;
            if (activeAlt_.subslotSize == 4) {
                n = dsdPacker_.packDoP32(src, srcBytes, channels_, dsdLsbFirst_, out.data());
            } else {
                n = dsdPacker_.packDoP24Packed(src, srcBytes, channels_, dsdLsbFirst_, out.data());
            }
            out.resize(n);
        }
        return;
    }

    const size_t inBytesPerSample = inputBitDepth_ / 8;
    const size_t outBytesPerSample = activeAlt_.subslotSize;
    if (inBytesPerSample == 0 || outBytesPerSample == 0) return;
    if (inBytesPerSample == outBytesPerSample) {
        out.assign(src, src + srcBytes);
        return;
    }

    // 无损左对齐补零（低位填 0x00，绝不截断或做浮点缩放！）
    const size_t samples = srcBytes / inBytesPerSample;
    out.resize(samples * outBytesPerSample, 0);
    for (size_t i = 0; i < samples; ++i) {
        const size_t pad = outBytesPerSample - inBytesPerSample;
        std::memcpy(out.data() + i * outBytesPerSample + pad, src + i * inBytesPerSample, inBytesPerSample);
    }
}

int32_t UsbDirectEngine::writeBytes(const uint8_t* data, int32_t numBytes) {
    if (!data || numBytes <= 0) return 0;
    if (disconnected_.load(std::memory_order_acquire)) {
        return static_cast<int32_t>(EngineStatus::ERR_DISCONNECTED);
    }

    convertSampleFormatLossless(data, static_cast<size_t>(numBytes), convertScratch_);
    if (convertScratch_.empty()) return numBytes;

    // 帧对齐粒度：保证绝不会把单个 PCM 帧或 DoP 帧拆半写入环形缓冲导致声道错位/DoP 脱锁
    const size_t outFrameAlign = std::max<size_t>(
        1u,
        static_cast<size_t>(channels_) * std::max<size_t>(1u, activeAlt_.subslotSize)
    );
    const size_t inFrameAlign = isDsd_
        ? (dsdMode_ == DsdTransferMode::NATIVE_DSD
            ? static_cast<size_t>(channels_) * 4u
            : static_cast<size_t>(channels_) * 2u)
        : static_cast<size_t>(channels_) * std::max<size_t>(1u, inputBitDepth_ / 8u);

    // 如环形缓冲暂时满，短睡等待 USB 等时线程消费（避免忙等烧电）
    size_t written = 0;
    int retries = 0;
    while (written < convertScratch_.size() && !stopRequested_.load(std::memory_order_acquire)) {
        if (disconnected_.load(std::memory_order_acquire)) {
            return static_cast<int32_t>(EngineStatus::ERR_DISCONNECTED);
        }
        const size_t n = ring_.writeAligned(
            convertScratch_.data() + written,
            convertScratch_.size() - written,
            outFrameAlign
        );
        written += n;
        if (written < convertScratch_.size()) {
            if (++retries > 200) break; // ~200ms 超时防止死锁
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
    }

    // 按对齐后的输入帧数精确返回已消耗字节数
    if (written == convertScratch_.size()) return numBytes;
    const size_t framesWritten = written / outFrameAlign;
    const size_t consumed = framesWritten * inFrameAlign;
    return static_cast<int32_t>(std::min<size_t>(consumed, static_cast<size_t>(numBytes)));
}

void UsbDirectEngine::ioThreadLoop() {
#if UE_HAS_USBDEVFS
    // 提升等时传输线程优先级（熄屏/后台不被降调度），失败忽略
    setpriority(PRIO_PROCESS, 0, -16);
    const size_t packetsPerUrb = (packetsPerMs_ > 1) ? kPacketsPerUrbHs : kPacketsPerUrbFs;
    const uint32_t bytesPerFrame = std::max<uint32_t>(1u, channels_ * activeAlt_.subslotSize);
    // USBDAC DacConfig.startThresholdMs 的等价保护：起播最初 400ms 为环形缓冲预填充期，
    // 此期间的静音 URB 不视为「总线上丢失音频帧」，避免首包必然欠载把 Verified 永久清掉。
    const int64_t primingDeadlineMs = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count() + 400;
    const size_t maxPkt = activeAlt_.epOutMaxPacketSize > 0 ? activeAlt_.epOutMaxPacketSize : 1024;
    const size_t urbDataCap = maxPkt * packetsPerUrb;
    int dopSilenceToggle = 0;

    auto fillSilence = [&](uint8_t* dst, size_t len) {
        if (len == 0) return;
        if (isDsd_ && dsdMode_ == DsdTransferMode::NATIVE_DSD) {
            DsdPacker::fillDsdSilence(dst, len);
        } else if (isDsd_ && dsdMode_ == DsdTransferMode::DOP) {
            DsdPacker::fillDoPSilence(dst, len, channels_, activeAlt_.subslotSize, dopSilenceToggle);
        } else {
            std::memset(dst, 0, len);
        }
    };

    struct UrbSlot {
        std::vector<uint8_t> urbStorage;
        std::vector<uint8_t> data;
        bool inFlight = false;
    };

    std::vector<UrbSlot> outSlots(kNumOutUrbs);
    const size_t urbStructSize = sizeof(struct usbdevfs_urb) +
                                 packetsPerUrb * sizeof(struct usbdevfs_iso_packet_desc);

    auto fillAndSubmitOut = [&](UrbSlot& slot) -> bool {
        if (flushRequested_.exchange(false, std::memory_order_acq_rel)) {
            ring_.discardAllConsumer();
        }
        auto* urb = reinterpret_cast<struct usbdevfs_urb*>(slot.urbStorage.data());
        std::memset(urb, 0, urbStructSize);
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = activeAlt_.epOutAddress;
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = slot.data.data();
        urb->number_of_packets = static_cast<int>(packetsPerUrb);
        urb->usercontext = &slot;

        const double spp = samplesPerPacketCurrent_.load(std::memory_order_acquire);
        size_t totalBytes = 0;

        for (size_t i = 0; i < packetsPerUrb; ++i) {
            sampleFracAccum_ += spp;
            uint32_t pktFrames = static_cast<uint32_t>(sampleFracAccum_);
            sampleFracAccum_ -= static_cast<double>(pktFrames);
            size_t pktBytes = static_cast<size_t>(pktFrames) * bytesPerFrame;
            if (pktBytes > maxPkt) {
                pktFrames = static_cast<uint32_t>(maxPkt / bytesPerFrame);
                pktBytes = static_cast<size_t>(pktFrames) * bytesPerFrame;
            }
            urb->iso_frame_desc[i].length = static_cast<unsigned int>(pktBytes);

            if (paused_.load(std::memory_order_acquire)) {
                fillSilence(slot.data.data() + totalBytes, pktBytes);
            } else {
                // 只读取整帧，避免半帧错位
                const size_t availAligned = (ring_.availableRead() / bytesPerFrame) * bytesPerFrame;
                const size_t toRead = std::min(pktBytes, availAligned);
                const size_t got = toRead > 0 ? ring_.read(slot.data.data() + totalBytes, toRead) : 0;
                if (got > 0) {
                    // USBDAC payload_audit_latch：只有真实（非全零静音）音频载荷上总线才算已审计
                    const uint8_t* payload = slot.data.data() + totalBytes;
                    bool hasAudio = false;
                    for (size_t k = 0; k < got; ++k) {
                        if (payload[k] != 0) { hasAudio = true; break; }
                    }
                    if (hasAudio) {
                        payloadAudited_.store(true, std::memory_order_release);
                        payloadBytes_.fetch_add(static_cast<uint64_t>(got), std::memory_order_relaxed);
                    }
                    // 同步 DoP 静音切换相位，防止真实帧切静音帧时标记连发两次同值
                    if (isDsd_ && dsdMode_ == DsdTransferMode::DOP && got >= activeAlt_.subslotSize) {
                        const uint8_t lastMarker = payload[got - 1];
                        dopSilenceToggle = (lastMarker == 0x05) ? 1 : 0;
                    }
                }
                if (got < pktBytes) {
                    // 欠载时补静音帧避免重复旧样本爆音；USBDAC: LOST_FRAMES 锁存，整条流不再标 Verified
                    const int64_t nowMs = std::chrono::duration_cast<std::chrono::milliseconds>(
                        std::chrono::steady_clock::now().time_since_epoch()).count();
                    const bool priming = nowMs < primingDeadlineMs;
                    if (!priming) {
                        underrunCount_.fetch_add(1, std::memory_order_relaxed);
                        lostFrameCount_.fetch_add(static_cast<uint64_t>((pktBytes - got) / bytesPerFrame), std::memory_order_relaxed);
                        lostFramesLatched_.store(true, std::memory_order_release);
                    }
                    fillSilence(slot.data.data() + totalBytes + got, pktBytes - got);
                }
            }
            totalBytes += pktBytes;
        }
        urb->buffer_length = static_cast<int>(totalBytes);

        if (ioctl(fd_, USBDEVFS_SUBMITURB, urb) < 0) {
            transferErrors_.fetch_add(1, std::memory_order_relaxed);
            lostFramesLatched_.store(true, std::memory_order_release);
            if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                notifyDisconnected(errno);
            }
            return false;
        }
        slot.inFlight = true;
        return true;
    };

    // 初始化并提交 URB 池
    bool anySubmitted = false;
    for (auto& s : outSlots) {
        s.urbStorage.resize(urbStructSize, 0);
        s.data.resize(urbDataCap, 0);
        if (!fillAndSubmitOut(s)) {
            break;
        }
        anySubmitted = true;
    }
    if (!anySubmitted) {
        // 关键修复「开启独占后耳机无声」：一个等时 URB 都提交不了时，USB 接口已从
        // snd-usb-audio 夺走但总线上没有任何音频载荷。若静默继续，Kotlin 层会误判
        // 独占成功，耳机彻底静音。这里如实标记并停止流，引擎出声看守会立即归还接口
        // 并降级到系统 USB 输出路线。
        transferErrors_.fetch_add(1, std::memory_order_relaxed);
        lostFramesLatched_.store(true, std::memory_order_release);
        UE_LOGE("No isochronous URB could be submitted: stream marked unhealthy for auto fallback");
        stopRequested_.store(true, std::memory_order_release);
        running_.store(false, std::memory_order_release);
        return;
    }

    // 可选：异步反馈端点（Feedback IN）读取 16.16 (UAC2 HS) 或 10.14 (UAC1 FS) 精确时钟比
    UrbSlot fbSlot;
    bool hasFb = (activeAlt_.epFeedbackAddress != 0 && activeAlt_.epFeedbackMaxPacketSize >= 3);
    const size_t fbUrbSize = sizeof(struct usbdevfs_urb) + sizeof(struct usbdevfs_iso_packet_desc);
    auto submitFb = [&]() {
        if (!hasFb) return;
        auto* urb = reinterpret_cast<struct usbdevfs_urb*>(fbSlot.urbStorage.data());
        std::memset(urb, 0, fbUrbSize);
        urb->type = USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = activeAlt_.epFeedbackAddress;
        urb->flags = USBDEVFS_URB_ISO_ASAP;
        urb->buffer = fbSlot.data.data();
        urb->buffer_length = activeAlt_.epFeedbackMaxPacketSize;
        urb->number_of_packets = 1;
        urb->iso_frame_desc[0].length = activeAlt_.epFeedbackMaxPacketSize;
        urb->usercontext = &fbSlot;
        if (ioctl(fd_, USBDEVFS_SUBMITURB, urb) == 0) {
            fbSlot.inFlight = true;
        }
    };
    if (hasFb) {
        fbSlot.urbStorage.resize(fbUrbSize, 0);
        fbSlot.data.resize(activeAlt_.epFeedbackMaxPacketSize, 0);
        submitFb();
    }

    struct pollfd pfd{};
    pfd.fd = fd_;
    pfd.events = POLLOUT;

    while (!stopRequested_.load(std::memory_order_acquire) &&
           !disconnected_.load(std::memory_order_acquire)) {
        pfd.revents = 0;
        const int pr = poll(&pfd, 1, 50);
        if (pr < 0) {
            if (errno == EINTR) continue;
            notifyDisconnected(errno);
            break;
        }
        if (pr == 0) continue;
        // 热拔出时内核立即上报 POLLERR / POLLHUP / POLLNVAL；不检查会导致 100% CPU 死循环
        if ((pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) != 0) {
            notifyDisconnected(ENODEV);
            break;
        }

        struct usbdevfs_urb* reaped = nullptr;
        bool fatalError = false;
        while (true) {
            const int rc = ioctl(fd_, USBDEVFS_REAPURBNDELAY, &reaped);
            if (rc < 0) {
                if (errno == EAGAIN) break;
                if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                    notifyDisconnected(errno);
                    fatalError = true;
                }
                break;
            }
            if (!reaped) break;
            auto* slot = static_cast<UrbSlot*>(reaped->usercontext);
            if (slot) slot->inFlight = false;

            if (reaped->status == -ENODEV || reaped->status == -ESHUTDOWN) {
                notifyDisconnected(-reaped->status);
                fatalError = true;
                break;
            }
            if (reaped->status != 0) {
                transferErrors_.fetch_add(1, std::memory_order_relaxed);
                lostFramesLatched_.store(true, std::memory_order_release);
            }

            if (hasFb && slot == &fbSlot) {
                // 解析异步反馈值并做 ±2% 合法性钳位（防异常 DAC 噪声包拉飞时钟）
                const int pktStatus = reaped->iso_frame_desc[0].status;
                const uint32_t actLen = reaped->iso_frame_desc[0].actual_length;
                if (reaped->status == 0 && pktStatus == 0 && actLen >= 3) {
                    double fbRate = 0.0;
                    if (actLen >= 4 && activeAlt_.uacVersion == 2) {
                        // UAC2 HS 16.16 fixed point (samples per microframe)
                        const uint32_t raw = read_u32_le(fbSlot.data.data());
                        fbRate = static_cast<double>(raw) / 65536.0;
                    } else {
                        // FS 10.14 fixed point (samples per frame)
                        const uint32_t raw = read_u24_le(fbSlot.data.data());
                        fbRate = static_cast<double>(raw) / 16384.0;
                    }
                    const double lo = samplesPerPacketNominal_ * 0.98;
                    const double hi = samplesPerPacketNominal_ * 1.02;
                    if (fbRate >= lo && fbRate <= hi) {
                        // USBDAC "Follows the DAC's clock"：用显式反馈值驱动等时包大小；
                        // 同时刷新锁存时间，反馈停供时 verdict 会如实降级为 FEEDBACK_UNLOCKED。
                        samplesPerPacketCurrent_.store(fbRate, std::memory_order_release);
                        lastFeedbackMs_.store(
                            std::chrono::duration_cast<std::chrono::milliseconds>(
                                std::chrono::steady_clock::now().time_since_epoch()).count(),
                            std::memory_order_release);
                    }
                }
                if (!stopRequested_.load(std::memory_order_acquire) &&
                    !disconnected_.load(std::memory_order_acquire)) {
                    submitFb();
                }
            } else if (slot) {
                // 检查每个等时子包的完成状态（Linux usbdevfs 中 URB 总 status 可能为 0，单包错误在 iso_frame_desc[i].status）
                const int pktCount = std::max(0, reaped->number_of_packets);
                for (int i = 0; i < pktCount; ++i) {
                    const int st = reaped->iso_frame_desc[i].status;
                    if (st == -ENODEV || st == -ESHUTDOWN) {
                        notifyDisconnected(-st);
                        fatalError = true;
                        break;
                    }
                    if (st != 0) {
                        transferErrors_.fetch_add(1, std::memory_order_relaxed);
                        lostFramesLatched_.store(true, std::memory_order_release);
                    }
                }
                if (!fatalError &&
                    !stopRequested_.load(std::memory_order_acquire) &&
                    !disconnected_.load(std::memory_order_acquire)) {
                    fillAndSubmitOut(*slot);
                }
            }
        }
        if (fatalError) break;
    }

    // 停止前丢弃并彻底回收全部在途 URB，防止栈/vector 释放后内核仍向旧缓冲区 DMA
    auto countInFlight = [&]() -> int {
        int n = (hasFb && fbSlot.inFlight) ? 1 : 0;
        for (const auto& s : outSlots) {
            if (s.inFlight) ++n;
        }
        return n;
    };
    for (auto& s : outSlots) {
        if (s.inFlight) {
            ioctl(fd_, USBDEVFS_DISCARDURB, reinterpret_cast<struct usbdevfs_urb*>(s.urbStorage.data()));
        }
    }
    if (hasFb && fbSlot.inFlight) {
        ioctl(fd_, USBDEVFS_DISCARDURB, reinterpret_cast<struct usbdevfs_urb*>(fbSlot.urbStorage.data()));
    }
    for (int attempt = 0; attempt < 15 && countInFlight() > 0; ++attempt) {
        struct usbdevfs_urb* reaped = nullptr;
        bool devGone = false;
        while (true) {
            const int rc = ioctl(fd_, USBDEVFS_REAPURBNDELAY, &reaped);
            if (rc == 0 && reaped) {
                auto* slot = static_cast<UrbSlot*>(reaped->usercontext);
                if (slot) slot->inFlight = false;
                continue;
            }
            if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                devGone = true;
            }
            break;
        }
        if (devGone || countInFlight() == 0) break;
        struct pollfd dpfd{};
        dpfd.fd = fd_;
        dpfd.events = POLLOUT;
        poll(&dpfd, 1, 15);
    }
#endif
    running_.store(false, std::memory_order_release);
}

void UsbDirectEngine::close() {
    std::lock_guard<std::mutex> lifeLock(lifecycleMutex_);
    stopRequested_.store(true, std::memory_order_release);
    std::thread toJoin;
    if (ioThread_.joinable()) {
        toJoin = std::move(ioThread_);
    }
    if (toJoin.joinable() && toJoin.get_id() != std::this_thread::get_id()) {
        toJoin.join();
    } else if (toJoin.joinable()) {
        toJoin.detach();
    }

    std::lock_guard<std::mutex> lock(apiMutex_);
    releaseClaimedLocked();
    running_.store(false, std::memory_order_release);
    paused_.store(false, std::memory_order_release);
    flushRequested_.store(false, std::memory_order_release);
    hasActiveFu_ = false;
    hwVolSupported_ = false;
    hwMuteSupported_ = false;
    ring_.clear();
}

} // namespace usb_exclusive
