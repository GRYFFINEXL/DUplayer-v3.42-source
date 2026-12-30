package com.musicplayer.usbexclusive.model

import com.musicplayer.usbexclusive.config.DsdModePreference
import com.musicplayer.usbexclusive.config.SafeVolumePolicy

/**
 * 音频样本类型：区分原生 PCM 与 DSD（用于决定 Native DSD / DoP / PCM 路径）。
 */
enum class SampleType {
    PCM_INT,
    PCM_FLOAT,
    DSD
}

/**
 * DSD 传输模式。
 */
enum class DsdMode {
    NONE,
    /** 原生 DSD（UAC2 Raw/DSD altsetting，如 XMOS/Amanero/Savitech） */
    NATIVE_DSD,
    /** DSD over PCM v1.1（0x05/0xFA 标记头，24/32bit PCM 容器） */
    DOP
}

/**
 * 播放路线偏好（用户可在设置页选择）。
 */
enum class RoutePreference(val displayName: String) {
    /** 按 USBDAC OutputSelector 顺序：DIRECT_USB（已授权）→ 官方 BIT_PERFECT → AAudio Exclusive → AudioTrack */
    AUTO("自动（优先真·全局独占）"),
    /** 不夺取 USB 接口的系统路线：官方 BIT_PERFECT → AAudio Exclusive → AudioTrack，兼容性最好、耳机必出声 */
    AUTO_STABLE("自动稳定优先（不夺取接口，推荐耳机）"),
    /** 优先使用 Linux usbdevfs 直通 USB DAC，完全绕过 AudioFlinger（需 USB 权限弹窗） */
    USB_DIRECT("真·全局硬件独占（USB Direct）"),
    /** 仅优先尝试 Android 14+ 官方 AudioMixerAttributes BIT_PERFECT，未开放时自动降级 */
    OFFICIAL_BIT_PERFECT("官方位完美（Android 14+）"),
    /** 使用 AAudio EXCLUSIVE + LOW_LATENCY（应用内近似位完美） */
    AAUDIO_EXCLUSIVE("高保真独占（AAudio NDK）")
}

/**
 * 实际生效的输出路线层级（UI 与日志必须如实标注，不得伪装）。
 */
enum class RouteTier(
    val displayName: String,
    val capabilitySummary: String,
    val bypassesAudioFlinger: Boolean
) {
    SYSTEM_DEFAULT(
        displayName = "系统默认输出",
        capabilitySummary = "允许与其他 App 混音，可能经过系统 SRC 重采样",
        bypassesAudioFlinger = false
    ),
    USB_DIRECT(
        displayName = "真·全局硬件独占（USB Direct）",
        capabilitySummary = "已绕过 AudioFlinger 与系统混音器，直控 DAC 时钟与等时传输，支持原生采样率/Native DSD/DoP/硬件音量",
        bypassesAudioFlinger = true
    ),
    API34_BIT_PERFECT(
        displayName = "Android 14+ 官方 BIT_PERFECT",
        capabilitySummary = "已通过 AudioMixerAttributes 请求官方位完美通道，绕过混音器与 SRC（以系统实际回调为准）",
        bypassesAudioFlinger = true
    ),
    AAUDIO_EXCLUSIVE(
        displayName = "AAudio EXCLUSIVE（应用内近似位完美）",
        capabilitySummary = "AudioFlinger 仍在链路中，非全局硬件独占；采样率能否随歌切换取决于机型 HAL（部分机型会锁 48kHz）",
        bypassesAudioFlinger = false
    ),
    AUDIOTRACK_HIRES(
        displayName = "AudioTrack 原生位深回退（24/32-bit）",
        capabilitySummary = "AAudio 不可用时的保底高保真输出；AudioFlinger 仍在链路中，非全局硬件独占",
        bypassesAudioFlinger = false
    )
}

/**
 * 音量控制策略。
 */
