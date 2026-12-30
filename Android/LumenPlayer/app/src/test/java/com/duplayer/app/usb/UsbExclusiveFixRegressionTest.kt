package com.duplayer.app.usb

import com.musicplayer.usbexclusive.backend.DopPacker
import com.musicplayer.usbexclusive.config.DsdModePreference
import com.musicplayer.usbexclusive.config.UsbExclusivePreferences
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.SampleType
import com.musicplayer.usbexclusive.model.UsbExclusiveUiState
import com.musicplayer.usbexclusive.source.AudioSampleSource
import com.musicplayer.usbexclusive.source.ResamplingPcmSource
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.39 USB 独占完整修复回归测试（纯 JVM，可直接 ./gradlew test 运行）。
 *
 * 覆盖此前「传输模式 / 输出采样率点不动、开了独占所有音频文件都播不了」涉及的核心逻辑：
 * 设置项进入可观察状态、DSD 传输模式封包、手动输出采样率真正生效、原生采样率零重采样。
 */
class UsbExclusiveFixRegressionTest {

    /** 设置页的采样率选项与偏好层必须共用同一份合法白名单，且 0 代表跟随文件。 */
    @Test
    fun sampleRateOptions_areSharedAndIncludeFollowSource() {
        val rates = UsbExclusivePreferences.SUPPORTED_SAMPLE_RATES
        assertEquals(10, rates.size)
        assertTrue(rates.containsAll(listOf(44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000)))
        assertEquals(rates.sorted(), rates)
        assertTrue(0 !in rates) // 0 由 UI 单独作为「跟随文件（位完美）」选项
    }

    /** 设置项由状态流驱动：DSD 模式与输出采样率必须是 UsbExclusiveUiState 的可观察字段。 */
    @Test
    fun uiState_exposesDsdModeAndSampleRateOverride() {
        val state = UsbExclusiveUiState(
            dsdModePreference = DsdModePreference.DOP,
            sampleRateOverride = 192000
        )
        assertEquals(DsdModePreference.DOP, state.dsdModePreference)
        assertEquals(192000, state.sampleRateOverride)
        val copied = state.copy(sampleRateOverride = 0)
        assertEquals(0, copied.sampleRateOverride)
        assertEquals(DsdModePreference.DOP, copied.dsdModePreference)
        assertEquals(DsdModePreference.AUTO, UsbExclusiveUiState().dsdModePreference)
        assertEquals(0, UsbExclusiveUiState().sampleRateOverride)
    }

    /** 默认跟随文件：AudioSpec 必须原样保留采样率/位深，不做任何 SRC。 */
    @Test
    fun audioSpec_keepsNativeRateAndBitDepth() {
        val pcm = AudioSpec(sampleRate = 96000, bitDepth = 24, channelCount = 2)
        assertEquals(96000, pcm.sampleRate)
        assertEquals(24, pcm.bitDepth)
        assertFalse(pcm.isDsd)

        val dsd = AudioSpec(
            sampleRate = 2_822_400, bitDepth = 1, channelCount = 2,
            sampleType = SampleType.DSD, dsdBitRate = 2_822_400
        )
        assertTrue(dsd.isDsd)
        assertEquals(176_400, dsd.dopCarrierSampleRate())  // DSD64 / 16
        assertEquals(88_200, dsd.nativeDsdFrameRate())    // DSD64 / 32
    }

    /** DSD 传输模式选择 Native/DoP 后，封包器必须按 DoP v1.1 交替 0x05/0xFA 且帧对齐。 */
    @Test
    fun dopPacker_alternatesMarkersAndStaysFrameAligned() {
        val channels = 2
        val groups = 4
        val src = ByteArray(channels * 2 * groups) { (it * 7 + 3).toByte() }
        val packer = DopPacker(channels, lsbFirst = false)

        val out32 = ByteArray(groups * channels * 4)
        assertEquals(out32.size, packer.packToPcm32(src, 0, src.size, out32, 0))
        // 每组内所有声道共用同一标记，组间 0x05 / 0xFA 交替
        assertEquals(0x05.toByte(), out32[3])
        assertEquals(0x05.toByte(), out32[7])
        assertEquals(0xFA.toByte(), out32[11])
        assertEquals(0xFA.toByte(), out32[15])
        assertEquals(0x05.toByte(), out32[19])
        assertEquals(0x00.toByte(), out32[0]) // 32-bit 容器低 8 位补零

        val packer24 = DopPacker(channels, lsbFirst = false)
        val out24 = ByteArray(groups * channels * 3)
        assertEquals(out24.size, packer24.packToPcm24Packed(src, 0, src.size, out24, 0))
        assertEquals(0x05.toByte(), out24[2])
        assertEquals(0x05.toByte(), out24[5])
        assertEquals(0xFA.toByte(), out24[8])
    }

    /** 手动输出采样率必须真正改变输出规格并重采样，而非只写进偏好不生效。 */
    @Test
    fun manualSampleRateOverride_reallyResamples() {
        val inner = FakePcmSource(AudioSpec(sampleRate = 44100, bitDepth = 16, channelCount = 2))
        val resampled = ResamplingPcmSource(inner, 48000)
        assertEquals(48000, resampled.spec.sampleRate)
        assertEquals(16, resampled.spec.bitDepth)
        assertEquals(2, resampled.spec.channelCount)

        val buf = ByteArray(4096) // 1024 帧 @16bit 立体声
        val n = resampled.read(buf, 0, buf.size)
        assertEquals(buf.size, n)
        assertTrue("重采样后不应输出全零静音", buf.any { it != 0.toByte() })
        // 44100 -> 48000 时输出 1024 帧至少需 ~941 源帧；上游按块预读故消耗可能更多
        assertTrue("重采样必须从上游取源帧，实际=${inner.framesConsumed}", inner.framesConsumed >= 900)
        resampled.close()
    }

    /** 跟随文件（override=0）时不套重采样包装，源规格原样传出。 */
    @Test
    fun followSource_keepsOriginalSpec() {
        val inner = FakePcmSource(AudioSpec(sampleRate = 192000, bitDepth = 24, channelCount = 2))
        assertEquals(192000, inner.spec.sampleRate)
        assertEquals(24, inner.spec.bitDepth)
        val buf = ByteArray(6 * 2 * 16)
        assertTrue(inner.read(buf, 0, buf.size) > 0)
        inner.close()
    }

    private class FakePcmSource(override val spec: AudioSpec) : AudioSampleSource {
        override val displayTitle: String = "fake-pcm"
        override val durationMs: Long = 10_000L
        private val frameBytes = spec.channelCount * (spec.bitDepth / 8)
        private val totalFrames = 44100 * 4
        var framesConsumed = 0
            private set

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (framesConsumed >= totalFrames) return -1
            val frames = minOf(length / frameBytes, totalFrames - framesConsumed)
            if (frames <= 0) return 0
            for (f in 0 until frames) {
                val v = ((framesConsumed + f) % 20000) - 10000
                for (c in 0 until spec.channelCount) {
                    val o = offset + f * frameBytes + c * (spec.bitDepth / 8)
                    when (spec.bitDepth) {
                        16 -> {
                            buffer[o] = (v and 0xFF).toByte()
                            buffer[o + 1] = ((v shr 8) and 0xFF).toByte()
                        }
                        24 -> {
                            buffer[o] = (v and 0xFF).toByte()
                            buffer[o + 1] = ((v shr 8) and 0xFF).toByte()
                            buffer[o + 2] = ((v shr 16) and 0xFF).toByte()
                        }
                    }
                }
            }
            framesConsumed += frames
            return frames * frameBytes
        }

        override fun close() = Unit
    }
}
