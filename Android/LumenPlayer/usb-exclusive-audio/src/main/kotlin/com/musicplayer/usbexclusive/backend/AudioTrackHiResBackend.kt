package com.musicplayer.usbexclusive.backend

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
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
 * Tier 3b：AudioTrack 原生位深回退后端（API 31+ 支持 ENCODING_PCM_24BIT_PACKED 与 ENCODING_PCM_32BIT）。
 *
 * 诚实声明：AudioFlinger 仍在链路中，属应用内高保真/近似位完美回退方案，非全局硬件独占。
 * 同样可用于配合 Android 14+ 官方 AudioMixerAttributes(MIXER_BEHAVIOR_BIT_PERFECT) 路线！
 */
class AudioTrackHiResBackend(
    private val targetDevice: AudioDeviceInfo?,
    private val overrideTier: RouteTier = RouteTier.AUDIOTRACK_HIRES,
    private val bitPerfectConfirmed: Boolean = false,
    private val downgradeReason: String? = null,
    private val forcedEncoding: Int? = null
) : ExclusiveAudioBackend {

    override val tier: RouteTier get() = overrideTier

    override var currentReport: OutputSessionReport? = null
        private set

    override var onDisconnected: ((reason: String) -> Unit)? = null

    private var track: AudioTrack? = null
    private var activeSpec: AudioSpec? = null

    override fun open(spec: AudioSpec): OutputSessionReport {
        close()

        // 安全红线：只有 Android 14+ 官方 BIT_PERFECT 确认通道才能安全发 DoP；
        // 其余 AudioTrack 路线会经过系统混音/音量，绝不能把 DSD 原始字节或 DoP 标记送进去（会爆噪）。
        if (spec.isDsd && !bitPerfectConfirmed) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.UNSUPPORTED_DSD_MODE,
                "AudioTrack 回退路线不是位完美通道，禁止播放 DSD（防爆噪）；请使用 USB Direct 或 Android 14+ BIT_PERFECT"
            )
        }

        val channelMask = toChannelOutMask(spec.channelCount)
        val targetRate = if (spec.isDsd) spec.dopCarrierSampleRate() else spec.sampleRate
        val encoding = forcedEncoding ?: chooseBestEncoding(spec)

        // 先校验最小缓冲区大小
        val minBuf = AudioTrack.getMinBufferSize(targetRate, channelMask, encoding)
        if (minBuf <= 0) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.UNSUPPORTED_SAMPLE_RATE,
                "AudioTrack 不支持该原生格式：rate=$targetRate, ch=${spec.channelCount}, enc=${encodingName(encoding)} (minBuf=$minBuf)"
            )
        }

        // 高码率（>=192kHz）加大缓冲避免断播爆音
        val multiplier = when {
            targetRate >= 352_800 -> 6
            targetRate >= 176_400 -> 4
            else -> 3
        }
        val bufferSize = minBuf * multiplier

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(targetRate)
            .setChannelMask(channelMask)
            .setEncoding(encoding)
            .build()

        val builtTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(bufferSize)
                .setPerformanceMode(
                    if (bitPerfectConfirmed) AudioTrack.PERFORMANCE_MODE_NONE
                    else AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                )
                .build()
        } catch (t: Throwable) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "AudioTrack 构建失败：${t.message}",
                t
            )
        }

        if (builtTrack.state != AudioTrack.STATE_INITIALIZED) {
            builtTrack.release()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.STREAM_OPEN_FAILED,
                "AudioTrack 初始化失败 (state=${builtTrack.state})"
            )
        }

        // 路由绑定到目标 USB DAC
        if (targetDevice != null) {
            val routedOk = builtTrack.setPreferredDevice(targetDevice)
            if (!routedOk) {
                BitPerfectLogger.w("AudioTrack.setPreferredDevice 返回 false，设备=${targetDevice.productName}")
            }
        }

        // 注意：bit-perfect 路径严禁调用 builtTrack.setVolume(<1.0) —— 默认即为 1.0f (0dB) 单位增益！
        val actualRate = builtTrack.sampleRate
        val actualEnc = builtTrack.audioFormat
        val actualBitDepth = encodingBitDepth(actualEnc)
        val routedDevice = builtTrack.routedDevice
        val deviceMatched = (routedDevice == null || targetDevice == null || routedDevice.id == targetDevice.id)
        if (spec.isDsd && (!deviceMatched || actualEnc != encoding)) {
            builtTrack.release()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.UNSUPPORTED_DSD_MODE,
                "AudioTrack 实际路由或编码与官方 BIT_PERFECT 不一致（routed=${routedDevice?.productName}, enc=${encodingName(actualEnc)}），拒绝发送 DoP 以防爆噪"
            )
        }
        val deviceName = routedDevice?.productName?.toString()
            ?: targetDevice?.productName?.toString()
            ?: "Unknown Audio Output"

        val warnings = mutableListOf<String>()
        val rateMatched = (actualRate == targetRate)
        if (!rateMatched) {
            warnings += "请求采样率 ${targetRate}Hz，实际返回 ${actualRate}Hz（机型 HAL 可能锁频重采样）"
        }
        val depthMatched = (spec.isDsd && actualBitDepth >= 24) || (actualBitDepth >= spec.bitDepth)
        if (!depthMatched) {
            warnings += "请求位深 ${spec.bitDepth}bit，实际返回 ${actualBitDepth}bit"
        }
        if (!deviceMatched) {
            warnings += "当前路由设备(${routedDevice?.productName})与目标 USB DAC(${targetDevice?.productName})不一致"
        }
        if (!bitPerfectConfirmed) {
            warnings += "AudioFlinger 仍在链路中，属应用内近似位完美、非全局硬件独占"
        }
        if (spec.isDsd && !bitPerfectConfirmed) {
            warnings += "非官方 BIT_PERFECT 通道下严禁盲发 DoP（避免混音破坏 0x05/0xFA 标记导致爆噪）"
        }

        val effectiveBitPerfect = bitPerfectConfirmed && rateMatched && depthMatched && deviceMatched && actualEnc == encoding
        val report = OutputSessionReport(
            routeTier = overrideTier,
            requestedSpec = spec,
            actualSampleRate = actualRate,
            actualBitDepth = actualBitDepth,
            actualEncodingName = encodingName(actualEnc),
            dsdMode = if (spec.isDsd && effectiveBitPerfect) DsdMode.DOP else DsdMode.NONE,
            isSampleRateMatched = rateMatched,
            isBitDepthMatched = depthMatched,
            isBitPerfect = effectiveBitPerfect,
            bypassedMixer = bitPerfectConfirmed && deviceMatched,
            isExclusiveHardwareClaim = false,
            volumeMode = VolumeMode.SYSTEM_DEVICE_VOLUME,
            deviceName = deviceName,
            downgradeReason = downgradeReason,
            warnings = warnings
        )

        track = builtTrack
        activeSpec = spec
        currentReport = report
        BitPerfectLogger.logSessionReport(report, "AUDIOTRACK_OPEN")
        return report
    }

    override fun start() {
        val t = track ?: return
        runCatching {
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        }.onFailure {
            BitPerfectLogger.w("AudioTrack.play() 异常：${it.message}")
        }
    }

    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        val t = track ?: return -1
        // 非阻塞写：暂停/切歌时不会被卡死在 JNI 调用里，也便于协程及时取消
        val n = t.write(data, offset, length, AudioTrack.WRITE_NON_BLOCKING)
        if (n == AudioTrack.ERROR_DEAD_OBJECT || n == AudioTrack.ERROR_BAD_VALUE) {
            onDisconnected?.invoke("AudioTrack 写入错误 ($n)：设备已拔出或被抢占")
            return -1
        }
        return n
    }

    override fun pause() {
        runCatching { track?.pause() }
    }

    override fun flush() {
        runCatching {
            track?.pause()
            track?.flush()
        }
    }

    override fun close() {
        val t = track ?: return
        track = null
        activeSpec = null
        currentReport = null
        runCatching {
            t.pause()
            t.flush()
            t.stop()
            t.release()
        }
        BitPerfectLogger.i("AudioTrack 后端已释放")
    }

    private fun chooseBestEncoding(spec: AudioSpec): Int {
        if (spec.isDsd) {
            // DoP 至少需要 24-bit 无损容器
            return if (isDeviceEncodingSupported(AudioFormat.ENCODING_PCM_24BIT_PACKED)) {
                AudioFormat.ENCODING_PCM_24BIT_PACKED
            } else {
                AudioFormat.ENCODING_PCM_32BIT
            }
        }
        return when (spec.sampleType) {
            SampleType.PCM_FLOAT -> AudioFormat.ENCODING_PCM_FLOAT
            SampleType.PCM_INT -> when (spec.bitDepth) {
                16 -> AudioFormat.ENCODING_PCM_16BIT
                24 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AudioFormat.ENCODING_PCM_24BIT_PACKED
                } else {
                    AudioFormat.ENCODING_PCM_32BIT
                }
                32 -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    AudioFormat.ENCODING_PCM_32BIT
                } else {
                    AudioFormat.ENCODING_PCM_FLOAT
                }
                else -> AudioFormat.ENCODING_PCM_16BIT
            }
            SampleType.DSD -> AudioFormat.ENCODING_PCM_24BIT_PACKED
        }
    }

    private fun isDeviceEncodingSupported(encoding: Int): Boolean {
        val dev = targetDevice ?: return true
        val list = dev.encodings
        return list.isEmpty() || list.contains(encoding)
    }

    companion object {
        fun toChannelOutMask(channels: Int): Int = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            4 -> AudioFormat.CHANNEL_OUT_QUAD
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }

        fun encodingName(encoding: Int): String = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "PCM_16BIT"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM_24BIT_PACKED"
            AudioFormat.ENCODING_PCM_32BIT -> "PCM_32BIT"
            AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
            else -> "ENC_$encoding"
        }

        fun encodingBitDepth(encoding: Int): Int = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_32BIT -> 32
            AudioFormat.ENCODING_PCM_FLOAT -> 32
            else -> 16
        }
    }
}
