#include "aaudio_exclusive_engine.h"

#include <cstring>

#ifdef __ANDROID__
#include <aaudio/AAudio.h>
#endif

namespace usb_exclusive {

#ifdef __ANDROID__
namespace {

aaudio_format_t toAAudioFormat(int32_t code) {
    switch (static_cast<PcmFormatCode>(code)) {
        case PcmFormatCode::I16:
            return AAUDIO_FORMAT_PCM_I16;
        case PcmFormatCode::I24_PACKED:
            return AAUDIO_FORMAT_PCM_I24_PACKED;
        case PcmFormatCode::I32:
            return AAUDIO_FORMAT_PCM_I32;
        case PcmFormatCode::FLOAT:
            return AAUDIO_FORMAT_PCM_FLOAT;
        default:
            return AAUDIO_FORMAT_PCM_I16;
    }
}

int32_t fromAAudioFormat(aaudio_format_t fmt) {
    switch (fmt) {
        case AAUDIO_FORMAT_PCM_I16:
            return static_cast<int32_t>(PcmFormatCode::I16);
        case AAUDIO_FORMAT_PCM_I24_PACKED:
            return static_cast<int32_t>(PcmFormatCode::I24_PACKED);
        case AAUDIO_FORMAT_PCM_I32:
            return static_cast<int32_t>(PcmFormatCode::I32);
        case AAUDIO_FORMAT_PCM_FLOAT:
            return static_cast<int32_t>(PcmFormatCode::FLOAT);
        default:
            return 0;
    }
}

int32_t bytesPerSampleForFormat(aaudio_format_t fmt) {
    switch (fmt) {
        case AAUDIO_FORMAT_PCM_I16:
            return 2;
        case AAUDIO_FORMAT_PCM_I24_PACKED:
            return 3;
        case AAUDIO_FORMAT_PCM_I32:
        case AAUDIO_FORMAT_PCM_FLOAT:
            return 4;
        default:
            return 2;
    }
}

} // namespace
#endif

AAudioExclusiveEngine::~AAudioExclusiveEngine() {
    close();
}

void AAudioExclusiveEngine::setDisconnectCallback(DisconnectCallback cb) {
    std::lock_guard<std::mutex> lock(cbMutex_);
    disconnectCb_ = std::move(cb);
}

AAudioOpenResult AAudioExclusiveEngine::open(
    int32_t deviceId,
    int32_t sampleRate,
    int32_t channelCount,
    int32_t formatCode,
    bool requireExclusive
) {
    close();
    AAudioOpenResult result;

#ifndef __ANDROID__
    (void)deviceId;
    (void)sampleRate;
    (void)channelCount;
    (void)formatCode;
    (void)requireExclusive;
    result.status = static_cast<int32_t>(EngineStatus::ERR_OPEN_FAILED);
    return result;
#else
    if (sampleRate <= 0 || channelCount <= 0) {
        result.status = static_cast<int32_t>(EngineStatus::ERR_INVALID_ARG);
        return result;
    }

    std::lock_guard<std::mutex> lock(mutex_);
    disconnected_.store(false, std::memory_order_release);
    started_ = false;
    requestedFormatCode_ = formatCode;

    AAudioStreamBuilder* builder = nullptr;
    aaudio_result_t rc = AAudio_createStreamBuilder(&builder);
    if (rc != AAUDIO_OK || !builder) {
        UE_LOGE("AAudio_createStreamBuilder failed: %s", AAudio_convertResultToText(rc));
        result.status = rc;
        return result;
    }

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    if (deviceId > 0) {
        AAudioStreamBuilder_setDeviceId(builder, deviceId);
    }
    AAudioStreamBuilder_setSampleRate(builder, sampleRate);
    AAudioStreamBuilder_setChannelCount(builder, channelCount);
    AAudioStreamBuilder_setFormat(builder, toAAudioFormat(formatCode));
    AAudioStreamBuilder_setSharingMode(
        builder,
        requireExclusive ? AAUDIO_SHARING_MODE_EXCLUSIVE : AAUDIO_SHARING_MODE_SHARED
    );
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    AAudioStreamBuilder_setErrorCallback(builder, &AAudioExclusiveEngine::onErrorStatic, this);

    AAudioStream* stream = nullptr;
    rc = AAudioStreamBuilder_openStream(builder, &stream);

    // 若某些机型在指定原生位深（如 I24_PACKED）直接拒绝开流，重试一次但不偷偷改采样率！
    if (rc != AAUDIO_OK && formatCode == static_cast<int32_t>(PcmFormatCode::I24_PACKED)) {
        UE_LOGW("AAudio I24_PACKED open failed (%s), retrying with I32 (keeping native sampleRate=%d)",
                AAudio_convertResultToText(rc), sampleRate);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I32);
        rc = AAudioStreamBuilder_openStream(builder, &stream);
    }

    AAudioStreamBuilder_delete(builder);

