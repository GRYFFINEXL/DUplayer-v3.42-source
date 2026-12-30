package com.musicplayer.usbexclusive.backend

import android.media.AudioDeviceInfo
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.DsdMode
import com.musicplayer.usbexclusive.model.ExclusiveAudioException
import com.musicplayer.usbexclusive.model.ExclusiveErrorCode
import com.musicplayer.usbexclusive.model.OutputSessionReport
import com.musicplayer.usbexclusive.model.RouteTier
import com.musicplayer.usbexclusive.model.SampleType
import com.musicplayer.usbexclusive.model.VolumeMode

/**
 * Tier 3a：Android 12/13 及 Android 14 未开放官方 BIT_PERFECT 时的高保真回退路线。
 *
 * 使用 C++ NDK AAudio：
 * - 以文件原生采样率 + 位深打开流
 * - 优先 AAUDIO_SHARING_MODE_EXCLUSIVE + AAUDIO_PERFORMANCE_MODE_LOW_LATENCY
 * - AudioAttributes 使用 USAGE_MEDIA / CONTENT_TYPE_MUSIC
 * - probe-request-verify 回读实际采样率/格式/共享模式/设备 ID，如实告知是否被 HAL 锁 48kHz
 *
 * 诚实声明：AudioFlinger 仍在链路中，属应用内近似位完美、非全局硬件独占。
 */
