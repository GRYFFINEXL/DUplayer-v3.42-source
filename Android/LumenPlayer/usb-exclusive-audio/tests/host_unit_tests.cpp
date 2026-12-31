#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include "common/audio_types.h"
#include "common/dsd_packer.h"
#include "common/spsc_ring_buffer.h"
#include "usb/uac_descriptor_parser.h"
#include "usb/usb_direct_engine.h"

using namespace usb_exclusive;

static void testBitReverseAndDoP32() {
    assert(DsdPacker::reverseBits(0x80) == 0x01);
    assert(DsdPacker::reverseBits(0xA5) == 0xA5);
    assert(DsdPacker::reverseBits(0xB2) == 0x4D);

    // 2 channels, 2 bytes per channel => 4 input bytes => 1 DoP32 frame (8 bytes output)
    const uint8_t src[8] = {
        0x11, 0x22, 0x33, 0x44, // group 0: L=[0x11,0x33], R=[0x22,0x44]
        0x55, 0x66, 0x77, 0x88  // group 1: L=[0x55,0x77], R=[0x66,0x88]
    };
    uint8_t dst[16]{};
    DsdPacker packer;
    size_t n = packer.packDoP32(src, sizeof(src), 2, /*lsbFirst=*/false, dst);
    assert(n == 16);

    // Group 0 marker must be 0x05
    assert(dst[0] == 0x00 && dst[1] == 0x33 && dst[2] == 0x11 && dst[3] == 0x05);
    assert(dst[4] == 0x00 && dst[5] == 0x44 && dst[6] == 0x22 && dst[7] == 0x05);
    // Group 1 marker must alternate to 0xFA
    assert(dst[8] == 0x00 && dst[9] == 0x77 && dst[10] == 0x55 && dst[11] == 0xFA);
    assert(dst[12] == 0x00 && dst[13] == 0x88 && dst[14] == 0x66 && dst[15] == 0xFA);

    // Test DoP24 packed with LSB-first bit reversal (DSF style)
    uint8_t dst24[6]{};
    packer.reset();
    const uint8_t dsfSrc[4] = {0x80, 0x40, 0x01, 0x02};
    size_t n24 = packer.packDoP24Packed(dsfSrc, sizeof(dsfSrc), 2, /*lsbFirst=*/true, dst24);
    assert(n24 == 6);
    assert(dst24[0] == 0x80 && dst24[1] == 0x01 && dst24[2] == 0x05);
    assert(dst24[3] == 0x40 && dst24[4] == 0x02 && dst24[5] == 0x05);

    std::printf("[PASS] DoP32 / DoP24Packed / LSB-first bit reversal\n");
}

static void testNativeDsd32() {
    // 2 channels, 4 bytes/ch => 8 bytes in => 8 bytes out (DSD_U32_BE chronological order)
    const uint8_t src[8] = {
        0x10, 0x20, // byte 0 (L,R) earliest
        0x11, 0x21, // byte 1 (L,R)
        0x12, 0x22, // byte 2 (L,R)
        0x13, 0x23  // byte 3 (L,R) latest
    };
    uint8_t dst[8]{};
    DsdPacker packer;
    size_t n = packer.packNativeDsd32(src, sizeof(src), 2, false, dst);
    assert(n == 8);
    // DSD_U32_BE chronological per channel: L=[10,11,12,13], R=[20,21,22,23]
    assert(dst[0] == 0x10 && dst[1] == 0x11 && dst[2] == 0x12 && dst[3] == 0x13);
    assert(dst[4] == 0x20 && dst[5] == 0x21 && dst[6] == 0x22 && dst[7] == 0x23);

    // Verify LSB-first bit reversal preserves chronological byte order
    const uint8_t srcLsb[8] = { 0x80, 0x40, 0x01, 0x02, 0xB2, 0xA5, 0xFF, 0x00 };
    uint8_t dstLsb[8]{};
    assert(packer.packNativeDsd32(srcLsb, sizeof(srcLsb), 2, true, dstLsb) == 8);
    assert(dstLsb[0] == 0x01 && dstLsb[1] == 0x80 && dstLsb[2] == 0x4D && dstLsb[3] == 0xFF);
    assert(dstLsb[4] == 0x02 && dstLsb[5] == 0x40 && dstLsb[6] == 0xA5 && dstLsb[7] == 0x00);

    // Verify DoP silence generates valid alternating 0x05/0xFA markers with 0x69 payload
    uint8_t dopSil[16]{};
    int toggle = 0;
    DsdPacker::fillDoPSilence(dopSil, sizeof(dopSil), 2, 4, toggle);
    assert(dopSil[0] == 0x00 && dopSil[1] == 0x69 && dopSil[2] == 0x69 && dopSil[3] == 0x05);
    assert(dopSil[4] == 0x00 && dopSil[5] == 0x69 && dopSil[6] == 0x69 && dopSil[7] == 0x05);
    assert(dopSil[8] == 0x00 && dopSil[9] == 0x69 && dopSil[10] == 0x69 && dopSil[11] == 0xFA);
    assert(dopSil[12] == 0x00 && dopSil[13] == 0x69 && dopSil[14] == 0x69 && dopSil[15] == 0xFA);
    assert(toggle == 0);
    std::printf("[PASS] Native DSD32 (DSD_U32_BE) and DoP silence packing\n");
}

