package com.musicplayer.usbexclusive.source

import android.content.Context
import android.net.Uri
import com.musicplayer.usbexclusive.model.AudioSpec
import java.io.Closeable
import java.io.InputStream

/**
 * 统一音频解码输出源接口（严禁在实现中插入重采样/EQ/软件增益）。
 *
 * 宿主机 App 可把现有解码器（FFmpeg / libflac / MediaCodec / ExoPlayer 自定义 Renderer）
 * 适配为此接口，直接喂给 [com.musicplayer.usbexclusive.engine.UsbExclusiveAudioEngine]。
 *
 * 数据格式约定：
 * - PCM_INT 16-bit: 小端序交错 L,R (2 bytes/sample)
 * - PCM_INT 24-bit: 小端序紧凑打包 L,R (3 bytes/sample)
 * - PCM_INT 32-bit: 小端序交错 L,R (4 bytes/sample)
 * - PCM_FLOAT 32-bit: IEEE-754 float32 小端序交错 L,R
 * - DSD: 按帧交错的 1-bit 原始字节（每个字节 8 个 DSD 采样点），
 *   [AudioSpec.dsdLsbFirst] 标明每字节位序（DSF 为 true，DFF 为 false）。
 *   例如双声道：每次读取的字节数组严格按每声道 1 字节交替：[L0, R0, L1, R1, ...]。
 */
interface AudioSampleSource : Closeable {
    val spec: AudioSpec
    val displayTitle: String
    val durationMs: Long

    /**
     * 读取原始未处理字节到 [buffer]。
     * @return 实际读取字节数，EOF 返回 -1。
     */
    fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int

    /** 跳转到指定毫秒（不支持时返回 false）。 */
    fun seekToMs(positionMs: Long): Boolean = false

    companion object {
        /** 自动识别并打开内置支持的 WAV / DSF / DFF 文件（零重采样直读）。 */
        fun openBuiltIn(context: Context, uri: Uri, title: String? = null): AudioSampleSource {
            val resolver = context.contentResolver
            val name = title ?: uri.lastPathSegment ?: "audio"
            val lower = name.lowercase()
            return when {
                lower.endsWith(".dsf") -> DsfSource.open(resolver, uri, name)
                lower.endsWith(".dff") -> DffSource.open(resolver, uri, name)
                lower.endsWith(".wav") || lower.endsWith(".wave") -> WavPcmSource.open(resolver, uri, name)
                else -> {
                    // 通过文件头魔数嗅探
                    val header = ByteArray(12)
                    val n = resolver.openInputStream(uri)?.use { it.read(header) } ?: 0
                    if (n >= 4) {
                        val magic = String(header, 0, 4, Charsets.US_ASCII)
                        when (magic) {
                            "DSD " -> return DsfSource.open(resolver, uri, name)
                            "FRM8" -> return DffSource.open(resolver, uri, name)
                            "RIFF", "RF64" -> return WavPcmSource.open(resolver, uri, name)
                        }
                    }
                    throw IllegalArgumentException(
                        "内置直读源仅支持 WAV/DSF/DFF，其他格式（如 FLAC/ALAC）请将宿主机解码器适配为 AudioSampleSource：$name"
                    )
                }
            }
        }
    }
}

internal fun readExact(input: InputStream, dst: ByteArray, off: Int = 0, len: Int = dst.size): Boolean {
    var total = 0
    while (total < len) {
        val n = input.read(dst, off + total, len - total)
        if (n < 0) return false
        total += n
    }
    return true
}

/** 统计逻辑已消费字节数（用于记录 data 块起始偏移，支持无损 seek）。 */
internal class CountingInputStream(private val inner: InputStream) : InputStream() {
    var count: Long = 0L
        private set

    override fun read(): Int {
        val b = inner.read()
        if (b >= 0) count++
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = inner.read(b, off, len)
        if (n > 0) count += n
        return n
    }

    override fun skip(n: Long): Long {
        val s = inner.skip(n)
        if (s > 0) count += s
        return s
    }

    override fun available(): Int = inner.available()

    override fun close() {
        inner.close()
    }
}

internal fun readU16LE(b: ByteArray, o: Int): Int =
    (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

internal fun readU32LE(b: ByteArray, o: Int): Long =
    (b[o].toLong() and 0xFFL) or
        ((b[o + 1].toLong() and 0xFFL) shl 8) or
        ((b[o + 2].toLong() and 0xFFL) shl 16) or
        ((b[o + 3].toLong() and 0xFFL) shl 24)

internal fun readU64LE(b: ByteArray, o: Int): Long =
    readU32LE(b, o) or (readU32LE(b, o + 4) shl 32)

internal fun readU32BE(b: ByteArray, o: Int): Long =
    ((b[o].toLong() and 0xFFL) shl 24) or
        ((b[o + 1].toLong() and 0xFFL) shl 16) or
        ((b[o + 2].toLong() and 0xFFL) shl 8) or
        (b[o + 3].toLong() and 0xFFL)

internal fun readU64BE(b: ByteArray, o: Int): Long =
    (readU32BE(b, o) shl 32) or readU32BE(b, o + 4)