class AAudioExclusiveBackend(
    private val usbDeviceInfo: AudioDeviceInfo?,
    private val downgradeReason: String? = null
) : ExclusiveAudioBackend {

    override val tier: RouteTier = RouteTier.AAUDIO_EXCLUSIVE

    override var currentReport: OutputSessionReport? = null
        private set

    override var onDisconnected: ((reason: String) -> Unit)? = null

    private var nativeHandle: Long = 0L

    override fun open(spec: AudioSpec): OutputSessionReport {
        close()

        // 安全红线：AAudio 仍在 AudioFlinger 链路中，不能安全承载 DoP（混音会破坏 0x05/0xFA 标记），
        // 也绝不能把 1-bit DSD 原始字节当 PCM 发给 DAC（会产生满幅爆噪）。直接明确失败并降级。
        if (spec.isDsd) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.UNSUPPORTED_DSD_MODE,
                "AAudio 路线不支持 DSD 位完美直通（防止标记被混音破坏产生爆噪），请授权 USB Direct 或使用 Android 14+ BIT_PERFECT"
            )
        }

        if (!NativeBridges.isAvailable()) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.NATIVE_LIB_UNAVAILABLE,
                "native 库不可用，无法打开 AAudio：${NativeBridges.getLoadError()}"
            )
        }

        val handle = NativeBridges.nativeAAudioCreate()
        if (handle == 0L) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "nativeAAudioCreate 失败"
            )
        }

        NativeBridges.nativeAAudioSetCallback(handle, object : AAudioNativeCallback {
            override fun onDisconnected(errorCode: Int) {
                BitPerfectLogger.w("AAudio 断开回调: errorCode=$errorCode")
                onDisconnected?.invoke("AAudio 流断开或被抢占 (error=$errorCode)")
            }
        })

        val targetRate = if (spec.isDsd) spec.dopCarrierSampleRate() else spec.sampleRate
        val formatCode = when {
            spec.isDsd -> FORMAT_PCM_I24_PACKED
            spec.sampleType == SampleType.PCM_FLOAT -> FORMAT_PCM_FLOAT
            spec.bitDepth == 16 -> FORMAT_PCM_I16
            spec.bitDepth == 24 -> FORMAT_PCM_I24_PACKED
            else -> FORMAT_PCM_I32
        }

        val res = NativeBridges.nativeAAudioOpen(
            handle = handle,
            deviceId = usbDeviceInfo?.id ?: 0,
            sampleRate = targetRate,
            channelCount = spec.channelCount,
            formatCode = formatCode,
            requireExclusive = true
        )

        // [status, actualRate, actualCh, actualFmt, actualSharingMode, actualPerfMode, actualDeviceId, burstFrames, bufferCap]
        val status = res.getOrElse(0) { -1 }
        if (status != 0) {
            NativeBridges.nativeAAudioSetCallback(handle, null)
            NativeBridges.nativeAAudioClose(handle)
            NativeBridges.nativeAAudioDestroy(handle)
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "AAudio 打开流失败 (status=$status, reqRate=$targetRate, fmt=$formatCode)"
            )
        }

        val actualRate = res[1]
        val actualFmtCode = res[3]
        val actualSharing = res[4] // 0 = EXCLUSIVE, 1 = SHARED
        val actualPerf = res[5]    // 10 = NONE, 11 = POWER_SAVING, 12 = LOW_LATENCY
        val actualDeviceId = res[6]
        val burstFrames = res[7]
        val bufferCap = res[8]

        val isExclusiveGranted = (actualSharing == AAUDIO_SHARING_MODE_EXCLUSIVE)
        val actualBitDepth = when (actualFmtCode) {
            FORMAT_PCM_I16 -> 16
            FORMAT_PCM_I24_PACKED -> 24
            FORMAT_PCM_I32, FORMAT_PCM_FLOAT -> 32
            else -> 16
        }
        val actualFmtName = when (actualFmtCode) {
            FORMAT_PCM_I16 -> "AAUDIO_FORMAT_PCM_I16"
            FORMAT_PCM_I24_PACKED -> "AAUDIO_FORMAT_PCM_I24_PACKED"
            FORMAT_PCM_I32 -> "AAUDIO_FORMAT_PCM_I32"
            FORMAT_PCM_FLOAT -> "AAUDIO_FORMAT_PCM_FLOAT"
            else -> "AAUDIO_FMT_$actualFmtCode"
        }

        val rateMatched = (actualRate == targetRate)
        // 容器位深更宽（如 24-bit 放入 32-bit）时由 native 做低位补零，不截断即视为位深无损
        val depthMatched = spec.isDsd || (actualBitDepth >= spec.bitDepth)
        val warnings = mutableListOf<String>()
        warnings += "AAudio 路线中 AudioFlinger 仍在链路内，属“应用内近似位完美、非全局硬件独占”"

        if (!isExclusiveGranted) {
            warnings += "系统仅授予 SHARED 共享模式（未获得 EXCLUSIVE 独占，可能与其他音频混音）"
        }
        if (!rateMatched) {
            warnings += "请求采样率 ${targetRate}Hz，但 HAL 实际返回 ${actualRate}Hz（部分机型如三星会锁 48kHz；如需真跟随请启用 USB Direct 路线）"
        }
        if (actualPerf != AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) {
            warnings += "性能模式回退为 $actualPerf（非 LOW_LATENCY）"
        }
        if (spec.isDsd) {
            warnings += "AAudio 未绕过 AudioFlinger，禁止盲发 DoP 标记以免产生爆噪，建议使用 USB Direct 或 API 34+ BIT_PERFECT"
        }

        val deviceName = "${usbDeviceInfo?.productName ?: "Default Output"} (devId=$actualDeviceId, burst=$burstFrames/$bufferCap)"

        val report = OutputSessionReport(
            routeTier = RouteTier.AAUDIO_EXCLUSIVE,
            requestedSpec = spec,
            actualSampleRate = actualRate,
            actualBitDepth = actualBitDepth,
            actualEncodingName = "$actualFmtName / ${if (isExclusiveGranted) "EXCLUSIVE" else "SHARED"}",
            dsdMode = DsdMode.NONE,
            isSampleRateMatched = rateMatched,
            isBitDepthMatched = depthMatched,
            // 如实标注：AAudio 仍在 AudioFlinger 体系内，不算真·绕过混音器的位完美
            isBitPerfect = false,
            bypassedMixer = false,
            isExclusiveHardwareClaim = false,
            volumeMode = VolumeMode.SYSTEM_DEVICE_VOLUME,
            deviceName = deviceName,
            downgradeReason = downgradeReason,
            warnings = warnings
        )

        nativeHandle = handle
        currentReport = report
        BitPerfectLogger.logSessionReport(report, "AAUDIO_OPEN")
        return report
    }

    override fun start() {
        val h = nativeHandle
        if (h != 0L) {
            val rc = NativeBridges.nativeAAudioStart(h)
            if (rc != 0) {
                throw ExclusiveAudioException(
                    ExclusiveErrorCode.STREAM_OPEN_FAILED,
                    "AAudioStream_requestStart 失败 (rc=$rc)"
                )
            }
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        val h = nativeHandle
        if (h == 0L) return -1
        val n = NativeBridges.nativeAAudioWrite(h, data, offset, length)
        if (n == ERROR_DISCONNECTED || NativeBridges.nativeAAudioIsDisconnected(h)) {
            onDisconnected?.invoke("AAudio 写入返回断开状态")
            return -1
        }
        return n
    }

    override fun pause() {
        val h = nativeHandle
        if (h != 0L) NativeBridges.nativeAAudioPause(h)
    }

    override fun flush() {
        val h = nativeHandle
        if (h != 0L) NativeBridges.nativeAAudioFlush(h)
    }

    override fun close() {
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            runCatching {
                NativeBridges.nativeAAudioSetCallback(h, null)
                NativeBridges.nativeAAudioClose(h)
                NativeBridges.nativeAAudioDestroy(h)
            }
        }
        currentReport = null
        BitPerfectLogger.i("AAudio 后端已释放")
    }

    companion object {
        private const val FORMAT_PCM_I16 = 1
        private const val FORMAT_PCM_I24_PACKED = 2
        private const val FORMAT_PCM_I32 = 3
        private const val FORMAT_PCM_FLOAT = 4

        private const val AAUDIO_SHARING_MODE_EXCLUSIVE = 0
        private const val AAUDIO_PERFORMANCE_MODE_LOW_LATENCY = 12
        private const val ERROR_DISCONNECTED = -899
    }
}