static void testSpscRingBuffer() {
    SpscRingBuffer ring(1024);
    assert(ring.capacity() == 1024);

    std::vector<uint8_t> in(700);
    for (size_t i = 0; i < in.size(); ++i) in[i] = static_cast<uint8_t>(i & 0xFF);
    assert(ring.write(in.data(), in.size()) == 700);
    assert(ring.availableRead() == 700);

    std::vector<uint8_t> out(500);
    assert(ring.read(out.data(), out.size()) == 500);
    assert(std::memcmp(in.data(), out.data(), 500) == 0);
    assert(ring.availableRead() == 200);

    // Wrap-around write/read
    assert(ring.write(in.data(), 600) == 600);
    assert(ring.availableRead() == 800);
    std::vector<uint8_t> out2(800);
    assert(ring.read(out2.data(), 800) == 800);
    assert(std::memcmp(in.data() + 500, out2.data(), 200) == 0);
    assert(std::memcmp(in.data(), out2.data() + 200, 600) == 0);

    // Frame-aligned write must never split an 8-byte stereo 32-bit frame
    std::vector<uint8_t> frameData(1024, 0xAB);
    assert(ring.writeAligned(frameData.data(), 1020, 8) == 1016);
    assert(ring.availableRead() == 1016);
    // Remaining free space is 8 bytes; writing 12 bytes with align=8 writes exactly 8
    assert(ring.writeAligned(frameData.data(), 12, 8) == 8);
    assert(ring.availableRead() == 1024);
    // Lock-free consumer flush discards all unread bytes safely
    ring.discardAllConsumer();
    assert(ring.availableRead() == 0);
    assert(ring.availableWrite() == 1024);

    // Resize test (for 384k/768kHz high-res scaling)
    ring.resize(4 * 1024 * 1024);
    assert(ring.capacity() == 4 * 1024 * 1024);
    assert(ring.availableRead() == 0);
    std::printf("[PASS] SpscRingBuffer wrap-around, aligned write, consumer flush, and hi-res resize\n");
}