    if (rc != AAUDIO_OK || !stream) {
        UE_LOGE("AAudioStreamBuilder_openStream failed: %s (reqRate=%d, ch=%d, fmt=%d)",
                AAudio_convertResultToText(rc), sampleRate, channelCount, formatCode);
        result.status = rc;
        return result;
    }

    // 读取实际被系统/HAL 授予的参数（probe-request-verify）
    const int32_t actualRate = AAudioStream_getSampleRate(stream);
    const int32_t actualCh = AAudioStream_getChannelCount(stream);
    const aaudio_format_t actualFmt = AAudioStream_getFormat(stream);
    const aaudio_sharing_mode_t actualSharing = AAudioStream_getSharingMode(stream);
    const aaudio_performance_mode_t actualPerf = AAudioStream_getPerformanceMode(stream);
    const int32_t actualDevId = AAudioStream_getDeviceId(stream);
    const int32_t burst = AAudioStream_getFramesPerBurst(stream);
    const int32_t capacity = AAudioStream_getBufferCapacityInFrames(stream);

    // 针对高码率（>=192kHz）适当增大缓冲避免 xrun 爆音
    int32_t targetMult = 3;
    if (actualRate >= 352800) targetMult = 8;
    else if (actualRate >= 176400) targetMult = 6;
    if (burst > 0) {
        int32_t desiredFrames = burst * targetMult;
        if (desiredFrames > capacity) desiredFrames = capacity;
        AAudioStream_setBufferSizeInFrames(stream, desiredFrames);
    }

    // 回读校验：绝不能接受比请求更窄的位深，也绝不能把整数 PCM 原样送进 FLOAT 流（会产生满幅白噪）
    const aaudio_format_t reqFmt = toAAudioFormat(formatCode);
    const bool reqIsFloat = (reqFmt == AAUDIO_FORMAT_PCM_FLOAT);
    const bool actualIsFloat = (actualFmt == AAUDIO_FORMAT_PCM_FLOAT);
    const int32_t requestedBytes = bytesPerSampleForFormat(reqFmt);
    const int32_t actualBytes = bytesPerSampleForFormat(actualFmt);
    if (actualBytes < requestedBytes || reqIsFloat != actualIsFloat) {
        UE_LOGE("AAudio HAL returned incompatible format: reqFmt=%d(%dB) actualFmt=%d(%dB); rejecting stream",
                static_cast<int>(reqFmt), requestedBytes, static_cast<int>(actualFmt), actualBytes);
        AAudioStream_close(stream);
        result.status = static_cast<int32_t>(EngineStatus::ERR_UNSUPPORTED_RATE);
        return result;
    }
    // 若 HAL 返回更宽的整数容器（如请求 I24_PACKED 实际得到 I32），由 writeBytes 做无损低位补零转换。
    actualFormatCode_ = fromAAudioFormat(actualFmt);
    actualBytesPerSample_ = actualBytes;
    bytesPerFrame_ = actualBytes * actualCh;
    closing_.store(false, std::memory_order_release);

    stream_ = stream;

    result.status = AAUDIO_OK;
    result.actualSampleRate = actualRate;
    result.actualChannelCount = actualCh;
    result.actualFormatCode = actualFormatCode_;
    result.actualSharingMode = static_cast<int32_t>(actualSharing);
    result.actualPerformanceMode = static_cast<int32_t>(actualPerf);
    result.actualDeviceId = actualDevId;
    result.framesPerBurst = burst;
    result.bufferCapacityInFrames = capacity;

    UE_LOGI(
        "AAudio opened | reqRate=%d actualRate=%d | ch=%d | fmt=%d | sharing=%d (0=EXCL) | perf=%d (12=LL) | devId=%d | burst=%d/%d",
        sampleRate, actualRate, actualCh, result.actualFormatCode,
        result.actualSharingMode, result.actualPerformanceMode,
        actualDevId, burst, capacity
    );
    return result;
#endif
}

int32_t AAudioExclusiveEngine::start() {
#ifdef __ANDROID__
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_) return static_cast<int32_t>(EngineStatus::ERR_DISCONNECTED);
    if (started_) return AAUDIO_OK;
    aaudio_result_t rc = AAudioStream_requestStart(stream_);
    if (rc != AAUDIO_OK) {
        UE_LOGE("AAudioStream_requestStart failed: %s", AAudio_convertResultToText(rc));
    } else {
        started_ = true;
    }
    return rc;
#else
    return -1;
#endif
}

int32_t AAudioExclusiveEngine::pause() {
#ifdef __ANDROID__
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_) return 0;
    started_ = false;
    return AAudioStream_requestPause(stream_);
#else
    return -1;
#endif
}

