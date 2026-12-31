#include "dsd_packer.h"

namespace usb_exclusive {

namespace {
constexpr uint8_t makeBitReverse(uint8_t v) {
    uint8_t r = 0;
    for (int i = 0; i < 8; ++i) {
        r = static_cast<uint8_t>((r << 1) | (v & 1));
        v = static_cast<uint8_t>(v >> 1);
    }
    return r;
}

struct BitReverseTable {
    uint8_t lut[256]{};
    constexpr BitReverseTable() {
        for (int i = 0; i < 256; ++i) {
            lut[i] = makeBitReverse(static_cast<uint8_t>(i));
        }
    }
};

constexpr BitReverseTable kBitRev{};
} // namespace

uint8_t DsdPacker::reverseBits(uint8_t b) {
    return kBitRev.lut[b];
}

size_t DsdPacker::packDoP32(
    const uint8_t* src,
    size_t srcBytes,
    uint32_t channels,
    bool lsbFirst,
    uint8_t* dst
) {
    if (!src || !dst || channels == 0) return 0;
    const size_t groupIn = channels * 2;
    const size_t groups = srcBytes / groupIn;
    size_t s = 0;
    size_t d = 0;
    for (size_t g = 0; g < groups; ++g) {
        const uint8_t marker = (markerToggle_ & 1) == 0 ? 0x05 : 0xFA;
        markerToggle_ ^= 1;
        for (uint32_t ch = 0; ch < channels; ++ch) {
            uint8_t b0 = src[s + ch];
            uint8_t b1 = src[s + channels + ch];
            if (lsbFirst) {
                b0 = kBitRev.lut[b0];
                b1 = kBitRev.lut[b1];
            }
            dst[d++] = 0x00;
            dst[d++] = b1;
            dst[d++] = b0;
            dst[d++] = marker;
        }
        s += groupIn;
    }
    return d;
}

size_t DsdPacker::packDoP24Packed(
    const uint8_t* src,
    size_t srcBytes,
    uint32_t channels,
    bool lsbFirst,
    uint8_t* dst
) {
    if (!src || !dst || channels == 0) return 0;
    const size_t groupIn = channels * 2;
    const size_t groups = srcBytes / groupIn;
    size_t s = 0;
    size_t d = 0;
    for (size_t g = 0; g < groups; ++g) {
        const uint8_t marker = (markerToggle_ & 1) == 0 ? 0x05 : 0xFA;
        markerToggle_ ^= 1;
        for (uint32_t ch = 0; ch < channels; ++ch) {
            uint8_t b0 = src[s + ch];
            uint8_t b1 = src[s + channels + ch];
            if (lsbFirst) {
                b0 = kBitRev.lut[b0];
                b1 = kBitRev.lut[b1];
            }
            dst[d++] = b1;
            dst[d++] = b0;
            dst[d++] = marker;
        }
        s += groupIn;
    }
    return d;
}

size_t DsdPacker::packNativeDsd32(
    const uint8_t* src,
    size_t srcBytes,
    uint32_t channels,
    bool lsbFirst,
    uint8_t* dst
) {
    if (!src || !dst || channels == 0) return 0;
    const size_t groupIn = channels * 4;
    const size_t groups = srcBytes / groupIn;
    size_t s = 0;
    size_t d = 0;
    for (size_t g = 0; g < groups; ++g) {
        for (uint32_t ch = 0; ch < channels; ++ch) {
            // UAC2 RAW_DATA / XMOS / Amanero Native DSD32 (SNDRV_PCM_FORMAT_DSD_U32_BE)：
            // 按时间先后顺序将每声道 4 字节写入 USB 线序 [b0, b1, b2, b3]，每字节 MSB-first。
            for (int k = 0; k < 4; ++k) {
                uint8_t b = src[s + static_cast<size_t>(k) * channels + ch];
                if (lsbFirst) b = kBitRev.lut[b];
                dst[d++] = b;
            }
        }
        s += groupIn;
    }
    return d;
}

void DsdPacker::fillDoPSilence(
    uint8_t* dst,
    size_t bytes,
    uint32_t channels,
    uint32_t subslotSize,
    int& markerToggle
) {
    if (!dst || bytes == 0 || channels == 0 || (subslotSize != 3 && subslotSize != 4)) return;
    const size_t frameBytes = static_cast<size_t>(channels) * subslotSize;
    const size_t frames = bytes / frameBytes;
    size_t d = 0;
    for (size_t f = 0; f < frames; ++f) {
        const uint8_t marker = (markerToggle & 1) == 0 ? 0x05 : 0xFA;
        markerToggle ^= 1;
        for (uint32_t ch = 0; ch < channels; ++ch) {
            if (subslotSize == 4) {
                dst[d++] = 0x00;
                dst[d++] = 0x69;
                dst[d++] = 0x69;
                dst[d++] = marker;
            } else {
                dst[d++] = 0x69;
                dst[d++] = 0x69;
                dst[d++] = marker;
            }
        }
    }
    while (d < bytes) dst[d++] = 0x00;
}

} // namespace usb_exclusive