enum class VolumeMode(val displayName: String, val isBitPerfectPreserved: Boolean) {
    /** 通过 UAC Feature Unit 直接调整 DAC 硬件模拟/数字衰减（保持数字通路位完美） */
    DAC_HARDWARE("DAC 硬件音量（位完美）", true),
    /** API 34/AAudio/AudioTrack 路径下交由系统音频设备音量控制，不在 PCM 流内乘软件增益 */
    SYSTEM_DEVICE_VOLUME("设备音量（流内无软件增益）", true),
    /** DAC 不支持硬件音量时回退软件音量（必须明确提示非完全位完美） */
    SOFTWARE_FALLBACK("软件音量回退（非完全位完美）", false)
}

/**
 * 音频格式描述（严格以文件原生规格传递给输出层，禁止提前固定为 48kHz）。
 */
data class AudioSpec(
    val sampleRate: Int,
    val bitDepth: Int,
    val channelCount: Int,
    val sampleType: SampleType = SampleType.PCM_INT,
    /** 仅 DSD 有意义：例如 DSD64=2_822_400, DSD128=5_644_800, DSD256=11_289_600, DSD512=22_579_200 */
    val dsdBitRate: Int = 0,
    /** 期望的 DSD 传输模式（AUTO 时按 NATIVE_DSD → DOP 探测） */
    val preferredDsdMode: DsdMode = DsdMode.NATIVE_DSD,
    /** DSF 原始块内通常为 LSB-first，DFF 为 MSB-first */
    val dsdLsbFirst: Boolean = false
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive, got $sampleRate" }
        require(channelCount in 1..8) { "channelCount must be in 1..8, got $channelCount" }
        require(bitDepth in listOf(1, 16, 24, 32)) { "Unsupported bitDepth: $bitDepth" }
    }

    val isDsd: Boolean get() = sampleType == SampleType.DSD

    /** DoP v1.1 所需的 PCM 载体采样率（每帧每声道承载 16 bit DSD 数据） */
    fun dopCarrierSampleRate(): Int {
        val base = if (dsdBitRate > 0) dsdBitRate else sampleRate
        return base / 16
    }

    /** Native DSD 32-bit 封装帧率（每帧每声道承载 32 bit DSD 数据） */
    fun nativeDsdFrameRate(): Int {
        val base = if (dsdBitRate > 0) dsdBitRate else sampleRate
        return base / 32
    }

    /** 用于 UI/日志的人类可读格式标签 */
    fun label(): String {
        return if (isDsd) {
            val mult = when (val rate = if (dsdBitRate > 0) dsdBitRate else sampleRate) {
                2_822_400 -> "DSD64"
                5_644_800 -> "DSD128"
                11_289_600 -> "DSD256"
                22_579_200 -> "DSD512"
                else -> "DSD(${rate / 1000}kHz)"
            }
            "$mult / ${channelCount}ch"
        } else {
            val rateKhz = if (sampleRate % 1000 == 0) "${sampleRate / 1000}kHz"
            else String.format("%.1fkHz", sampleRate / 1000.0)
            "$rateKhz / ${bitDepth}bit / ${channelCount}ch"
        }
    }

    companion object {
        const val MAX_PCM_SAMPLE_RATE = 768_000
    }
}

/**
 * DAC 硬件音量范围（单位：dB，使用 UAC 标准 1/256 dB 定点换算）。
 */
data class HardwareVolumeInfo(
    val supported: Boolean,
    val muteSupported: Boolean = false,
    val minDb: Float = 0f,
    val maxDb: Float = 0f,
    val stepDb: Float = 0.5f,
    val currentDb: Float = 0f,
    val muted: Boolean = false
)

/**
 * USB DAC 设备信息（统一汇总 UsbManager 与 AudioDeviceInfo 视角）。
 */
data class UsbDacInfo(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val manufacturerName: String?,
    val hasUsbPermission: Boolean,
    val audioDeviceId: Int? = null,
    val audioDeviceAddress: String? = null,
    val supportedSampleRates: List<Int> = emptyList(),
    val supportedEncodings: List<Int> = emptyList()
) {
    val vidPidHex: String
        get() = String.format("%04X:%04X", vendorId, productId)
}

/**
 * 每次开流/切歌/降级后由 probe-request-verify 产出的真实能力报告。
 */