static void testUac2DescriptorParser() {
    // Synthetic minimal UAC2 descriptor:
    // - AudioControl iface 0 (proto 0x20) + Clock Source (id=0x29) + Feature Unit (id=0x0A, master vol+mute RW)
    // - AudioStreaming iface 1 alt 1 (PCM 32-bit, 2ch, EP OUT 0x01 async HS 2x512=1024, EP FB 0x81)
    // - AudioStreaming iface 1 alt 2 (RAW_DATA Native DSD32, 2ch, EP OUT 0x01 async)
    // - Second Configuration descriptor must be ignored (no multi-config bleed)
    const std::vector<uint8_t> desc = {
        // Configuration descriptor #1 (9 bytes)
        9, 0x02, 0x00, 0x00, 2, 1, 0, 0x80, 50,

        // AudioControl Interface (iface=0, alt=0, class=1, sub=1, proto=0x20)
        9, 0x04, 0, 0, 0, 0x01, 0x01, 0x20, 0,
        // Clock Source v2 (len=8, type=0x24, subtype=0x0A, clockId=0x29, attr=3, controls=7, assocTerm=0, iClock=0)
        8, 0x24, 0x0A, 0x29, 0x03, 0x07, 0x00, 0x00,
        // Feature Unit v2 (len=14, type=0x24, subtype=0x06, unitId=0x0A, srcId=0x01, masterCtrl=0x0F(RW), ch1Ctrl=0x0F(RW), iFeat=0)
        14, 0x24, 0x06, 0x0A, 0x01, 0x0F, 0x00, 0x00, 0x00, 0x0F, 0x00, 0x00, 0x00, 0x00,
        // Read-only Feature Unit v2 (masterCtrl=0x05 -> 0b01 RO mute + 0b01 RO vol -> must NOT claim writable!)
        14, 0x24, 0x06, 0x0B, 0x01, 0x05, 0x00, 0x00, 0x00, 0x05, 0x00, 0x00, 0x00, 0x00,

        // AudioStreaming Interface (iface=1, alt=1, 2 endpoints, class=1, sub=2, proto=0x20)
        9, 0x04, 1, 1, 2, 0x01, 0x02, 0x20, 0,
        // AS_GENERAL v2 (len=16, PCM bit0)
        16, 0x24, 0x01, 0x01, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x02, 0x03, 0x00, 0x00, 0x00, 0x00,
        // AS_FORMAT_TYPE v2 (len=6, Type I, subslot=4, bitRes=32)
        6, 0x24, 0x02, 0x01, 4, 32,
        // Isochronous OUT Endpoint (ep=0x01, attr=0x05=Iso+Async, wMaxPacketSize=0x0A00 -> mult=2 * 512 = 1024, interval=1)
        7, 0x05, 0x01, 0x05, 0x00, 0x0A, 0x01,
        // Feedback IN Endpoint (ep=0x81, attr=0x11=Iso+Feedback, maxPkt=4, interval=4)
        7, 0x05, 0x81, 0x11, 0x04, 0x00, 0x04,
        // Regular Iso IN mic endpoint (ep=0x82, attr=0x05=Iso+Data(usage=0), maxPkt=192) -> must NOT overwrite feedback EP
        7, 0x05, 0x82, 0x05, 0xC0, 0x00, 0x01,

        // AudioStreaming Interface (iface=1, alt=2, 1 endpoint, Native DSD32 via RAW_DATA bit31)
        9, 0x04, 1, 2, 1, 0x01, 0x02, 0x20, 0,
        // AS_GENERAL v2 (bmFormats = 0x80000000 RAW_DATA)
        16, 0x24, 0x01, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x80, 0x02, 0x03, 0x00, 0x00, 0x00, 0x00,
        // AS_FORMAT_TYPE v2 (subslot=4, bitRes=32)
        6, 0x24, 0x02, 0x01, 4, 32,
        // Isochronous OUT Endpoint (ep=0x01, attr=0x05, maxPkt=512, interval=1)
        7, 0x05, 0x01, 0x05, 0x00, 0x02, 0x01,

        // Configuration descriptor #2 (must be ignored!)
        9, 0x02, 0x00, 0x00, 1, 2, 0, 0x80, 50,
        9, 0x04, 2, 1, 1, 0x01, 0x02, 0x20, 0,
        16, 0x24, 0x01, 0x01, 0x00, 0x01, 0x01, 0x00, 0x00, 0x00, 0x02, 0x03, 0x00, 0x00, 0x00, 0x00,
        6, 0x24, 0x02, 0x01, 2, 16,
        7, 0x05, 0x03, 0x05, 0x00, 0x01, 0x01
    };

    UacDeviceTopology topo;
    assert(parseUacDescriptors(desc.data(), desc.size(), topo));
    assert(topo.uacVersion == 2);
    assert(topo.audioControlInterface == 0);
    assert(topo.defaultClockSourceId() == 0x29);

    assert(topo.featureUnits.size() == 2);
    assert(topo.featureUnits[0].supportsMasterVolume && topo.featureUnits[0].supportsMasterMute);
    // Read-only Feature Unit (0b01) must NOT report writable controls
    assert(!topo.featureUnits[1].supportsMasterVolume && !topo.featureUnits[1].supportsMasterMute);
    assert(!topo.featureUnits[1].supportsChannelVolume && !topo.featureUnits[1].supportsChannelMute);

    const auto* fu = topo.findBestVolumeFeatureUnit();
    assert(fu != nullptr);
    assert(fu->unitId == 0x0A);

    // Must ignore Config #2's streaming alt -> exactly 2 streaming alts
    assert(topo.streamingAlts.size() == 2);
    const auto& pcmAlt = topo.streamingAlts[0];
    assert(pcmAlt.isPcm && !pcmAlt.isRawDsd);
    assert(pcmAlt.altSetting == 1 && pcmAlt.subslotSize == 4 && pcmAlt.bitResolution == 32);
    assert(pcmAlt.epOutAddress == 0x01 && pcmAlt.isAsyncOut());
    assert(pcmAlt.epOutMaxPacketSize == 1024); // HS 2x512 multiplier decoded!
    assert(pcmAlt.epFeedbackAddress == 0x81);  // Not overwritten by mic endpoint 0x82!
    assert(pcmAlt.clockSourceId == 0x29);

    const auto& dsdAlt = topo.streamingAlts[1];
    assert(dsdAlt.isRawDsd && !dsdAlt.isPcm);
    assert(dsdAlt.altSetting == 2 && dsdAlt.subslotSize == 4 && dsdAlt.bitResolution == 32);

    // Probe via UsbDirectEngine wrapper
    UsbDirectEngine engine;
    auto probe = engine.probeDescriptors(desc.data(), desc.size());
    assert(probe.status == 0);
    assert(probe.uacVersion == 2);
    assert(probe.clockSourceId == 0x29);
    assert(probe.featureUnitId == 0x0A);
    assert(probe.hasHwVolume && probe.hasHwMute);

    std::printf("[PASS] UAC2 descriptor parser (multi-config, RW FU, HS maxPkt, feedback usage, DSD32)\n");
}

