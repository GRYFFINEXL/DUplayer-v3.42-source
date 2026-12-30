package com.musicplayer.usbexclusive.source

import android.content.ContentResolver
import android.net.Uri
import com.musicplayer.usbexclusive.model.AudioSpec
import com.musicplayer.usbexclusive.model.DsdMode
import com.musicplayer.usbexclusive.model.SampleType
import java.io.BufferedInputStream
import java.io.InputStream

/**
 * Sony DSF (.dsf) 原生 DSD 直读源。
 *
 * 将 DSF 的块交错结构（例如每声道 4096 字节一块）解交错为逐字节交错 [L0, R0, L1, R1, ...]，
 * 并保持 LSB-first 标志（[AudioSpec.dsdLsbFirst] = true），供 Native DSD 或 DoP 封包器直接零损转换。
 */
class DsfSource private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private var input: CountingInputStream,
    override val spec: AudioSpec,
    override val displayTitle: String,
    private val blockSizePerChannel: Int,
    private val sampleCountPerChannel: Long,
    private val dataSizeBytes: Long,
    private val dataStartOffset: Long
) : AudioSampleSource {

    private val channels = spec.channelCount
    private val blockBuf = ByteArray(blockSizePerChannel * channels)
    private var blockIndex = 0
    private var blockValidBytesPerCh = 0
    private var bytesConsumedPerCh = 0L

    override val durationMs: Long
        get() {
            val rate = spec.dsdBitRate.toLong()
            return if (rate > 0) (sampleCountPerChannel * 1000L) / rate else 0L
        }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        // 对齐到 4 字节/声道（Native DSD32 与 DoP 封包都按整帧分组，避免尾部丢字节）
        var maxFrames = (length / channels / 4) * 4
        if (maxFrames <= 0) maxFrames = length / channels
        if (maxFrames <= 0) return 0

        var written = 0
        while (written < maxFrames * channels) {
            if (blockIndex >= blockValidBytesPerCh) {
                if (!refillBlock()) {
                    return if (written > 0) written else -1
                }
            }
            val availPerCh = blockValidBytesPerCh - blockIndex
            val needPerCh = (maxFrames * channels - written) / channels
            val take = minOf(availPerCh, needPerCh)
            for (i in 0 until take) {
                val srcPos = blockIndex + i
                for (ch in 0 until channels) {
                    buffer[offset + written++] = blockBuf[ch * blockSizePerChannel + srcPos]
                }
            }
            blockIndex += take
        }
        return written
    }

    private fun refillBlock(): Boolean {
        val remainingBytes = dataSizeBytes - bytesConsumedPerCh * channels
        if (remainingBytes <= 0) return false
        val toRead = minOf(blockBuf.size.toLong(), remainingBytes).toInt()
        var total = 0
        while (total < toRead) {
            val n = input.read(blockBuf, total, toRead - total)
            if (n < 0) break
            total += n
        }
        if (total < channels) return false
        blockIndex = 0
        // DSF 最后一块可能不足 blockSizePerChannel，按总样本数截断避免尾部噪声
        val totalValidBytesPerCh = (sampleCountPerChannel + 7L) / 8L
        val leftValid = totalValidBytesPerCh - bytesConsumedPerCh
        blockValidBytesPerCh = minOf(blockSizePerChannel.toLong(), leftValid, (total / channels).toLong()).toInt()
        bytesConsumedPerCh += blockSizePerChannel.toLong()
        return blockValidBytesPerCh > 0
    }

    override fun seekToMs(positionMs: Long): Boolean {
        val bitRate = spec.dsdBitRate.toLong()
        if (bitRate <= 0 || blockSizePerChannel <= 0) return false
        val totalValidBytesPerCh = (sampleCountPerChannel + 7L) / 8L
        val bytesPerSecPerCh = bitRate / 8L
        val targetBytePerCh = ((positionMs.coerceAtLeast(0L) * bytesPerSecPerCh) / 1000L)
            .coerceIn(0L, totalValidBytesPerCh)
        val blockIdx = targetBytePerCh / blockSizePerChannel
        val offsetInBlock = (targetBytePerCh % blockSizePerChannel).toInt()
        return try {
            runCatching { input.close() }
            val raw = resolver.openInputStream(uri) ?: return false
            val fresh = CountingInputStream(BufferedInputStream(raw, 64 * 1024))
            skipFully(fresh, dataStartOffset + blockIdx * blockSizePerChannel * channels)
            input = fresh
            bytesConsumedPerCh = blockIdx * blockSizePerChannel
            if (offsetInBlock == 0) {
                blockIndex = 0
                blockValidBytesPerCh = 0
            } else {
                val ok = refillBlock()
                blockIndex = if (ok) offsetInBlock.coerceAtMost(blockValidBytesPerCh) else 0
                if (!ok) blockValidBytesPerCh = 0
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    override fun close() {
        runCatching { input.close() }
    }

    companion object {
        fun open(resolver: ContentResolver, uri: Uri, title: String): DsfSource {
            val raw = resolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开 DSF 文件: $uri")
            val input = CountingInputStream(BufferedInputStream(raw, 64 * 1024))
            try {
                // DSD chunk (28 bytes)
                val dsdChunk = ByteArray(28)
                if (!readExact(input, dsdChunk)) error("DSF 文件头过短")
                if (String(dsdChunk, 0, 4, Charsets.US_ASCII) != "DSD ") error("不是有效的 DSF 文件")

                // fmt chunk (52 bytes)
                val fmtChunk = ByteArray(52)
                if (!readExact(input, fmtChunk)) error("DSF fmt 块过短")
                if (String(fmtChunk, 0, 4, Charsets.US_ASCII) != "fmt ") error("DSF fmt 块标识错误")
                val fmtSize = readU64LE(fmtChunk, 4)
                val formatId = readU32LE(fmtChunk, 16)
                if (formatId != 0L) error("不支持的 DSF 压缩格式 formatId=$formatId")
                val channels = readU32LE(fmtChunk, 24).toInt()
                val dsdRate = readU32LE(fmtChunk, 28).toInt()
                val bitsPerSample = readU32LE(fmtChunk, 32).toInt()
                val sampleCount = readU64LE(fmtChunk, 36)
                val blockSizePerCh = readU32LE(fmtChunk, 44).toInt()

                if (fmtSize > 52) {
                    skipFully(input, fmtSize - 52)
                }

                // data chunk header (12 bytes)
                val dataHdr = ByteArray(12)
                if (!readExact(input, dataHdr)) error("DSF data 块过短")
                if (String(dataHdr, 0, 4, Charsets.US_ASCII) != "data") error("DSF data 块标识错误")
                val dataChunkSize = readU64LE(dataHdr, 4)
                val dataPayloadSize = (dataChunkSize - 12L).coerceAtLeast(0L)
                val dataStartOffset = input.count

                val spec = AudioSpec(
                    sampleRate = dsdRate / 16,
                    bitDepth = 1,
                    channelCount = channels,
                    sampleType = SampleType.DSD,
                    dsdBitRate = dsdRate,
                    preferredDsdMode = DsdMode.NATIVE_DSD,
                    dsdLsbFirst = (bitsPerSample == 1)
                )
                return DsfSource(resolver, uri, input, spec, title, blockSizePerCh, sampleCount, dataPayloadSize, dataStartOffset)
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
