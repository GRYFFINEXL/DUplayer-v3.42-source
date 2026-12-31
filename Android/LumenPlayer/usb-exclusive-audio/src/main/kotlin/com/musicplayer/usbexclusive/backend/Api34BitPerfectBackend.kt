package com.musicplayer.usbexclusive.backend

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import androidx.annotation.RequiresApi
import com.musicplayer.usbexclusive.logging.BitPerfectLogger
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.ExclusiveAudioException
import com.musicplayer.usbexclusive.model.ExclusiveErrorCode
import com.musicplayer.usbexclusive.model.OutputSessionReport
import com.musicplayer.usbexclusive.model.RouteTier
import java.util.concurrent.Executors

/**
 * Tier 2：Android 14 (API 34+) 官方位完美路线。
 *
 * 严格遵循 probe-request-verify：
 * 1. 先调用 [AudioManager.getSupportedMixerAttributes] 探测当前机型 + 当前 USB DAC
 *    是否真的开放了 [AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT]；
 * 2. 若未开放（目前多数手机未开放），如实抛出 [ExclusiveErrorCode.BIT_PERFECT_UNSUPPORTED_BY_HAL]
 *    以便上层明确降级并告知用户，绝不假装成功；
 * 3. 若开放，则匹配目标采样率与位深调用 [AudioManager.setPreferredMixerAttributes] 并回读验证；
 * 4. 注册 [AudioManager.OnPreferredMixerAttributesChangedListener] 监听被系统/其他 App 抢占；
 * 5. 关闭/退出时务必调用 [AudioManager.clearPreferredMixerAttributes] 归还系统混音器。
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class Api34BitPerfectBackend(
    context: Context,
    private val usbDeviceInfo: AudioDeviceInfo
) : ExclusiveAudioBackend {

    override val tier: RouteTier = RouteTier.API34_BIT_PERFECT

    override var currentReport: OutputSessionReport? = null
        private set

    override var onDisconnected: ((reason: String) -> Unit)? = null

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val listenerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "api34-mixer-listener").apply { isDaemon = true }
    }
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private var appliedMixerAttrs: AudioMixerAttributes? = null
    private var delegateTrack: AudioTrackHiResBackend? = null
    private var listenerRegistered = false

    private val mixerChangedListener = AudioManager.OnPreferredMixerAttributesChangedListener { attrs, device, preferred ->
        if (attrs.usage != AudioAttributes.USAGE_MEDIA) return@OnPreferredMixerAttributesChangedListener
        if (device.id != usbDeviceInfo.id) return@OnPreferredMixerAttributesChangedListener

        if (preferred == null || preferred.mixerBehavior != AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) {
            BitPerfectLogger.w("Android 14 BIT_PERFECT 属性已被系统变更或清除：preferred=$preferred")
            if (appliedMixerAttrs != null) {
                appliedMixerAttrs = null
                onDisconnected?.invoke("官方 BIT_PERFECT 通道被系统或其他 App 抢占/撤销")
            }
        } else {
            BitPerfectLogger.i(
                "Android 14 BIT_PERFECT 通道生效确认: rate=${preferred.format.sampleRate}Hz, enc=${preferred.format.encoding}"
            )
        }
    }

    override fun open(spec: AudioSpec): OutputSessionReport {
        close()

        // Step 1: PROBE — 探测该机型 + 该 DAC 是否开放 BIT_PERFECT
        val supportedList = try {
            audioManager.getSupportedMixerAttributes(usbDeviceInfo)
        } catch (t: Throwable) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.BIT_PERFECT_UNSUPPORTED_BY_HAL,
                "getSupportedMixerAttributes() 调用异常：${t.message}",
                t
            )
        }

        val bitPerfectOptions = supportedList.filter {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        }

        BitPerfectLogger.i(
            "API 34 getSupportedMixerAttributes(${usbDeviceInfo.productName}): " +
                "总数=${supportedList.size}, BIT_PERFECT 候选=${bitPerfectOptions.size} " +
                bitPerfectOptions.joinToString(prefix = "[", postfix = "]") {
                    "${it.format.sampleRate}Hz/enc=${AudioTrackHiResBackend.encodingName(it.format.encoding)}"
                }
        )

        if (bitPerfectOptions.isEmpty()) {
            throw ExclusiveAudioException(
                ExclusiveErrorCode.BIT_PERFECT_UNSUPPORTED_BY_HAL,
                "当前机型/HAL 未向 ${usbDeviceInfo.productName} 开放 MIXER_BEHAVIOR_BIT_PERFECT 通道（将自动降级）"
            )
        }

        // Step 2: 选择与歌曲原生采样率/位深/声道严格匹配的 BIT_PERFECT 配置（绝不接受更窄位深或声道不匹配）
        val targetRate = if (spec.isDsd) spec.dopCarrierSampleRate() else spec.sampleRate
        val targetMask = AudioTrackHiResBackend.toChannelOutMask(spec.channelCount)
        val acceptableEncodings = when {
            spec.isDsd -> listOf(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_32BIT)
            spec.bitDepth == 16 -> listOf(
                AudioFormat.ENCODING_PCM_16BIT,
                AudioFormat.ENCODING_PCM_24BIT_PACKED,
                AudioFormat.ENCODING_PCM_32BIT
            )
            spec.bitDepth == 24 -> listOf(
                AudioFormat.ENCODING_PCM_24BIT_PACKED,
                AudioFormat.ENCODING_PCM_32BIT
            )
            else -> listOf(AudioFormat.ENCODING_PCM_32BIT)
        }

        val rateAndMaskOptions = bitPerfectOptions.filter {
            it.format.sampleRate == targetRate && it.format.channelMask == targetMask
        }
        val matched = acceptableEncodings.firstNotNullOfOrNull { enc ->
            rateAndMaskOptions.firstOrNull { it.format.encoding == enc }
        } ?: throw ExclusiveAudioException(
            ExclusiveErrorCode.UNSUPPORTED_SAMPLE_RATE,
            "官方 BIT_PERFECT 候选列表不包含与原生规格(${targetRate}Hz/${spec.bitDepth}bit/${spec.channelCount}ch)无损匹配的配置（可选：${
                bitPerfectOptions.joinToString {
                    "${it.format.sampleRate}Hz/${AudioTrackHiResBackend.encodingName(it.format.encoding)}"
                }
            }）"
        )

        // Step 3: REQUEST — 请求系统绑定首选位完美混音器属性
        if (!listenerRegistered) {
            audioManager.addOnPreferredMixerAttributesChangedListener(listenerExecutor, mixerChangedListener)
            listenerRegistered = true
        }

        val setOk = audioManager.setPreferredMixerAttributes(audioAttributes, usbDeviceInfo, matched)
        if (!setOk) {
            unregisterListener()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.BIT_PERFECT_UNSUPPORTED_BY_HAL,
                "AudioManager.setPreferredMixerAttributes() 返回 false（可能缺乏 MODIFY_AUDIO_SETTINGS 权限或被系统拒绝）"
            )
        }

        // Step 4: VERIFY — 回读校验实际生效属性（采样率、编码位深与声道掩码必须一致）
        val verified = audioManager.getPreferredMixerAttributes(audioAttributes, usbDeviceInfo)
        val isVerifiedBitPerfect = verified != null &&
            verified.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
            verified.format.sampleRate == matched.format.sampleRate &&
            verified.format.encoding == matched.format.encoding &&
            verified.format.channelMask == matched.format.channelMask

        if (!isVerifiedBitPerfect) {
            runCatching { audioManager.clearPreferredMixerAttributes(audioAttributes, usbDeviceInfo) }
            unregisterListener()
            throw ExclusiveAudioException(
                ExclusiveErrorCode.BIT_PERFECT_UNSUPPORTED_BY_HAL,
                "官方 BIT_PERFECT 请求回读校验未通过（actual=$verified），已安全回退"
            )
        }

        appliedMixerAttrs = verified

        // Step 5: 创建与 verified.format.encoding 完全一致的 AudioTrack 绑定 USB DAC，防止 DoP/PCM 落入混音器
        val trackBackend = AudioTrackHiResBackend(
            targetDevice = usbDeviceInfo,
            overrideTier = RouteTier.API34_BIT_PERFECT,
            bitPerfectConfirmed = true,
            forcedEncoding = verified.format.encoding
        )
        trackBackend.onDisconnected = { reason -> onDisconnected?.invoke(reason) }

        val report = try {
            trackBackend.open(spec)
        } catch (t: Throwable) {
            close()
            throw t
        }
        delegateTrack = trackBackend
        currentReport = report
        return report
    }

    override fun start() {
        delegateTrack?.start()
    }

    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        return delegateTrack?.write(data, offset, length) ?: -1
    }

    override fun pause() {
        delegateTrack?.pause()
    }

    override fun flush() {
        delegateTrack?.flush()
    }

    override fun close() {
        delegateTrack?.close()
        delegateTrack = null
        if (appliedMixerAttrs != null) {
            runCatching {
                val cleared = audioManager.clearPreferredMixerAttributes(audioAttributes, usbDeviceInfo)
                BitPerfectLogger.i("已调用 clearPreferredMixerAttributes() -> cleared=$cleared")
            }
            appliedMixerAttrs = null
        }
        unregisterListener()
        currentReport = null
    }

    private fun unregisterListener() {
        if (listenerRegistered) {
            runCatching { audioManager.removeOnPreferredMixerAttributesChangedListener(mixerChangedListener) }
            listenerRegistered = false
        }
    }

    companion object {
        /** 静态能力探测：不改变任何系统状态，仅查询当前机型/DAC 是否暴露了 BIT_PERFECT 通道。 */
        fun probeSupportedBitPerfectFormats(context: Context, device: AudioDeviceInfo): List<AudioMixerAttributes> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return emptyList()
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return runCatching {
                am.getSupportedMixerAttributes(device).filter {
                    it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                }
            }.getOrDefault(emptyList())
        }
    }
}
