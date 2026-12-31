package com.musicplayer.usbexclusive.source

import android.content.ContentResolver
import android.net.Uri
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.SampleType
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * 零损 WAV / WAVE_FORMAT_EXTENSIBLE 直读源（支持 16/24/32-bit INT 与 32-bit FLOAT，最高 768kHz）。
 * 绝不插入重采样或软件增益。
 */
class WavPcmSource private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private var input: CountingInputStream,
    override val spec: AudioSpec,
    override val displayTitle: String,
    private val dataSizeBytes: Long,
    private val dataStartOffset: Long
) : AudioSampleSource {

    private var bytesRead: Long = 0L

    override val durationMs: Long
        get() {
            val bytesPerSec = spec.sampleRate.toLong() * spec.channelCount * (spec.bitDepth / 8)
            return if (bytesPerSec > 0) (dataSizeBytes * 1000L) / bytesPerSec else 0L
        }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val remaining = dataSizeBytes - bytesRead
        if (remaining <= 0) return -1
        val frameSize = spec.channelCount * (spec.bitDepth / 8)
        val rawToRead = minOf(length.toLong(), remaining).toInt()
        val aligned = if (frameSize > 0) (rawToRead / frameSize) * frameSize else rawToRead
        val toRead = if (aligned > 0) aligned else rawToRead
        var total = 0
        while (total < toRead) {
            val n = input.read(buffer, offset + total, toRead - total)
            if (n <= 0) break
            total += n
        }
        if (total == 0) return -1
        bytesRead += total
        return total
    }

    override fun seekToMs(positionMs: Long): Boolean {
        val bytesPerFrame = spec.channelCount * (spec.bitDepth / 8)
        if (bytesPerFrame <= 0) return false
        val targetFrame = (positionMs.coerceAtLeast(0L) * spec.sampleRate.toLong()) / 1000L
        val targetBytes = (targetFrame * bytesPerFrame).coerceIn(0L, dataSizeBytes)
        val aligned = (targetBytes / bytesPerFrame) * bytesPerFrame
        return try {
            runCatching { input.close() }
            val raw = resolver.openInputStream(uri) ?: return false
            val fresh = CountingInputStream(BufferedInputStream(raw, 64 * 1024))
            skipFully(fresh, dataStartOffset + aligned)
            input = fresh
            bytesRead = aligned
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun close() {
        runCatching { input.close() }
    }

    companion object {
        private const val WAVE_FORMAT_PCM = 0x0001
        private const val WAVE_FORMAT_IEEE_FLOAT = 0x0003
        private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

        fun open(resolver: ContentResolver, uri: Uri, title: String): WavPcmSource {
            val rawStream = resolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开音频流: $uri")
            val input = CountingInputStream(BufferedInputStream(rawStream, 64 * 1024))
            try {
                val riff = ByteArray(12)
                if (!readExact(input, riff)) error("WAV 文件头损坏")
                val id = String(riff, 0, 4, Charsets.US_ASCII)
                val wave = String(riff, 8, 4, Charsets.US_ASCII)
                if ((id != "RIFF" && id != "RF64") || wave != "WAVE") {
                    error("不是有效的 WAV 文件 (id=$id, type=$wave)")
                }

                var sampleRate = 0
                var channels = 0
                var bitsPerSample = 0
                var sampleType = SampleType.PCM_INT
                var dataSize = -1L
                var dataStartOffset = -1L
                var rf64DataSize = -1L

                val chunkHdr = ByteArray(8)
                while (readExact(input, chunkHdr)) {
                    val chunkId = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                    val chunkSize = readU32LE(chunkHdr, 4)

                    when (chunkId) {
                        "ds64" -> {
                            val ds64 = ByteArray(chunkSize.toInt())
                            if (!readExact(input, ds64)) error("RF64 ds64 块不完整")
                            if (ds64.size >= 16) {
                                rf64DataSize = readU64LE(ds64, 8)
                            }
                        }

                        "fmt " -> {
                            val fmt = ByteArray(chunkSize.toInt())
                            if (!readExact(input, fmt)) error("WAV fmt 块不完整")
                            val formatTag = readU16LE(fmt, 0)
                            channels = readU16LE(fmt, 2)
                            sampleRate = readU32LE(fmt, 4).toInt()
                            bitsPerSample = readU16LE(fmt, 14)

                            val effectiveTag = if (formatTag == WAVE_FORMAT_EXTENSIBLE && fmt.size >= 26) {
                                readU16LE(fmt, 24)
                            } else {
                                formatTag
                            }
                            sampleType = when (effectiveTag) {
                                WAVE_FORMAT_PCM -> SampleType.PCM_INT
                                WAVE_FORMAT_IEEE_FLOAT -> SampleType.PCM_FLOAT
                                else -> error("不支持的 WAV 编码格式 tag=0x${effectiveTag.toString(16)}")
                            }
                        }

                        "data" -> {
                            dataSize = if (id == "RF64" && chunkSize == 0xFFFF_FFFFL && rf64DataSize > 0) {
                                rf64DataSize
                            } else {
                                chunkSize
                            }
                            dataStartOffset = input.count
                            break
                        }

                        else -> {
                            skipFully(input, chunkSize)
                        }
                    }
                    // RIFF 块长度奇数对齐填充字节
                    if ((chunkSize and 1L) != 0L) {
                        skipFully(input, 1)
                    }
                }

                if (sampleRate <= 0 || channels <= 0 || bitsPerSample <= 0 || dataSize < 0 || dataStartOffset < 0) {
                    error("WAV 元数据缺失: rate=$sampleRate, ch=$channels, bits=$bitsPerSample, data=$dataSize")
                }

                val spec = AudioSpec(
                    sampleRate = sampleRate,
                    bitDepth = bitsPerSample,
                    channelCount = channels,
                    sampleType = sampleType
                )
                return WavPcmSource(resolver, uri, input, spec, title, dataSize, dataStartOffset)
            } catch (t: Throwable) {
                runCatching { input.close() }
                throw t
            }
        }

        private fun skipFully(input: InputStream, bytes: Long) {
            var left = bytes
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped > 0) {
                    left -= skipped
                } else {
                    if (input.read() < 0) break
                    left -= 1
                }
            }
        }
    }
}
