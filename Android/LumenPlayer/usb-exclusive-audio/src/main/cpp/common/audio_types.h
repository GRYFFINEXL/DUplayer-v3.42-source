#pragma once

#include <cstdint>

#ifdef __ANDROID__
#include <android/log.h>
#define UE_LOG_TAG "UsbExclusiveAudio"
#define UE_LOGI(...) __android_log_print(ANDROID_LOG_INFO, UE_LOG_TAG, __VA_ARGS__)
#define UE_LOGW(...) __android_log_print(ANDROID_LOG_WARN, UE_LOG_TAG, __VA_ARGS__)
#define UE_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, UE_LOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define UE_LOGI(...) do { std::printf("[I] "); std::printf(__VA_ARGS__); std::printf("\n"); } while (0)
#define UE_LOGW(...) do { std::printf("[W] "); std::printf(__VA_ARGS__); std::printf("\n"); } while (0)
#define UE_LOGE(...) do { std::fprintf(stderr, "[E] "); std::fprintf(stderr, __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace usb_exclusive {

enum class PcmFormatCode : int32_t {
    I16 = 1,
    I24_PACKED = 2,
    I32 = 3,
    FLOAT = 4
};

enum class DsdTransferMode : int32_t {
    NONE = 0,
    NATIVE_DSD = 1,
    DOP = 2
};

enum class EngineStatus : int32_t {
    OK = 0,
    ERR_INVALID_ARG = -1,
    ERR_UNSUPPORTED_RATE = -2,
    ERR_UNSUPPORTED_DSD = -3,
    ERR_CLAIM_FAILED = -4,
    ERR_CONTROL_TRANSFER = -5,
    ERR_OPEN_FAILED = -6,
    ERR_DISCONNECTED = -7
};

inline uint32_t read_u16_le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8);
}

inline uint32_t read_u24_le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16);
}

inline uint32_t read_u32_le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) |
           (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) |
           (static_cast<uint32_t>(p[3]) << 24);
}

inline int16_t read_i16_le(const uint8_t* p) {
    return static_cast<int16_t>(read_u16_le(p));
}

inline void write_u16_le(uint8_t* p, uint16_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
}

inline void write_u24_le(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
}

inline void write_u32_le(uint8_t* p, uint32_t v) {
    p[0] = static_cast<uint8_t>(v & 0xFF);
    p[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
    p[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
    p[3] = static_cast<uint8_t>((v >> 24) & 0xFF);
}

} // namespace usb_exclusive
