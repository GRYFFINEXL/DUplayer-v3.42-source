#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "audio_types.h"
#include "dsd_packer.h"
#include "spsc_ring_buffer.h"
#include "uac_descriptor_parser.h"

namespace usb_exclusive {

struct UsbDirectProbeResult {
    int32_t status = -1;
    int32_t uacVersion = 1;
    int32_t numAltSettings = 0;
    int32_t clockSourceId = 0;
    int32_t featureUnitId = 0;
    bool hasHwVolume = false;
    bool hasHwMute = false;
    int32_t minDbX256 = 0;
    int32_t maxDbX256 = 0;
    int32_t resDbX256 = 128; // 0.5 dB
};

/**
 * USBDAC 风格的实时位完美审计快照：由引擎自身在 USB 总线侧统计，
 * Kotlin 层再合并「格式是否匹配 / 是否施加软件增益」得到最终判决。
 */
struct UsbDirectVerdict {
    bool streamRunning = false;
    bool clockVerified = false;
    bool payloadAudited = false;
    bool lostFramesLatched = false;
    bool feedbackLocked = false;
    bool feedbackEndpointPresent = false;
    bool asyncNeedsFeedback = false;
    uint32_t lostFrameCount = 0;
    uint32_t underrunCount = 0;
    uint32_t transferErrors = 0;
    uint32_t payloadBytes = 0;
    bool startupVolumeApplied = false;
    int32_t originalVolumeDbX256 = 0;
    int32_t currentVolumeDbX256 = 0;
};

struct UsbDirectOpenResult {
    int32_t status = static_cast<int32_t>(EngineStatus::ERR_OPEN_FAILED);
    int32_t actualSampleRate = 0;
    int32_t actualBitDepth = 0;
    int32_t actualDsdMode = 0; // 0=NONE, 1=NATIVE_DSD, 2=DOP
    bool hasHwVolume = false;
    bool hasHwMute = false;
    int32_t minDbX256 = 0;
    int32_t maxDbX256 = 0;
    int32_t resDbX256 = 128;
    int32_t curDbX256 = 0;
    /** GET_CUR 是否真的读回了 DAC 当前硬件音量（USBDAC 要求可验证才做保护/交还）。 */
    bool volumeCurValid = false;
    int32_t altSetting = 0;
    int32_t epOut = 0;
    int32_t epFeedback = 0;
    int32_t uacVersion = 1;
};

/**
 * Tier 1：基于 Linux usbdevfs 的真·全局硬件独占 USB 音频引擎（零外部 libusb 依赖）。
 *
 * - 直接从内核 snd-usb-audio 夺取 AudioControl + AudioStreaming 接口
 * - 自动解析 UAC1 / UAC2 描述符，直控 DAC Clock Source（SET_CUR + GET_CUR 回读校验）
 * - 支持 Native DSD32（取决于 DAC 描述符）与 DoP v1.1，自动降级且绝不偷偷转 PCM 冒充
 * - 支持多 URB 异步等时传输（Isochronous OUT）及可选异步反馈端点（Feedback IN 16.16/10.14）
 * - 支持 UAC Feature Unit 硬件音量（1/256 dB 精度）与硬件静音
 * - 退出时排空静音、丢弃 URB、altsetting 归 0、释放接口并 USBDEVFS_CONNECT 归还内核驱动
 *
 * 备注：若宿主机更偏好 libusb-1.0，可保持本类对外接口不变，仅替换底层 submit/control 调用。
 */
class UsbDirectEngine {
public:
    using DisconnectCallback = std::function<void(int32_t reasonCode)>;

    UsbDirectEngine() = default;
    ~UsbDirectEngine();

    UsbDirectEngine(const UsbDirectEngine&) = delete;
    UsbDirectEngine& operator=(const UsbDirectEngine&) = delete;

    void setDisconnectCallback(DisconnectCallback cb);

    UsbDirectProbeResult probeDescriptors(const uint8_t* rawDesc, size_t descLen);

    UsbDirectOpenResult open(
        int32_t usbFd,
        const uint8_t* rawDesc,
        size_t descLen,
        int32_t sampleRateOrDsdRate,
        int32_t bitDepth,
        int32_t channelCount,
        bool isDsd,
        bool preferNativeDsd,
        bool dsdLsbFirst
    );

    int32_t start();
    int32_t pause();
    int32_t flush();
    void close();

    /**
     * 写入原始字节（PCM 按文件原生位深；DSD 为逐字节交错 1-bit 原始流，引擎内无损封包）。
     * 内部写入无锁 SPSC RingBuffer，不会阻塞实时 USB 等时线程。
     */
    int32_t writeBytes(const uint8_t* data, int32_t numBytes);

    int32_t setHardwareVolumeDbX256(int32_t dbX256);
    int32_t setHardwareMute(bool muted);

    /** 读取 USBDAC 风格实时位完美审计（线程安全，可在播放中周期性调用）。 */
    UsbDirectVerdict verdict() const;