data class OutputSessionReport(
    val routeTier: RouteTier,
    val requestedSpec: AudioSpec,
    val actualSampleRate: Int,
    val actualBitDepth: Int,
    val actualEncodingName: String,
    val dsdMode: DsdMode = DsdMode.NONE,
    val isSampleRateMatched: Boolean,
    val isBitDepthMatched: Boolean,
    val isBitPerfect: Boolean,
    val bypassedMixer: Boolean,
    val isExclusiveHardwareClaim: Boolean,
    val volumeMode: VolumeMode,
    val hardwareVolumeInfo: HardwareVolumeInfo = HardwareVolumeInfo(supported = false),
    val deviceName: String,
    val downgradeReason: String? = null,
    val warnings: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
    /** USBDAC 风格实时判决：位完美被什么挡住（null 且 isBitPerfect=true 表示 Verified）。 */
    val bitPerfectBlocker: String? = null,
    val bitPerfectDetail: String? = null,
    val verdictCounters: String? = null
) {
    /** 如实返回“是否真正零损 bit-perfect”——软件音量、采样率不匹配、经过混音器时一律为 false */
    val isStrictlyBitPerfect: Boolean
        get() = isBitPerfect && bypassedMixer && isSampleRateMatched && volumeMode.isBitPerfectPreserved

    fun formattedRate(): String {
        return if (dsdMode != DsdMode.NONE && requestedSpec.isDsd) {
            "${requestedSpec.label()} (${dsdMode.name} @ ${actualSampleRate / 1000.0}kHz carrier)"
        } else if (actualSampleRate % 1000 == 0) {
            "${actualSampleRate / 1000}kHz / ${actualBitDepth}bit"
        } else {
            String.format("%.1fkHz / %dbit", actualSampleRate / 1000.0, actualBitDepth)
        }
    }
}

/**
 * 提供给 UI 观察的统一状态快照。
 */
data class UsbExclusiveUiState(
    val enabled: Boolean = false,
    val routePreference: RoutePreference = RoutePreference.AUTO_STABLE,
    /** DSD 传输模式：由状态流驱动，设置页点击后立即重绘并真正生效。 */
    val dsdModePreference: DsdModePreference = DsdModePreference.AUTO,
    /** 输出采样率覆盖（0 = 跟随文件）；由状态流驱动，避免「点了没反应」。 */
    val sampleRateOverride: Int = 0,
    val connectedDac: UsbDacInfo? = null,
    val isAudioModeCompatible: Boolean = true,
    val audioModeNote: String? = null,
    val isPlaying: Boolean = false,
    val activeReport: OutputSessionReport? = null,
    val volumeDb: Float = 0f,
    val softwareVolumeGain: Float = SafeVolumePolicy.DEFAULT_FRACTION,
    /** 正在从安全阈值缓慢渐入到目标音量（避免开独占瞬间爆音）。 */
    val volumeRamping: Boolean = false,
    /** 安全音量 / 自动降级的可读说明，供设置面板如实展示。 */
    val safeVolumeNote: String? = null,
    val needsUsbPermission: Boolean = false,
    /** USBDAC 风格路线决策说明：说明当前首选路线、保证级别与被跳过路线的原因。 */
    val routeDecisionNote: String? = null,
    val lastError: String? = null
)

/**
 * 解码/打开失败时的结构化错误码。
 */
enum class ExclusiveErrorCode {
    DISABLED,
    AUDIO_MODE_INCOMPATIBLE,
    NO_USB_DAC_CONNECTED,
    USB_PERMISSION_DENIED,
    USB_CLAIM_FAILED,
    BIT_PERFECT_UNSUPPORTED_BY_HAL,
    UNSUPPORTED_SAMPLE_RATE,
    UNSUPPORTED_DSD_MODE,
    STREAM_OPEN_FAILED,
    PREEMPTED_OR_DISCONNECTED,
    NATIVE_LIB_UNAVAILABLE
}

class ExclusiveAudioException(
    val code: ExclusiveErrorCode,
    override val message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)
