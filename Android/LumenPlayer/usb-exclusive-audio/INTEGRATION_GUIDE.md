# USB 独占输出（Bit-Perfect）源码接入指南

本模块是**可直接嵌入现有 Android 音乐播放器工程的独立 Library Module 源码**（Kotlin + C++ NDK，zero-libusb 外部二进制依赖，`minSdk 31`、`targetSdk 34+`）。

---

## 1. 模块目录结构

将 `usb-exclusive-audio/` 目录整个复制到你现有 Android 工程根目录（与 `app/` 同级）：

```text
YourMusicPlayer/
├── settings.gradle.kts
├── app/
└── usb-exclusive-audio/        ← 本模块源码
    ├── build.gradle.kts
    ├── consumer-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── cpp/                ← AAudio + Linux usbdevfs UAC1/2 引擎 + DoP/Native DSD 封包
        ├── res/                ← USB 设备过滤 XML、设置页布局、文案
        └── kotlin/com/musicplayer/usbexclusive/
            ├── model/          ← AudioSpec、RouteTier、DsdMode、OutputSessionReport
            ├── config/         ← 设置开关（默认关闭）
            ├── logging/        ← 统一诊断日志器（TAG=UsbExclusiveAudio）
            ├── usb/            ← 热插拔广播 + AudioDeviceCallback + 权限弹窗
            ├── source/         ← AudioSampleSource 接口 + 内置 WAV/DSF/DFF 零损直读
            ├── backend/        ← USB Direct / API 34+ BIT_PERFECT / AAudio / AudioTrack 四大后端
            ├── engine/         ← AudioMode/Focus 守卫 + UsbExclusiveAudioEngine 主控调度
            ├── service/        ← 前台保活服务 UsbExclusivePlaybackService
            ├── storage/        ← Android 12+ MediaStore + SAF 扫描（兼容 .dsf/.dff）
            └── ui/             ← 即插即用设置页 UsbExclusiveSettingsFragment
```

---

## 2. 工程配置（3 步）

### Step 1：在 `settings.gradle.kts` 中引入模块
```kotlin
include(":app", ":usb-exclusive-audio")
```

### Step 2：在 `app/build.gradle.kts` 添加依赖
```kotlin
android {
    defaultConfig {
        minSdk = 31
        // targetSdk 建议 34+
    }
}

dependencies {
    implementation(project(":usb-exclusive-audio"))
}
```

> **提示**：库模块自带 `CMakeLists.txt`，首次 Sync 会自动用 Android NDK 编译 `libusb_exclusive_audio.so`（依赖系统 `aaudio` 与 `log`，无需手动下载/编译 libusb.a）。如你本地 NDK/CMake 版本不同，可在 `usb-exclusive-audio/build.gradle.kts` 调整 `externalNativeBuild.cmake.version`。

### Step 3：确认权限合并（AndroidManifest）
库模块的 `AndroidManifest.xml` 已声明并会自动合并：
- `android.permission.MODIFY_AUDIO_SETTINGS`（Android 14+ 官方 `setPreferredMixerAttributes` 必需）
- `android.permission.FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PLAYBACK`
- `android.permission.WAKE_LOCK` / `POST_NOTIFICATIONS`
- `android.permission.READ_MEDIA_AUDIO` + `READ_EXTERNAL_STORAGE (maxSdkVersion="32")`
- `<uses-feature android:name="android.hardware.usb.host" android:required="false" />`

若希望插入 USB DAC 时自动提示授权弹窗，可在你宿主机主 `Activity` 的 `<intent-filter>` 中补充（**可选**，不加也可以在设置页点击“请求 USB DAC 权限”主动弹窗）：
```xml
<intent-filter>
    <action android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" />
</intent-filter>
<meta-data
    android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED"
    android:resource="@xml/usb_dac_device_filter" />
```

---

## 3. 接入现有播放器（最小侵入，兼容原有 App）

### 3.1 启动/绑定前台服务
```kotlin
// 在 MainActivity / PlayerController 启动时
UsbExclusivePlaybackService.start(context)

// Bind 后取得引擎实例：
val engine: UsbExclusiveAudioEngine = binder.engine
```

