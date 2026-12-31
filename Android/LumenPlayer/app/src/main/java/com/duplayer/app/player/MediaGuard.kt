package com.duplayer.app.player

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.duplayer.app.data.MediaItem
import java.io.File

/**
 * 本地音频可用性判定（v3.18 重写）。
 *
 * v3.17 的版本会 `selectTrack` + 读第一个样本，`sampleSize` 在很多正常 mp3/aac 上
 * （首帧前有 ID3 / 元数据未定位）返回 -1，于是**所有音频都被判成损坏**，
 * 表现就是「音频点不动、点进去弹文件缺失」。
 *
 * 现在只保留确定性依据，宁可放过、交给播放器自己报错：
 *   1. 文件打不开 / 长度明确为 0        → 损坏
 *   2. MediaExtractor 打不开容器        → 损坏
 *   3. 容器里连一条音轨都没有            → 损坏
 * 其余情况一律认为可播；真播不出来由播放页的错误态兜底（有返回按钮，不会再卡死）。
 *
 * 只在音频条目上调用，视频链路完全不动。
 */
object MediaGuard {

    const val ERR_CORRUPT_AUDIO = "当前音频文件缺失或已损坏，无法播放"

    private val LIBVLC_NATIVE_AUDIO_EXTS = setOf(
        "ape", "wma", "dsf", "dff", "dts", "ac3", "eac3",
        "wv", "tta", "tak", "mpc", "mka", "ra", "aif", "aiff", "alac", "opus", "ogg", "flac"
    )

    /** 返回 null 表示可以交给播放器；否则返回给用户看的原因。 */
    fun checkAudio(context: Context, item: MediaItem): String? {
        if (item.isVideo) return null

        val uri = runCatching { Uri.parse(item.uri) }.getOrNull() ?: return ERR_CORRUPT_AUDIO
        val scheme = uri.scheme ?: ""

        // 1) 长度判定：只认「明确等于 0」，未知长度不算损坏。
        val declared = when {
            scheme == "file" -> runCatching { File(uri.path ?: item.path) }.getOrNull()
                ?.let { if (it.exists()) it.length() else -1L } ?: -1L
            item.path.isNotEmpty() && File(item.path).exists() ->
                runCatching { File(item.path).length() }.getOrDefault(-1L)
            else -> -1L
        }
        if (declared == 0L) return ERR_CORRUPT_AUDIO

        // 2) 用 ContentResolver 真正打开一次：文件被删、权限丢失、下载不完整都会在这里暴露。
        val afd = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r") }
            .getOrNull() ?: return ERR_CORRUPT_AUDIO
        val afdLen = runCatching { afd.length }.getOrDefault(-1L)
        if (afdLen == 0L) {
            runCatching { afd.close() }
            return ERR_CORRUPT_AUDIO
        }

        // 3) LibVLC / USB 独占原生支持的无损与专业封装（APE/WMA/DSF/DFF/DTS/AC3/WV/TTA/TAK 等）
        // Android 系统 MediaExtractor 本身不支持，不能据此误判为损坏，验证文件可读且非空即可放行。
        val ext = item.ext.ifBlank { item.name.substringAfterLast('.', "") }.lowercase()
        if (ext in LIBVLC_NATIVE_AUDIO_EXTS) {
            val readable = runCatching {
                afd.createInputStream().use { it.read() >= 0 }
            }.getOrDefault(afdLen > 0L)
            runCatching { afd.close() }
            return if (readable) null else ERR_CORRUPT_AUDIO
        }

        var extractor: MediaExtractor? = null
        return try {
            val ex = MediaExtractor()
            extractor = ex
            val opened = runCatching {
                ex.setDataSource(afd.fileDescriptor, afd.startOffset, afdLen)
            }
            if (opened.isFailure) {
                // 部分 provider 的 fd 不能直接给 extractor，退回 URI 方式
                runCatching { ex.release() }
                val ex2 = MediaExtractor()
                extractor = ex2
                val openedUri = runCatching { ex2.setDataSource(context, uri, null) }
                if (openedUri.isFailure) {
                    // 文件能打开且非空，但系统 MediaExtractor 不认该封装 -> 交由 LibVLC 解码兜底
                    return if (afdLen > 0L || declared > 0L) null else ERR_CORRUPT_AUDIO
                }
            }
            val ready = extractor ?: return ERR_CORRUPT_AUDIO
            var hasAudio = false
            for (i in 0 until ready.trackCount) {
                val mime = runCatching {
                    ready.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                }.getOrNull() ?: continue
                if (mime.startsWith("audio/")) { hasAudio = true; break }
            }
            if (hasAudio) null else ERR_CORRUPT_AUDIO
        } catch (_: Throwable) {
            if (afdLen > 0L || declared > 0L) null else ERR_CORRUPT_AUDIO
        } finally {
            runCatching { extractor?.release() }
            runCatching { afd.close() }
        }
    }
}
