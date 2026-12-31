#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <mutex>
#include <vector>

#include "audio_types.h"

struct AAudioStreamStruct;
typedef struct AAudioStreamStruct AAudioStream;

namespace usb_exclusive {

struct AAudioOpenResult {
    int32_t status = static_cast<int32_t>(EngineStatus::ERR_OPEN_FAILED);
    int32_t actualSampleRate = 0;
    int32_t actualChannelCount = 0;
    int32_t actualFormatCode = 0;
    int32_t actualSharingMode = 1;     // 0=EXCLUSIVE, 1=SHARED
    int32_t actualPerformanceMode = 10; // 12=LOW_LATENCY
    int32_t actualDeviceId = 0;
    int32_t framesPerBurst = 0;
    int32_t bufferCapacityInFrames = 0;
};

/**
 * Android NDK AAudio 独占高保真引擎（Tier 3a）。
 *
 * - 以文件原生采样率与位深打开流，不插入 SRC
 * - 优先 AAUDIO_SHARING_MODE_EXCLUSIVE + AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
 * - 使用 USAGE_MEDIA / CONTENT_TYPE_MUSIC
 * - probe-request-verify 读取并回传所有实际授权属性（如 HAL 强制锁 48kHz，如实暴露）
 * - 使用错误回调监听 USB 热拔出与被系统抢占，避免音频线程阻塞/崩溃
 */
class AAudioExclusiveEngine {
public:
    using DisconnectCallback = std::function<void(int32_t errorCode)>;

    AAudioExclusiveEngine() = default;
    ~AAudioExclusiveEngine();

    AAudioExclusiveEngine(const AAudioExclusiveEngine&) = delete;
    AAudioExclusiveEngine& operator=(const AAudioExclusiveEngine&) = delete;

    void setDisconnectCallback(DisconnectCallback cb);

    AAudioOpenResult open(
        int32_t deviceId,
        int32_t sampleRate,
        int32_t channelCount,
        int32_t formatCode,
        bool requireExclusive
    );

    int32_t start();
    int32_t pause();
    int32_t flush();
    void close();

    /**
     * 阻塞写入原始 PCM 字节（无软件增益/无 SRC）。
     * @return 实际写入字节数；负值表示错误（-899 = AAUDIO_ERROR_DISCONNECTED）。
     */
    int32_t writeBytes(const uint8_t* data, int32_t numBytes);

    bool isDisconnected() const { return disconnected_.load(std::memory_order_acquire); }

private:
    static void onErrorStatic(AAudioStream* stream, void* userData, int32_t error);
    void handleError(int32_t error);

    std::mutex mutex_;
    std::mutex writeMutex_;
    AAudioStream* stream_ = nullptr;
    int32_t bytesPerFrame_ = 4;
    int32_t requestedFormatCode_ = 0;
    int32_t actualFormatCode_ = 0;
    int32_t actualBytesPerSample_ = 0;
    bool started_ = false;
    std::vector<uint8_t> convertScratch_;
    std::atomic<bool> closing_{false};
    std::atomic<bool> disconnected_{false};

    std::mutex cbMutex_;
    DisconnectCallback disconnectCb_;
};

} // namespace usb_exclusive