### 3.2 起播分流：开关关闭时 100% 走你原来的播放器
```kotlin
fun playTrack(uri: Uri, title: String) {
    if (engine.canHandleExclusiveNow()) {
        // 独占开启 + 当前处于纯音频模式(MODE_NORMAL) + 已插入 USB DAC
        lifecycleScope.launch {
            val source = AudioSampleSource.openBuiltIn(context, uri, title)
            // 若是 FLAC/ALAC/APE 等格式，请传入你自己的 AudioSampleSource 适配器（见 3.4）
            engine.playSource(source).onSuccess { report ->
                // report 中包含实际路线、实际采样率/位深、是否真正 BIT_PERFECT
                updateNowPlayingBadge(report)
            }.onFailure { err ->
                // 明确错误提示，必要时让用户选择是否回退系统播放器
                showToast("USB 独占打开失败：${err.message}")
            }
        }
    } else {
        // 默认关闭 / 无 DAC / 通话模式 → 完全走你原来的 ExoPlayer / MediaPlayer
        legacyPlayer.play(uri)
    }
}
```

### 3.3 自动切歌跟随采样率
```kotlin
engine.onTrackCompleted = {
    val next = playlist.nextOrNull()
    if (next != null) {
        playTrack(next.uri, next.title) // engine 会自动对比并切换 DAC 时钟 44.1k→96k→192k→384k→768k
    }
}

engine.onFallbackToSystemPlayer = { reason ->
    // 用户关闭独占开关后立即恢复宿主机常规播放
    resumeLegacyPlayerAtCurrentPosition()
}
```

### 3.4 把你现有的 FLAC/ALAC/FFmpeg 解码器接入 `AudioSampleSource`
只要让你的解码器输出**未重采样、未经过 EQ、未乘软件增益**的原始 PCM 字节流即可：
```kotlin
class FfmpegPcmSource(
    private val decoder: MyFfmpegDecoder,
    override val displayTitle: String
) : AudioSampleSource {
    override val spec = AudioSpec(
        sampleRate = decoder.nativeSampleRate, // 例如 44100 / 96000 / 192000 / 384000 / 768000
        bitDepth = decoder.nativeBitDepth,     // 16 / 24 / 32（切勿降采样为 16bit！）
        channelCount = decoder.channels,
        sampleType = SampleType.PCM_INT
    )
    override val durationMs: Long get() = decoder.durationMs

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        return decoder.readRawPcmLittleEndian(buffer, offset, length)
    }

    override fun seekToMs(positionMs: Long): Boolean = decoder.seekTo(positionMs)
    override fun close() = decoder.release()
}
```

### 3.5 挂载设置页 UI
- **View / XML 项目**：直接嵌入 `UsbExclusiveSettingsFragment` 并调用 `fragment.attachEngine(engine)`。
- **Jetpack Compose 项目**：在你的设置页直接 `collectAsState()` 订阅 `engine.uiState`，绑定：
  - `Switch(checked = state.enabled, onCheckedChange = engine::setExclusiveEnabled)`
  - `Button(onClick = engine::requestUsbPermission)`（当 `state.needsUsbPermission` 为 true 时显示）
  - 状态文字：`state.activeReport?.routeTier?.displayName`、`formattedRate()`、`isStrictlyBitPerfect`、`bypassedMixer`、`warnings`

---

## 4. 重要设计说明与限制（诚实告知）

1. **三层路线互不混淆**：
   - **USB Direct（Tier 1）**：通过 Linux `usbdevfs` 分离内核 `snd-usb-audio` 驱动，完全绕过 `AudioFlinger`。支持真正全局独占、DAC 屏显码率精确跟随、Native DSD / DoP、DAC 硬件音量。
   - **Android 14+ 官方 BIT_PERFECT（Tier 2）**：调用 `getSupportedMixerAttributes()` 探测。**实话实说**：目前绝大多数手机 ROM/HAL 尚未向第三方 App 开放 `MIXER_BEHAVIOR_BIT_PERFECT`；本模块会如实检测、提示并降级，绝不假装成功。
   - **AAudio EXCLUSIVE / AudioTrack 24/32-bit（Tier 3）**：`AudioFlinger` 仍在链路中，属**应用内近似位完美、非全局硬件独占**。三星等部分机型 HAL 可能强制锁定 48kHz；此时日志与 UI 会明确警示采样率不匹配。
2. **仅音频模式兼容**：`AudioModeAndFocusGuard` 会严格检测 `AudioManager.mode == MODE_NORMAL`。一旦来电/通话/VoIP，会自动释放 USB 独占确保通话正常。
3. **DoP 安全防爆噪**：在非 `USB Direct` 且非 `API 34+ BIT_PERFECT` 通道下，本模块**禁止盲发 DoP 标记帧**，防止系统混音或软件音量破坏 `0x05`/`0xFA` 造成满幅白噪声损伤耳机/听力。
4. **若你更想使用 `libusb-1.0`**：`UsbDirectEngine` 已将 `controlTransfer` / `claimInterfaceDetach` / `releaseInterfaceReattach` / `ioThreadLoop` 解耦在类内部，无需改动 Kotlin 层即可无缝替换为 libusb 调用。
