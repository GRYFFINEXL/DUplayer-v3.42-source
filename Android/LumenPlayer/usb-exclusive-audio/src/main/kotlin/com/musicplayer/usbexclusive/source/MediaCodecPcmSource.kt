package com.musicplayer.usbexclusive.source

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.SampleType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 基于 Android MediaExtractor + MediaCodec 的零重采样 PCM 直读源。
 *
 * 让 FLAC / ALAC / MP3 / AAC / OGG / Opus 等压缩格式也能真正进入 USB 独占链路：
 * 解码器按文件原生采样率输出 PCM（不经过系统混音 / SRC），位深尽量保持原生
 * （无损 24-bit 优先 24-bit packed，其次 float→24-bit 无损转换；其余 16-bit）。
 *
 * 注意：MediaCodec 解码本身是文件解码（非系统重采样），采样率保持原生，故仍属
 * “应用内位完美/高保真”范畴；是否全局硬件独占取决于上层输出路线（USB Direct 等）。
 */
class MediaCodecPcmSource private constructor(
    private val context: Context,
    private val uri: Uri,
    override val displayTitle: String,
    override val spec: AudioSpec,
    override val durationMs: Long,
    private val mime: String,
    private val trackIndex: Int,
    private val outEncoding: Int
) : AudioSampleSource {

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var pending = ByteArray(0)
    private var pendingPos = 0
    private var inputDone = false
    private var outputDone = false
    private var started = false
    private var pendingSeekMs: Long = -1L
    private val channels = spec.channelCount
    private val bytesPerFrame = channels * (spec.bitDepth / 8)

    private var configuredEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    private fun ensureStarted() {
        if (started) return
        started = true
        val ex = MediaExtractor()
        ex.setDataSource(context, uri, null)
        ex.selectTrack(trackIndex)
        extractor = ex
        val fmt = ex.getTrackFormat(trackIndex)
        val dec = MediaCodec.createDecoderByType(mime)
        // 请求原生位深输出；必须保留原轨 MediaFormat 中的 csd-0/1/2 与声道掩码等关键配置，
        // 绝不能用空白 createAudioFormat 丢掉 csd（会导致 AAC/ALAC/FLAC/Opus 解码失败或静音）。
        var configured = false
        val tryEncodings = if (outEncoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
            listOf(AudioFormat.ENCODING_PCM_24BIT_PACKED, AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT)
        } else {
            listOf(AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_FLOAT)
        }
        var lastErr: Throwable? = null
        for (enc in tryEncodings) {
            try {
                val cfg = ex.getTrackFormat(trackIndex)
                cfg.setInteger(MediaFormat.KEY_PCM_ENCODING, enc)
                dec.configure(cfg, null, null, 0)
                dec.start()
                configuredEncoding = enc
                configured = true
                break
            } catch (t: Throwable) {
                lastErr = t
                runCatching { dec.reset() }
            }
        }
        if (!configured) {
            // 兜底：部分解码器不允许在 configure 时显式传 KEY_PCM_ENCODING，原样传入 trackFormat
            try {
                val rawCfg = ex.getTrackFormat(trackIndex)
                dec.configure(rawCfg, null, null, 0)
                dec.start()
                configuredEncoding = AudioFormat.ENCODING_PCM_16BIT
                configured = true
            } catch (t: Throwable) {
                lastErr = t
                runCatching { dec.reset() }
            }
        }
        if (!configured) {
            runCatching { dec.release() }
            runCatching { ex.release() }
            throw IllegalStateException("MediaCodec 无法解码 $mime: ${lastErr?.message}", lastErr)
        }
        codec = dec
        if (pendingSeekMs >= 0L) {
            runCatching {
                ex.seekTo(pendingSeekMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                dec.flush()
            }
            pendingSeekMs = -1L
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0) return 0
        ensureStarted()
        var written = 0
        while (written < length) {
            if (pendingPos >= pending.size) {
                if (!pump()) {
                    return if (written > 0) written else -1
                }
                if (pendingPos >= pending.size) continue
            }
            val avail = pending.size - pendingPos
            val take = minOf(avail, length - written)
            // 帧对齐，避免半帧
            val aligned = if (bytesPerFrame > 0) (take / bytesPerFrame) * bytesPerFrame else take
            val n = if (aligned > 0) aligned else take
            System.arraycopy(pending, pendingPos, buffer, offset + written, n)
            pendingPos += n
            written += n
            if (pendingPos >= pending.size && outputDone) {
                return if (written > 0) written else -1
            }
        }
        return written
    }

    /** 泵一次解码，把输出 PCM 追加到 pending。返回 false 表示 EOS 且无数据。 */
    private fun pump(): Boolean {
        val ex = extractor ?: return false
        val dec = codec ?: return false
        if (!inputDone) {
            val inIdx = dec.dequeueInputBuffer(2_000)
            if (inIdx >= 0) {
                val inBuf = dec.getInputBuffer(inIdx) ?: return false
                val sampleSize = ex.readSampleData(inBuf, 0)
                if (sampleSize < 0) {
                    dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    dec.queueInputBuffer(inIdx, 0, sampleSize, ex.sampleTime.coerceAtLeast(0L), 0)
                    ex.advance()
                }
            }
        }
        val outIdx = dec.dequeueOutputBuffer(bufferInfo, 2_000)
        if (outIdx >= 0) {
            val outBuf = dec.getOutputBuffer(outIdx)
            if (outBuf != null && bufferInfo.size > 0) {
                outBuf.order(ByteOrder.LITTLE_ENDIAN)
                outBuf.position(bufferInfo.offset)
                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                val chunk = convert(outBuf)
                if (chunk.isNotEmpty()) {
                    pending = if (pendingPos >= pending.size) chunk else pending.copyOfRange(pendingPos, pending.size) + chunk
                    // 无论此前是否还有剩余未读字节，压缩拼接后的新数组下标都必须从 0 开始
                    pendingPos = 0
                }
            }
            dec.releaseOutputBuffer(outIdx, false)
            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            return true
        }
        return !outputDone
    }

    private fun convert(outBuf: ByteBuffer): ByteArray {
        // 部分机型/解码器不回传 KEY_PCM_ENCODING（或 getInteger 抛异常），
        // 此时按实际配置成功的格式（而非初始请求的 24-bit）解读，避免把 16-bit 数据当 24-bit 解析成噪声。
        val actualEnc = runCatching {
            val outFmt = codec?.outputFormat
            if (outFmt != null && outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                configuredEncoding
            }
        }.getOrDefault(configuredEncoding)
        val nSamples: Int
        val samples: IntArray
        when (actualEnc) {
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                nSamples = outBuf.remaining() / 3
                samples = IntArray(nSamples)
                for (i in 0 until nSamples) {
                    val b0 = outBuf.get().toInt() and 0xFF
                    val b1 = outBuf.get().toInt() and 0xFF
                    val b2 = outBuf.get().toInt() and 0xFF
                    var s = b0 or (b1 shl 8) or (b2 shl 16)
                    if (s and 0x800000 != 0) s = s or -0x1000000
                    samples[i] = s
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                nSamples = outBuf.remaining() / 4
                samples = IntArray(nSamples)
                for (i in 0 until nSamples) {
                    val f = outBuf.float.coerceIn(-1f, 1f)
                    samples[i] = if (spec.bitDepth >= 24) (f * 8388607f).toInt() else (f * 32767f).toInt()
                }
            }
            else -> {
                nSamples = outBuf.remaining() / 2
                samples = IntArray(nSamples)
                for (i in 0 until nSamples) samples[i] = outBuf.short.toInt()
            }
        }
        // 统一输出为 spec.bitDepth（16 或 24），保证与后端开流位深一致
        return if (spec.bitDepth >= 24) {
            val b = ByteArray(nSamples * 3)
            for (i in 0 until nSamples) {
                var s = samples[i]
                if (actualEnc == AudioFormat.ENCODING_PCM_16BIT) s = s shl 8
                if (s > 8388607) s = 8388607
                if (s < -8388608) s = -8388608
                b[i * 3] = (s and 0xFF).toByte()
                b[i * 3 + 1] = ((s shr 8) and 0xFF).toByte()
                b[i * 3 + 2] = ((s shr 16) and 0xFF).toByte()
            }
            b
        } else {
            val b = ByteArray(nSamples * 2)
            for (i in 0 until nSamples) {
                var s = samples[i]
                if (actualEnc == AudioFormat.ENCODING_PCM_24BIT_PACKED) s = s shr 8
                if (s > 32767) s = 32767
                if (s < -32768) s = -32768
                b[i * 2] = (s and 0xFF).toByte()
                b[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            }
            b
        }
    }

    override fun seekToMs(positionMs: Long): Boolean {
        if (extractor == null) {
            pendingSeekMs = positionMs.coerceAtLeast(0L)
            return true
        }
        val ex = extractor ?: return false
        val dec = codec ?: return false
        return try {
            ex.seekTo(positionMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            dec.flush()
            pending = ByteArray(0)
            pendingPos = 0
            inputDone = false
            outputDone = false
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun close() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { extractor?.release() }
        codec = null
        extractor = null
    }

    companion object {
        private val LOSSLESS = setOf("audio/flac", "audio/alac", "audio/raw", "audio/opus")

        fun openIfSupported(context: Context, uri: Uri, title: String): MediaCodecPcmSource? {
            val ex = MediaExtractor()
            return try {
                ex.setDataSource(context, uri, null)
                var track = -1
                var fmt: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (m.startsWith("audio/")) { track = i; fmt = f; break }
                }
                if (track < 0 || fmt == null) { ex.release(); return null }
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return null
                val rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
                val lossless = mime in LOSSLESS
                val enc = if (lossless) AudioFormat.ENCODING_PCM_24BIT_PACKED else AudioFormat.ENCODING_PCM_16BIT
                val bitDepth = if (lossless) 24 else 16
                val spec = AudioSpec(sampleRate = rate, bitDepth = bitDepth, channelCount = ch, sampleType = SampleType.PCM_INT)
                ex.release()
                MediaCodecPcmSource(context, uri, title, spec, durUs / 1000, mime, track, enc)
            } catch (_: Throwable) {
                runCatching { ex.release() }
                null
            }
        }
    }
}
