package com.musicplayer.usbexclusive.source

import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.SampleType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 兼容模式重采样包装源（仅当用户手动指定输出采样率且与文件原生不同时使用）。
 * 线性插值重采样，明确标注“非位完美”。默认跟随文件时不会使用本类。
 */
class ResamplingPcmSource(
    private val inner: AudioSampleSource,
    targetRate: Int
) : AudioSampleSource {

    override val spec: AudioSpec = inner.spec.copy(sampleRate = targetRate)
    override val displayTitle: String get() = inner.displayTitle
    override val durationMs: Long get() = inner.durationMs

    private val channels = inner.spec.channelCount
    private val innerBps = inner.spec.bitDepth / 8
    private val innerFrameBytes = channels * innerBps
    private val ratio = inner.spec.sampleRate.toDouble() / targetRate.toDouble()

    private var pending = ByteArray(0)
    private var pendingPos = 0
    private var frameA: IntArray? = null
    private var frameB: IntArray? = null
    private var pos = 0.0
    private var eos = false

    private fun loadInner(): Boolean {
        if (pendingPos < pending.size) return true
        val buf = ByteArray(innerFrameBytes * 2048)
        val n = inner.read(buf, 0, buf.size)
        if (n <= 0) return false
        pending = if (n == buf.size) buf else buf.copyOf(n)
        pendingPos = 0
        return true
    }

    private fun nextFrame(): IntArray? {
        if (!loadInner()) return null
        if (pending.size - pendingPos < innerFrameBytes) return null
        val f = IntArray(channels)
        for (c in 0 until channels) {
            val o = pendingPos + c * innerBps
            f[c] = when {
                inner.spec.sampleType == SampleType.PCM_FLOAT ->
                    ByteBuffer.wrap(pending, o, 4).order(ByteOrder.LITTLE_ENDIAN).float.let { (it * 8388607f).toInt() }
                innerBps == 2 -> ((pending[o].toInt() and 0xFF) or (pending[o + 1].toInt() shl 8)).toShort().toInt()
                innerBps == 3 -> {
                    var s = (pending[o].toInt() and 0xFF) or ((pending[o + 1].toInt() and 0xFF) shl 8) or ((pending[o + 2].toInt() and 0xFF) shl 16)
                    if (s and 0x800000 != 0) s = s or -0x1000000
                    s
                }
                else -> ByteBuffer.wrap(pending, o, 4).order(ByteOrder.LITTLE_ENDIAN).int
            }
        }
        pendingPos += innerFrameBytes
        return f
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val outBps = spec.bitDepth / 8
        val outFrameBytes = channels * outBps
        val maxFrames = length / outFrameBytes
        if (maxFrames <= 0) return 0
        if (frameA == null) {
            frameA = nextFrame() ?: return -1
            frameB = nextFrame()
        }
        var written = 0
        var a: IntArray? = frameA ?: return -1
        var b: IntArray? = frameB
        while (written < maxFrames) {
            val aa = a
            val bb = b
            if (aa == null || bb == null) { eos = true; break }
            for (c in 0 until channels) {
                val interpolated = aa[c].toDouble() + (bb[c].toDouble() - aa[c].toDouble()) * pos
                val v = interpolated.coerceIn(Int.MIN_VALUE.toDouble(), Int.MAX_VALUE.toDouble()).toInt()
                writeSample(buffer, offset + written * outFrameBytes + c * outBps, v, outBps)
            }
            written++
            pos += ratio
            while (pos >= 1.0) {
                pos -= 1.0
                a = b
                b = nextFrame()
                if (b == null) break
            }
            if (b == null) { eos = true; break }
        }
        frameA = a
        frameB = b
        return if (written > 0) written * outFrameBytes else -1
    }

    private fun writeSample(buf: ByteArray, o: Int, v: Int, bps: Int) {
        when {
            spec.sampleType == SampleType.PCM_FLOAT -> {
                val f = (v.coerceIn(-8388608, 8388607) / 8388607f)
                ByteBuffer.wrap(buf, o, 4).order(ByteOrder.LITTLE_ENDIAN).putFloat(f)
            }
            bps == 2 -> {
                val s = v.coerceIn(-32768, 32767)
                buf[o] = (s and 0xFF).toByte()
                buf[o + 1] = ((s shr 8) and 0xFF).toByte()
            }
            bps == 3 -> {
                val s = v.coerceIn(-8388608, 8388607)
                buf[o] = (s and 0xFF).toByte()
                buf[o + 1] = ((s shr 8) and 0xFF).toByte()
                buf[o + 2] = ((s shr 16) and 0xFF).toByte()
            }
            else -> ByteBuffer.wrap(buf, o, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(v)
        }
    }

    override fun seekToMs(positionMs: Long): Boolean {
        val ok = inner.seekToMs(positionMs)
        pending = ByteArray(0); pendingPos = 0
        frameA = null; frameB = null; pos = 0.0; eos = false
        return ok
    }

    override fun close() = inner.close()
}
