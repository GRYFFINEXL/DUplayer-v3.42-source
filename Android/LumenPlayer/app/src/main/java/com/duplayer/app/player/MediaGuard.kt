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
                ex2.setDataSource(context, uri, null)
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
            ERR_CORRUPT_AUDIO
        } finally {
            runCatching { extractor?.release() }
            runCatching { afd.close() }
        }
    }
}
