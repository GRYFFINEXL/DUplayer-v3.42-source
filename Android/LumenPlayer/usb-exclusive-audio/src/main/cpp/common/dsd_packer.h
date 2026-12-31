#pragma once

#include <cstddef>
#include <cstdint>

namespace usb_exclusive {

/**
 * 零分配、位精确 DSD 封包器（DoP v1.1 与 Native DSD 32-bit）。
 *
 * 输入约定：按字节交错的原始 1-bit DSD 流 [L0, R0, L1, R1, ...]，
 * `lsbFirst = true` 表示 DSF 风格每字节 LSB-first，需查表位翻转至 MSB-first。
 */
class DsdPacker {
public:
    DsdPacker() = default;

    void reset() { markerToggle_ = 0; }
    int markerToggle() const { return markerToggle_; }
    void setMarkerToggle(int state) { markerToggle_ = (state & 1); }

    /**
     * 打包为 DoP v1.1 32-bit 小端容器（低 8 位 0x00，高 8 位交替 0x05/0xFA）。
     * 每组输入字节数 = channels * 2，输出字节数 = channels * 4。
     */
    size_t packDoP32(const uint8_t* src, size_t srcBytes, uint32_t channels, bool lsbFirst, uint8_t* dst);

    /**
     * 打包为 DoP v1.1 24-bit 紧凑容器（小端，高 8 位交替 0x05/0xFA）。
     * 每组输入字节数 = channels * 2，输出字节数 = channels * 3。
     */
    size_t packDoP24Packed(const uint8_t* src, size_t srcBytes, uint32_t channels, bool lsbFirst, uint8_t* dst);

    /**
     * 打包为 UAC2 Native DSD 32-bit 帧（每声道每帧 4 字节原始 DSD，MSB-first 大端位序写入）。
     * 每组输入字节数 = channels * 4，输出字节数 = channels * 4。
     */
    size_t packNativeDsd32(const uint8_t* src, size_t srcBytes, uint32_t channels, bool lsbFirst, uint8_t* dst);

    /**
     * 填充静音 DSD 字节（0x69 为 DSD 50% 占空比静音模式，避免切歌/欠载爆音）。
     */
    static void fillDsdSilence(uint8_t* dst, size_t bytes) {
        if (!dst) return;
        for (size_t i = 0; i < bytes; ++i) dst[i] = 0x69;
    }

    /**
     * 填充 DoP v1.1 静音帧（0x69 载荷 + 交替 0x05/0xFA 标记），防止暂停或欠载时 DAC 脱锁爆音。
     */
    static void fillDoPSilence(
        uint8_t* dst,
        size_t bytes,
        uint32_t channels,
        uint32_t subslotSize,
        int& markerToggle
    );

    static uint8_t reverseBits(uint8_t b);

private:
    int markerToggle_ = 0;
};

} // namespace usb_exclusive