static void testUac1DescriptorParser() {
    const std::vector<uint8_t> desc = {
        9, 0x04, 0, 0, 0, 0x01, 0x01, 0x00, 0,
        // Feature Unit v1 (len=9, unitId=2, src=1, bControlSize=1, master=0x03(mute+vol), ch1=0x02, iFeat=0)
        9, 0x24, 0x06, 2, 1, 1, 0x03, 0x02, 0,
        // AudioStreaming iface 1 alt 1 (UAC1)
        9, 0x04, 1, 1, 1, 0x01, 0x02, 0x00, 0,
        7, 0x24, 0x01, 1, 1, 0x01, 0x00, // PCM
        // Format Type I with 2 discrete rates: 44100 (0x00AC44), 96000 (0x017700)
        14, 0x24, 0x02, 0x01, 2, 3, 24, 2,
        0x44, 0xAC, 0x00,
        0x00, 0x77, 0x01,
        // Iso OUT Endpoint
        7, 0x05, 0x02, 0x09, 0x40, 0x02, 0x01
    };

    UacDeviceTopology topo;
    assert(parseUacDescriptors(desc.data(), desc.size(), topo));
    assert(topo.uacVersion == 1);
    assert(topo.streamingAlts.size() == 1);
    const auto& alt = topo.streamingAlts[0];
    assert(alt.isPcm && alt.channels == 2 && alt.subslotSize == 3 && alt.bitResolution == 24);
    assert(alt.supportsUac1Rate(44100));
    assert(alt.supportsUac1Rate(96000));
    assert(!alt.supportsUac1Rate(192000));
    assert(topo.findBestVolumeFeatureUnit() != nullptr);
    assert(topo.findBestVolumeFeatureUnit()->supportsMasterVolume);

    std::printf("[PASS] UAC1 descriptor parser (discrete rates + 24-bit + HW volume)\n");
}

int main() {
    testBitReverseAndDoP32();
    testNativeDsd32();
    testSpscRingBuffer();
    testUac2DescriptorParser();
    testUac1DescriptorParser();
    std::printf("ALL HOST UNIT TESTS PASSED!\n");
    return 0;
}