    bool isDisconnected() const { return disconnected_.load(std::memory_order_acquire); }
    std::string lastError() const;

private:
    bool controlTransfer(
        uint8_t requestType,
        uint8_t request,
        uint16_t value,
        uint16_t index,
        uint8_t* data,
        uint16_t length,
        int32_t timeoutMs = 1000
    );

    bool claimInterfaceDetach(uint8_t iface);
    void releaseInterfaceReattach(uint8_t iface);
    bool setInterfaceAlt(uint8_t iface, uint8_t alt);
    /** 调用方已持有 apiMutex_：把已 claim 的接口完整归还内核驱动并清空 fd_。 */
    void releaseClaimedLocked();
    /** 调用方已持有 apiMutex_：无锁地写 UAC Feature Unit 硬件音量。 */
    bool writeHardwareVolumeDbX256Locked(int32_t dbX256);
    /** 调用方已持有 apiMutex_：USBDAC StartupVolume.Attenuate(-40dB) 安全启动音量。 */
    void applyStartupVolumeLocked(UsbDirectOpenResult& out);
    /** 调用方已持有 apiMutex_：USBDAC HandBack.RESTORE_ORIGINAL，关闭时交还 DAC 原音量。 */
    void restoreStartupVolumeLocked();

    bool setAndVerifyClockUac2(uint8_t acIface, uint8_t clockId, uint32_t targetRate, uint32_t& verifiedRate);
    bool setAndVerifyClockUac1(uint8_t epOut, uint32_t targetRate, uint32_t& verifiedRate);

    void probeHardwareVolume(const UacFeatureUnit* fu, UsbDirectOpenResult& out);
    void ioThreadLoop();
    void notifyDisconnected(int32_t code);
    void setLastError(const std::string& msg);

    const UacAltSetting* selectBestAlt(
        const UacDeviceTopology& topo,
        int32_t channels,
        int32_t bitDepth,
        uint32_t targetRate,
        bool wantRawDsd
    ) const;

    // 转换输入字节到设备子槽格式（仅无损补位/打包，严禁重采样或增益！）
    void convertSampleFormatLossless(
        const uint8_t* src,
        size_t srcBytes,
        std::vector<uint8_t>& outScratch
    );

    std::mutex apiMutex_;
    std::mutex lifecycleMutex_;
    mutable std::mutex errMutex_;
    std::string lastError_;

    int32_t fd_ = -1;
    bool acClaimed_ = false;
    bool asClaimed_ = false;
    UacDeviceTopology topology_;
    UacAltSetting activeAlt_;
    UacFeatureUnit activeFu_;
    bool hasActiveFu_ = false;
    bool hwVolSupported_ = false;
    bool hwMuteSupported_ = false;
    int32_t minDbX256_ = 0;
    int32_t maxDbX256_ = 0;

    // 流格式状态
    uint32_t activeSampleRate_ = 0;
    uint32_t inputBitDepth_ = 16;
    uint32_t channels_ = 2;
    bool isDsd_ = false;
    bool dsdLsbFirst_ = false;
    DsdTransferMode dsdMode_ = DsdTransferMode::NONE;
    DsdPacker dsdPacker_;

    // 异步反馈与等时调度
    double samplesPerPacketNominal_ = 0.0;
    std::atomic<double> samplesPerPacketCurrent_{0.0};
    double sampleFracAccum_ = 0.0;
    uint32_t packetsPerMs_ = 8; // High-Speed UAC2 microframes = 8/ms; FS UAC1 = 1/ms

    // USBDAC 风格总线审计（payload audit latch / loss counters / feedback lock）
    std::atomic<bool> clockVerified_{false};
    std::atomic<bool> payloadAudited_{false};
    std::atomic<bool> lostFramesLatched_{false};
    std::atomic<uint64_t> lostFrameCount_{0};
    std::atomic<uint64_t> underrunCount_{0};
    std::atomic<uint64_t> transferErrors_{0};
    std::atomic<uint64_t> payloadBytes_{0};
    std::atomic<int64_t> lastFeedbackMs_{0};
    std::atomic<bool> startupVolumeApplied_{false};
    std::atomic<int32_t> originalVolumeDbX256_{0};
    std::atomic<int32_t> currentVolumeDbX256_{0};
    bool volumeRestoreNeeded_ = false;

    // 缓冲与线程
    SpscRingBuffer ring_{1024 * 1024}; // 1 MiB 默认容纳 >= 0.5s 高码率 PCM/DSD
    std::vector<uint8_t> convertScratch_;
    std::atomic<bool> running_{false};
    std::atomic<bool> paused_{false};
    std::atomic<bool> flushRequested_{false};
    std::atomic<bool> stopRequested_{false};
    std::atomic<bool> disconnected_{false};
    std::thread ioThread_;

    std::mutex cbMutex_;
    DisconnectCallback disconnectCb_;
};

} // namespace usb_exclusive
