package com.duplayer.app.usb

import android.content.Context
import android.net.Uri
import com.duplayer.app.data.MediaItem
import com.musicplayer.usbexclusive.source.AudioSampleSource
import com.musicplayer.usbexclusive.source.MediaCodecPcmSource

class UsbFormatUnsupportedException(val format: String) :
    Exception("USB exclusive direct source does not support format: $format")

object UsbAudioSources {
    private val DIRECT = setOf("wav", "wave", "dsf", "dff")

    /** 是否可尝试 USB 独占（音频条目均尝试：直读 WAV/DSF/DFF，其余走 MediaCodec 零重采样解码）。 */
    fun isSupported(context: Context, item: MediaItem): Boolean = !item.isVideo

    fun isDirectSupported(context: Context, item: MediaItem): Boolean =
        kindOf(context, item) != null

    fun kindOf(context: Context, item: MediaItem): String? {
        if (item.isVideo) return null
        val ext = item.name.substringAfterLast('.', "").lowercase()
        if (ext in DIRECT) return ext
        return try {
            val ins = context.contentResolver.openInputStream(Uri.parse(item.uri)) ?: return null
            ins.use { s ->
                val h = ByteArray(16)
                val n = s.read(h)
                if (n < 12) return@use null
                val m4 = String(h, 0, 4, Charsets.US_ASCII)
                when {
                    (m4 == "RIFF" || m4 == "RF64") && String(h, 8, 4, Charsets.US_ASCII) == "WAVE" -> "wav"
                    m4 == "DSD " -> "dsf"
                    m4 == "FRM8" && n >= 16 && String(h, 12, 4, Charsets.US_ASCII) == "DSD " -> "dff"
                    else -> null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun open(context: Context, item: MediaItem): AudioSampleSource {
        val uri = Uri.parse(item.uri)
        if (kindOf(context, item) != null) {
            return AudioSampleSource.openBuiltIn(context, uri, item.name)
        }
        // 压缩格式（FLAC/ALAC/MP3/AAC/OGG/Opus…）走 MediaCodec 原生采样率零重采样解码
        return MediaCodecPcmSource.openIfSupported(context, uri, item.name)
            ?: throw UsbFormatUnsupportedException(item.ext.ifBlank { "unknown" })
    }
}
