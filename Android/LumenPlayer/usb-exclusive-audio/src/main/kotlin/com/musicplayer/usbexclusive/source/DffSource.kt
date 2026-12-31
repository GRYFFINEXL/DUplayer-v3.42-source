package com.musicplayer.usbexclusive.source

import android.content.ContentResolver
import android.net.Uri
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.DsdMode
import com.musicplayer.usbexclusive.model.SampleType
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * DSDIFF (.dff) 原生 DSD 直读源（仅支持未压缩 'DSD ' 数据块）。
 * DFF 默认字节逐声道交错 [L0, R0, L1, R1, ...]，且为 MSB-first（[AudioSpec.dsdLsbFirst] = false）。
 */
class DffSource private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private var input: CountingInputStream,
    override val spec: AudioSpec,
    override val displayTitle: String,
    private val dataSizeBytes: Long,
    private val dataStartOffset: Long
) : AudioSampleSource {

    private var bytesRead = 0L

    override val durationMs: Long
        get() {
            val totalBitsPerCh = (dataSizeBytes / spec.channelCount) * 8L
            val rate = spec.dsdBitRate.toLong()
            return if (rate > 0) (totalBitsPerCh * 1000L) / rate else 0L
        }

    override fun seekToMs(positionMs: Long): Boolean {
        val bitRate = spec.dsdBitRate.toLong()
        if (bitRate <= 0 || spec.channelCount <= 0) return false
        val totalBytesPerCh = dataSizeBytes / spec.channelCount
        val targetBytesPerCh = ((positionMs.coerceAtLeast(0L) * (bitRate / 8L)) / 1000L)
            .coerceIn(0L, totalBytesPerCh)
        val aligned = targetBytesPerCh * spec.channelCount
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

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val remaining = dataSizeBytes - bytesRead
        if (remaining <= 0) return -1
        val rawLen = minOf(length.toLong(), remaining).toInt()
        val group = spec.channelCount * 4
        var aligned = (rawLen / group) * group
        if (aligned <= 0) aligned = (rawLen / spec.channelCount) * spec.channelCount
        val toRead = if (aligned > 0) aligned else rawLen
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

    override fun close() {
        runCatching { input.close() }
    }

    companion object {
        fun open(resolver: ContentResolver, uri: Uri, title: String): DffSource {
            val raw = resolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开 DFF 文件: $uri")
            val input = CountingInputStream(BufferedInputStream(raw, 64 * 1024))
            try {
                val frm8 = ByteArray(16)
                if (!readExact(input, frm8)) error("DFF 文件头过短")
                if (String(frm8, 0, 4, Charsets.US_ASCII) != "FRM8" ||
                    String(frm8, 12, 4, Charsets.US_ASCII) != "DSD "
                ) {
                    error("不是有效的 DSDIFF (.dff) 文件")
                }

                var dsdRate = 0
                var channels = 0
                var compression = "DSD "
                var dataSize = -1L
                var dataStartOffset = -1L

                val hdr = ByteArray(12)
                while (readExact(input, hdr)) {
                    val id = String(hdr, 0, 4, Charsets.US_ASCII)
                    val size = readU64BE(hdr, 4)

                    when (id) {
                        "PROP" -> {
                            val propEnd = size - 4L
                            val propType = ByteArray(4)
                            if (!readExact(input, propType)) error("DFF PROP 类型缺失")
                            val propTypeStr = String(propType, 0, 4, Charsets.US_ASCII)
                            if (propTypeStr != "SND ") {
                                skipFully(input, propEnd)
                            } else {
                                var consumed = 0L
                                while (consumed < propEnd) {
                                    val subHdr = ByteArray(12)
                                    if (!readExact(input, subHdr)) error("DFF PROP 子块不完整")
                                    val subId = String(subHdr, 0, 4, Charsets.US_ASCII)
                                    val subSize = readU64BE(subHdr, 4)
                                    consumed += 12L

                                    when (subId) {
                                        "FS  " -> {
                                            val b = ByteArray(4)
                                            if (!readExact(input, b)) error("DFF FS 块不完整")
                                            dsdRate = readU32BE(b, 0).toInt()
                                            if (subSize > 4) skipFully(input, subSize - 4)
                                        }

                                        "CHNL" -> {
                                            val b = ByteArray(2)
                                            if (!readExact(input, b)) error("DFF CHNL 块不完整")
                                            channels = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                                            if (subSize > 2) skipFully(input, subSize - 2)
                                        }

                                        "CMPR" -> {
                                            val b = ByteArray(4)
                                            if (!readExact(input, b)) error("DFF CMPR 块不完整")
                                            compression = String(b, 0, 4, Charsets.US_ASCII)
                                            if (subSize > 4) skipFully(input, subSize - 4)
                                        }

                                        else -> skipFully(input, subSize)
                                    }
                                    consumed += subSize
                                    if ((subSize and 1L) != 0L) {
                                        skipFully(input, 1)
                                        consumed += 1L
                                    }
                                }
                            }
                        }

                        "DSD " -> {
                            dataSize = size
                            dataStartOffset = input.count
                            break
                        }

                        else -> skipFully(input, size)
                    }
                    if ((size and 1L) != 0L) {
                        skipFully(input, 1)
                    }
                }

                if (compression != "DSD ") {
                    error("不支持的 DFF 压缩格式（例如 DST）：'$compression'")
                }
                if (dsdRate <= 0 || channels <= 0 || dataSize < 0 || dataStartOffset < 0) {
                    error("DFF 元数据缺失: rate=$dsdRate, ch=$channels, data=$dataSize")
                }

                val spec = AudioSpec(
                    sampleRate = dsdRate / 16,
                    bitDepth = 1,
                    channelCount = channels,
                    sampleType = SampleType.DSD,
                    dsdBitRate = dsdRate,
                    preferredDsdMode = DsdMode.NATIVE_DSD,
                    dsdLsbFirst = false
                )
                return DffSource(resolver, uri, input, spec, title, dataSize, dataStartOffset)
            } catch (t: Throwable) {
                runCatching { input.close() }
                throw t
            }
        }

        private fun skipFully(input: InputStream, bytes: Long) {
            var left = bytes
            while (left > 0) {
                val n = input.skip(left)
                if (n > 0) left -= n
                else {
                    if (input.read() < 0) break
                    left -= 1
                }
            }
        }
    }
}