int32_t AAudioExclusiveEngine::flush() {
#ifdef __ANDROID__
    std::lock_guard<std::mutex> lock(mutex_);
    if (!stream_) return 0;
    started_ = false;
    aaudio_result_t pauseRc = AAudioStream_requestPause(stream_);
    if (pauseRc == AAUDIO_OK) {
        aaudio_stream_state_t state = AAudioStream_getState(stream_);
        aaudio_stream_state_t nextState = state;
        int guard = 0;
        while (state != AAUDIO_STREAM_STATE_PAUSED &&
               state != AAUDIO_STREAM_STATE_STOPPED &&
               state != AAUDIO_STREAM_STATE_DISCONNECTED &&
               state != AAUDIO_STREAM_STATE_CLOSED &&
               guard++ < 4) {
            if (AAudioStream_waitForStateChange(stream_, state, &nextState, 50'000'000LL) != AAUDIO_OK) {
                break;
            }
            state = nextState;
        }
    }
    return AAudioStream_requestFlush(stream_);
#else
    return -1;
#endif
}

void AAudioExclusiveEngine::close() {
#ifdef __ANDROID__
    closing_.store(true, std::memory_order_release);
    // 先尝试 requestStop 唤醒可能阻塞中的 AAudioStream_write，再等待写线程退出后安全关闭流
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (stream_) {
            AAudioStream_requestStop(stream_);
            started_ = false;
        }
    }
    std::lock_guard<std::mutex> wlock(writeMutex_);
    AAudioStream* toClose = nullptr;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        toClose = stream_;
        stream_ = nullptr;
        started_ = false;
    }
    if (toClose) {
        AAudioStream_close(toClose);
        UE_LOGI("AAudio stream closed cleanly");
    }
#endif
}

int32_t AAudioExclusiveEngine::writeBytes(const uint8_t* data, int32_t numBytes) {
#ifdef __ANDROID__
    if (!data || numBytes <= 0) return 0;
    if (closing_.load(std::memory_order_acquire) ||
        disconnected_.load(std::memory_order_acquire)) {
        return AAUDIO_ERROR_DISCONNECTED;
    }

    std::lock_guard<std::mutex> wlock(writeMutex_);
    AAudioStream* stream = nullptr;
    int32_t bytesPerFrame = 0;
    int32_t reqFormatCode = 0;
    int32_t actualBps = 0;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        stream = stream_;
        bytesPerFrame = bytesPerFrame_;
        reqFormatCode = requestedFormatCode_;
        actualBps = actualBytesPerSample_;
    }
    if (!stream || bytesPerFrame <= 0 || closing_.load(std::memory_order_acquire)) {
        return AAUDIO_ERROR_DISCONNECTED;
    }

    // 若 HAL 实际授予的整数容器位深宽于请求（如 I24_PACKED -> I32），做无损左对齐补零转换
    const uint8_t* srcPtr = data;
    int32_t srcBytes = numBytes;
    const int32_t reqBps = bytesPerSampleForFormat(toAAudioFormat(reqFormatCode));
    if (reqBps > 0 && actualBps > reqBps) {
        const int32_t samples = numBytes / reqBps;
        if (samples <= 0) return 0;
        const int32_t pad = actualBps - reqBps;
        convertScratch_.assign(static_cast<size_t>(samples) * actualBps, 0);
        for (int32_t i = 0; i < samples; ++i) {
            std::memcpy(
                convertScratch_.data() + static_cast<size_t>(i) * actualBps + pad,
                data + static_cast<size_t>(i) * reqBps,
                static_cast<size_t>(reqBps)
            );
        }
        srcPtr = convertScratch_.data();
        srcBytes = static_cast<int32_t>(convertScratch_.size());
    }

    const int32_t frames = srcBytes / bytesPerFrame;
    if (frames <= 0) return 0;

    // 不持有 mutex_ 执行阻塞写入，pause()/close() 可立即执行 requestPause/requestStop
    const int64_t timeoutNanos = 200'000'000LL;
    const aaudio_result_t writtenFrames = AAudioStream_write(stream, srcPtr, frames, timeoutNanos);
    if (writtenFrames < 0) {
        if (writtenFrames == AAUDIO_ERROR_DISCONNECTED) {
            disconnected_.store(true, std::memory_order_release);
        }
        return writtenFrames;
    }
    // 返回消耗的源字节数（按请求格式的字节比例，保持采样帧对齐）
    if (srcPtr != data) {
        const int32_t channels = bytesPerFrame / actualBps;
        return static_cast<int32_t>(writtenFrames) * channels * reqBps;
    }
    return static_cast<int32_t>(writtenFrames) * bytesPerFrame;
#else
    (void)data;
    (void)numBytes;
    return -1;
#endif
}

void AAudioExclusiveEngine::onErrorStatic(AAudioStream* /*stream*/, void* userData, int32_t error) {
    auto* self = static_cast<AAudioExclusiveEngine*>(userData);
    if (self) self->handleError(error);
}

void AAudioExclusiveEngine::handleError(int32_t error) {
    UE_LOGW("AAudio error callback triggered: code=%d", error);
    disconnected_.store(true, std::memory_order_release);
    DisconnectCallback cb;
    {
        std::lock_guard<std::mutex> lock(cbMutex_);
        cb = disconnectCb_;
    }
    if (cb) cb(error);
}

} // namespace usb_exclusive
