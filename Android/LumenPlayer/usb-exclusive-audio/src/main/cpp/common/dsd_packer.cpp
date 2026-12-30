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
            // UAC2 RAW_DATA / XMOS Native DSD32 惯例：每声道 4 字节 MSB-first 传输
            for (int k = 3; k >= 0; --k) {
                uint8_t b = src[s + static_cast<size_t>(k) * channels + ch];
                if (lsbFirst) b = kBitRev.lut[b];
                dst[d++] = b;
            }
        }
        s += groupIn;
    }
    return d;
}

} // namespace usb_exclusive
