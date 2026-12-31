#include "uac_descriptor_parser.h"
#include "audio_types.h"

namespace usb_exclusive {

namespace {

constexpr uint8_t DT_CONFIG = 0x02;
constexpr uint8_t DT_INTERFACE = 0x04;
constexpr uint8_t DT_ENDPOINT = 0x05;
constexpr uint8_t DT_CS_INTERFACE = 0x24;
constexpr uint8_t DT_CS_ENDPOINT = 0x25;

constexpr uint8_t USB_CLASS_AUDIO = 0x01;
constexpr uint8_t USB_SUBCLASS_AUDIOCONTROL = 0x01;
constexpr uint8_t USB_SUBCLASS_AUDIOSTREAMING = 0x02;

constexpr uint8_t UAC_PROTO_V2 = 0x20;

// AudioControl CS_INTERFACE subtypes
constexpr uint8_t AC_FEATURE_UNIT = 0x06;
constexpr uint8_t AC_CLOCK_SOURCE_V2 = 0x0A;

// AudioStreaming CS_INTERFACE subtypes
constexpr uint8_t AS_GENERAL = 0x01;
constexpr uint8_t AS_FORMAT_TYPE = 0x02;

// UAC1 format tags
constexpr uint32_t UAC1_FORMAT_PCM = 0x0001;

// UAC2 bmFormats bits
constexpr uint32_t UAC2_FORMAT_PCM = (1u << 0);
constexpr uint32_t UAC2_FORMAT_RAW_DATA = (1u << 31);

constexpr uint8_t USB_DIR_IN = 0x80;
constexpr uint8_t USB_ENDPOINT_XFER_ISOC = 0x01;
constexpr uint8_t USB_ENDPOINT_USAGE_MASK = 0x30;
constexpr uint8_t USB_ENDPOINT_USAGE_FEEDBACK = 0x10;

} // namespace

bool parseUacDescriptors(const uint8_t* raw, size_t len, UacDeviceTopology& out) {
    out = UacDeviceTopology{};
    if (!raw || len < 4) return false;

    bool inAudioControl = false;
    bool inAudioStreaming = false;
    int configCount = 0;
    uint8_t currentIface = 0;
    uint8_t currentAlt = 0;
    uint8_t currentProto = 0;
    UacAltSetting curAlt;
    bool curAltValid = false;

    auto flushCurrentAlt = [&]() {
        if (curAltValid &&
            curAlt.epOutAddress != 0 &&
            curAlt.channels > 0 &&
            curAlt.subslotSize > 0 &&
            (curAlt.isPcm || curAlt.isRawDsd)) {
            if (curAlt.clockSourceId == 0 && curAlt.uacVersion == 2) {
                curAlt.clockSourceId = out.defaultClockSourceId();
            }
            out.streamingAlts.push_back(curAlt);
        }
        curAltValid = false;
        curAlt = UacAltSetting{};
    };

    size_t pos = 0;
    while (pos + 2 <= len) {
        const uint8_t descLen = raw[pos];
        const uint8_t descType = raw[pos + 1];
        if (descLen < 2 || pos + descLen > len) break;

        if (descType == DT_CONFIG && descLen >= 9) {
            if (configCount >= 1) {
                // 只解析当前激活的首个 Configuration，避免多配置描述符串台污染接口与端点
                flushCurrentAlt();
                break;
            }
            configCount++;
        } else if (descType == DT_INTERFACE && descLen >= 9) {
            flushCurrentAlt();

            currentIface = raw[pos + 2];
            currentAlt = raw[pos + 3];
            const uint8_t cls = raw[pos + 5];
            const uint8_t sub = raw[pos + 6];
            currentProto = raw[pos + 7];

            inAudioControl = (cls == USB_CLASS_AUDIO && sub == USB_SUBCLASS_AUDIOCONTROL);
            inAudioStreaming = (cls == USB_CLASS_AUDIO && sub == USB_SUBCLASS_AUDIOSTREAMING);

            if (inAudioControl) {
                out.audioControlInterface = currentIface;
                if (currentProto == UAC_PROTO_V2) out.uacVersion = 2;
            } else if (inAudioStreaming) {
                curAlt = UacAltSetting{};
                curAlt.interfaceNumber = currentIface;
                curAlt.altSetting = currentAlt;
                curAlt.uacVersion = (currentProto == UAC_PROTO_V2) ? 2 : 1;
                if (curAlt.uacVersion == 2) out.uacVersion = 2;
                curAltValid = true;
            }
        } else if (descType == DT_CS_INTERFACE && descLen >= 3) {
            const uint8_t subType = raw[pos + 2];

            if (inAudioControl) {
                if (subType == AC_CLOCK_SOURCE_V2 && currentProto == UAC_PROTO_V2 && descLen >= 8) {
                    const uint8_t clockId = raw[pos + 3];
                    out.clockSourceIds.push_back(clockId);
                } else if (subType == AC_FEATURE_UNIT && descLen >= 6) {
                    UacFeatureUnit fu;
                    fu.unitId = raw[pos + 3];
                    fu.interfaceNumber = currentIface;
                    fu.uacVersion = (currentProto == UAC_PROTO_V2) ? 2 : 1;

                    if (fu.uacVersion == 2 && descLen >= 10) {
                        // UAC2 规范 §4.7.2.8: bmaControls 每项 4 字节，2-bit 字段:
                        // 0b00=不存在, 0b01=只读, 0b11=可读写(RW)。只有 0b11 才可写音量/静音！
                        const uint32_t masterCtrl = read_u32_le(raw + pos + 5);
                        fu.supportsMasterMute = (masterCtrl & 0x03u) == 0x03u;
                        fu.supportsMasterVolume = ((masterCtrl >> 2) & 0x03u) == 0x03u;
                        if (descLen >= 14) {
                            const uint32_t ch1Ctrl = read_u32_le(raw + pos + 9);
                            fu.supportsChannelMute = (ch1Ctrl & 0x03u) == 0x03u;
                            fu.supportsChannelVolume = ((ch1Ctrl >> 2) & 0x03u) == 0x03u;
                        }
                    } else if (fu.uacVersion == 1 && descLen >= 7) {
                        // UAC1: bControlSize at offset 5, bmaControls start at offset 6
                        const uint8_t ctrlSize = raw[pos + 5];
                        if (ctrlSize > 0 && static_cast<size_t>(6 + ctrlSize) < descLen) {
                            const uint8_t master = raw[pos + 6];
                            fu.supportsMasterMute = (master & 0x01) != 0;
                            fu.supportsMasterVolume = (master & 0x02) != 0;
                            if (static_cast<size_t>(6 + ctrlSize * 2) < descLen) {
                                const uint8_t ch1 = raw[pos + 6 + ctrlSize];
                                fu.supportsChannelMute = (ch1 & 0x01) != 0;
                                fu.supportsChannelVolume = (ch1 & 0x02) != 0;
                            }
                        }
                    }
                    out.featureUnits.push_back(fu);
                }
            } else if (inAudioStreaming && curAltValid) {
                if (subType == AS_GENERAL) {
                    if (curAlt.uacVersion == 2 && descLen >= 16) {
                        curAlt.formatType = raw[pos + 5];
                        curAlt.formatTagOrMask = read_u32_le(raw + pos + 6);
                        curAlt.channels = raw[pos + 10];
                        curAlt.isPcm = (curAlt.formatTagOrMask & UAC2_FORMAT_PCM) != 0;
                        // RAW_DATA 或明确声明 32-bit raw DSD 模式（XMOS/Amanero/Savitech 等通用）
                        curAlt.isRawDsd = (curAlt.formatTagOrMask & UAC2_FORMAT_RAW_DATA) != 0;
                    } else if (curAlt.uacVersion == 1 && descLen >= 7) {
                        curAlt.formatTagOrMask = read_u16_le(raw + pos + 5);
                        curAlt.isPcm = (curAlt.formatTagOrMask == UAC1_FORMAT_PCM);
                    }
                } else if (subType == AS_FORMAT_TYPE) {
                    if (curAlt.uacVersion == 2 && descLen >= 6) {
                        curAlt.formatType = raw[pos + 3];
                        curAlt.subslotSize = raw[pos + 4];
                        curAlt.bitResolution = raw[pos + 5];
                        // 部分 XMOS/Amanero DAC 的 Native DSD altsetting 为 subslot=4, bitRes=32
                        if (curAlt.isRawDsd && curAlt.subslotSize == 4 && curAlt.bitResolution == 32) {
                            curAlt.isRawDsd = true;
                        }
                    } else if (curAlt.uacVersion == 1 && descLen >= 8) {
                        curAlt.formatType = raw[pos + 3];
                        curAlt.channels = raw[pos + 4];
                        curAlt.subslotSize = raw[pos + 5];
                        curAlt.bitResolution = raw[pos + 6];
                        const uint8_t samFreqType = raw[pos + 7];
                        if (samFreqType == 0 && descLen >= 14) {
                            curAlt.minRate = read_u24_le(raw + pos + 8);
                            curAlt.maxRate = read_u24_le(raw + pos + 11);
                        } else if (samFreqType > 0) {
                            for (uint8_t i = 0; i < samFreqType; ++i) {
                                const size_t off = 8 + static_cast<size_t>(i) * 3;
                                if (off + 3 > descLen) break;
                                curAlt.discreteRates.push_back(read_u24_le(raw + pos + off));
                            }
                        }
                    }
                }
            }
        } else if (descType == DT_ENDPOINT && inAudioStreaming && curAltValid && descLen >= 7) {
            const uint8_t epAddr = raw[pos + 2];
            const uint8_t epAttr = raw[pos + 3];
            const uint16_t rawMaxPkt = read_u16_le(raw + pos + 4);
            const uint16_t basePkt = static_cast<uint16_t>(rawMaxPkt & 0x07FFu);
            const uint16_t mult = static_cast<uint16_t>(((rawMaxPkt >> 11) & 0x03u) + 1u);
            const uint16_t maxPkt = static_cast<uint16_t>(basePkt * mult);
            const uint8_t interval = raw[pos + 6];
            const uint8_t xferType = epAttr & 0x03;

            if (xferType == USB_ENDPOINT_XFER_ISOC) {
                if ((epAddr & USB_DIR_IN) == 0) {
                    // Isochronous OUT
                    curAlt.epOutAddress = epAddr;
                    curAlt.epOutAttributes = epAttr;
                    curAlt.epOutMaxPacketSize = maxPkt;
                    curAlt.epOutInterval = interval > 0 ? interval : 1;
                } else {
                    // Explicit Async Feedback IN endpoint: 检查 bmAttributes bits[5:4] == 0x10，
                    // 避免把带麦小尾巴的普通录音 Iso IN 端点误判为异步反馈端点
                    const uint8_t usage = epAttr & USB_ENDPOINT_USAGE_MASK;
                    const bool isExplicitFeedback = (usage == USB_ENDPOINT_USAGE_FEEDBACK) ||
                        (curAlt.uacVersion == 1 && usage == 0 && basePkt >= 3 && basePkt <= 4);
                    if (isExplicitFeedback) {
                        curAlt.epFeedbackAddress = epAddr;
                        curAlt.epFeedbackMaxPacketSize = static_cast<uint8_t>(basePkt & 0xFF);
                        curAlt.epFeedbackInterval = interval > 0 ? interval : 1;
                    }
                }
            }
        } else if (descType == DT_CS_ENDPOINT && inAudioStreaming && curAltValid) {
            // CS_ENDPOINT attributes reserved for future per-endpoint extension checks
        }

        pos += descLen;
    }

    flushCurrentAlt();

    // 为所有 UAC2 altsetting 补齐默认 Clock Source ID
    const uint8_t defClk = out.defaultClockSourceId();
    for (auto& alt : out.streamingAlts) {
        if (alt.uacVersion == 2 && alt.clockSourceId == 0) {
            alt.clockSourceId = defClk;
        }
    }
    return !out.streamingAlts.empty();
}

} // namespace usb_exclusive
