# USB 独占输出（Bit-perfect）Android 源码模块

适用于 **Android 12 (API 31) 及以上**（`minSdk 31`, `compileSdk/targetSdk 34+`）的即插即用 Library Module（Kotlin + C++ NDK，零外部 libusb 二进制依赖）。

## 快速开始

1. 解压后将 `usb-exclusive-audio/` 目录复制到你现有 Android 工程根目录（与 `app/` 同级）。
2. 阅读 [INTEGRATION_GUIDE.md](./INTEGRATION_GUIDE.md) 完成 3 步 Gradle / Manifest 接入与解码器适配。
3. 阅读 [VERIFICATION_GUIDE.md](./VERIFICATION_GUIDE.md) 按验收清单实测验证（USB 授权弹窗、`adb logcat -s UsbExclusiveAudio`、DAC 屏显码率跳动）。

## 分层输出路线

- **Tier 1（真·全局硬件独占）**：`UsbDirectBackend` + `usb_direct_engine.cpp`（Linux `usbdevfs` 分离内核 `snd-usb-audio`，直控 UAC1/UAC2 时钟并 `GET_CUR` 回读校验，支持 Native DSD32 / DoP v1.1 与 DAC 硬件音量）
- **Tier 2（Android 14+ 官方位完美）**：`Api34BitPerfectBackend`（`getSupportedMixerAttributes()` 探测 → `setPreferredMixerAttributes()` 请求 → 回读校验；未开放时诚实降级）
- **Tier 3a（高保真回退）**：`AAudioExclusiveBackend` + `aaudio_exclusive_engine.cpp`（`AAUDIO_SHARING_MODE_EXCLUSIVE` + `LOW_LATENCY`，明示仍在 AudioFlinger 链路内）
- **Tier 3b（原生位深保底）**：`AudioTrackHiResBackend`（API 31+ `ENCODING_PCM_24BIT_PACKED` / `ENCODING_PCM_32BIT`）

## 目录速览

```text
usb-exclusive-audio/
├── build.gradle.kts
├── consumer-rules.pro
├── README.md
├── INTEGRATION_GUIDE.md
├── VERIFICATION_GUIDE.md
├── tests/host_unit_tests.cpp
└── src/main/
    ├── AndroidManifest.xml
    ├── cpp/
    │   ├── CMakeLists.txt
    │   ├── jni_bridge.cpp
    │   ├── common/ (audio_types.h, spsc_ring_buffer.h, dsd_packer.h/.cpp)
    │   ├── aaudio/ (aaudio_exclusive_engine.h/.cpp)
    │   └── usb/    (uac_descriptor_parser.h/.cpp, usb_direct_engine.h/.cpp)
    ├── res/
    │   ├── layout/fragment_usb_exclusive_settings.xml
    │   ├── values/strings.xml
    │   └── xml/usb_dac_device_filter.xml
    └── kotlin/com/musicplayer/usbexclusive/
        ├── backend/
        ├── config/
        ├── engine/
        ├── logging/
        ├── model/
        ├── service/
        ├── source/
        ├── storage/
        ├── ui/
        └── usb/
```

## 宿主机 C++ 单元测试

```bash
g++ -std=c++17 -O2 -Wall -Wextra -Werror -fno-exceptions -fno-rtti \
    -Isrc/main/cpp -Isrc/main/cpp/common -Isrc/main/cpp/usb -Isrc/main/cpp/aaudio \
    src/main/cpp/common/dsd_packer.cpp \
    src/main/cpp/usb/uac_descriptor_parser.cpp \
    src/main/cpp/usb/usb_direct_engine.cpp \
    src/main/cpp/aaudio/aaudio_exclusive_engine.cpp \
    tests/host_unit_tests.cpp \
    -lpthread -o /tmp/usb_excl_tests && /tmp/usb_excl_tests
```
