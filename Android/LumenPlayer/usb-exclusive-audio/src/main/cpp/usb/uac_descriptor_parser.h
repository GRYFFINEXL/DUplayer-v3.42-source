#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

namespace usb_exclusive {

struct UacAltSetting {
    uint8_t interfaceNumber = 0;
    uint8_t altSetting = 0;
    uint8_t uacVersion = 1;       // 1 = UAC1, 2 = UAC2
    uint8_t channels = 2;
    uint8_t subslotSize = 0;      // bytes per sample slot (2, 3, or 4)
    uint8_t bitResolution = 0;    // actual valid bits (16, 24, or 32)
    uint8_t formatType = 0;       // 0x01 = FORMAT_TYPE_I
    uint32_t formatTagOrMask = 0; // UAC1 wFormatTag or UAC2 bmFormats
    bool isPcm = false;
    bool isRawDsd = false;        // UAC2 RAW_DATA / Native DSD32 candidate
    uint8_t epOutAddress = 0;     // Isochronous OUT endpoint
    uint16_t epOutMaxPacketSize = 0;
    uint8_t epOutInterval = 1;
    uint8_t epOutAttributes = 0;
    uint8_t epFeedbackAddress = 0; // Optional Async feedback IN endpoint
    uint8_t epFeedbackInterval = 0;
    uint8_t epFeedbackMaxPacketSize = 0;
    uint8_t clockSourceId = 0;    // UAC2 Clock Source entity linked to Input Terminal
    std::vector<uint32_t> discreteRates; // UAC1 discrete rates (if present)
    uint32_t minRate = 0;         // UAC1 continuous range min
    uint32_t maxRate = 0;         // UAC1 continuous range max

    bool isAsyncOut() const {
        // bmAttributes bits [3:2]: 01=Async, 10=Adaptive, 11=Sync
        return ((epOutAttributes >> 2) & 0x03) == 0x01;
    }

    bool supportsUac1Rate(uint32_t rate) const {
        for (uint32_t r : discreteRates) {
            if (r == rate) return true;
        }
        if (minRate > 0 && maxRate >= minRate && rate >= minRate && rate <= maxRate) {
            return true;
        }
        return false;
    }
};

struct UacFeatureUnit {
    uint8_t unitId = 0;
    uint8_t interfaceNumber = 0;
    uint8_t uacVersion = 1;
    bool supportsMasterVolume = false;
    bool supportsChannelVolume = false;
    bool supportsMasterMute = false;
    bool supportsChannelMute = false;
};

struct UacDeviceTopology {
    uint8_t audioControlInterface = 0;
    uint8_t uacVersion = 1; // Highest discovered (1 or 2)
    std::vector<uint8_t> clockSourceIds;
    std::vector<UacFeatureUnit> featureUnits;
    std::vector<UacAltSetting> streamingAlts;

    const UacFeatureUnit* findBestVolumeFeatureUnit() const {
        for (const auto& fu : featureUnits) {
            if (fu.supportsMasterVolume || fu.supportsChannelVolume) return &fu;
        }
        return nullptr;
    }

    uint8_t defaultClockSourceId() const {
        return clockSourceIds.empty() ? 0 : clockSourceIds.front();
    }
};

/**
 * USB Audio Class 1.0 / 2.0 原始描述符解析器（零外部依赖，直接解析 getRawDescriptors()）。
 * 同时支持 Linux/Android host 和单元验证测试。
 */
bool parseUacDescriptors(const uint8_t* raw, size_t len, UacDeviceTopology& out);

} // namespace usb_exclusive
