package com.duplayer.app.data

import com.duplayer.app.ui.I18n
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * 当前视频 → 音频文件（MP3）。
 * 1) 音轨本身是 MP3：无损直接抽取，秒级完成；
 * 2) 其他编码（AAC/AC3/…）：LibVLC 内置 ffmpeg + libmp3lame 转码为 192kbps MP3；
 * 3) 极端情况回退为无损 M4A，保证功能始终可用。
 * 产物写入系统「音乐 / DuPlayer」目录，可被其他播放器直接看到。
 */
object MediaExporter {

    data class Result(
        val ok: Boolean,
        val fileName: String = "",
        val detail: String = ""
    )

    suspend fun export(context: Context, item: MediaItem): Result = withContext(Dispatchers.IO) {
        val base = item.name.substringBeforeLast('.').ifEmpty { "DuPlayer" }
            .replace(Regex("[/\\\\:*?\"<>|]"), "_")
        val stamp = System.currentTimeMillis()
        val tmp = File(context.cacheDir, "duex_$stamp.tmp")
        try {
            // 1) 无损直抽 MP3
            val raw = extractRawAudio(context, item, tmp, wantMp3 = true)
            if (raw) {
                val name = "$base.mp3"
                return@withContext if (saveToMusic(context, tmp, name, "audio/mpeg"))
                    Result(true, name, I18n.l("无损直抽原音轨")) else Result(false, detail = I18n.l("写入音乐目录失败"))
            }
            tmp.delete()

            // 2) LibVLC 转码 MP3
            val vlcTmp = File(context.cacheDir, "duex_$stamp.mp3")
            val ok = transcodeToMp3(context, item, vlcTmp)
            if (ok && vlcTmp.length() > 2048) {
                val name = "$base.mp3"
                return@withContext if (saveToMusic(context, vlcTmp, name, "audio/mpeg"))
                    Result(true, name, "192 kb/s MP3") else Result(false, detail = I18n.l("写入音乐目录失败"))
            }
            vlcTmp.delete()

            // 3) 回退：无损 M4A
            val m4aTmp = File(context.cacheDir, "duex_$stamp.m4a")
            if (extractToM4a(context, item, m4aTmp) && m4aTmp.length() > 2048) {
                val name = "$base.m4a"
                return@withContext if (saveToMusic(context, m4aTmp, name, "audio/mp4"))
                    Result(true, name, I18n.l("原编码无损封装 M4A")) else Result(false, detail = I18n.l("写入音乐目录失败"))
            }
            Result(false, detail = I18n.l("无法提取音轨"))
        } catch (e: Throwable) {
            Result(false, detail = e.message ?: I18n.l("未知错误"))
        } finally {
            runCatching { tmp.delete() }
        }
    }

    // ---------- 1. 无损直抽 ----------
    private fun extractRawAudio(context: Context, item: MediaItem, out: File, wantMp3: Boolean): Boolean {
        var ex: MediaExtractor? = null
        var afd: AssetFileDescriptor? = null
        try {
            ex = MediaExtractor()
            afd = context.contentResolver.openAssetFileDescriptor(Uri.parse(item.uri), "r")
            when {
                afd != null -> ex.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                item.path.isNotEmpty() -> ex.setDataSource(item.path)
                else -> return false
            }
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue
                if (wantMp3 && mime != "audio/mpeg") return false
                ex.selectTrack(i)
                val buf = ByteBuffer.allocate(256 * 1024)
                out.outputStream().use { os ->
                    while (true) {
                        buf.clear()
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) break
                        val arr = ByteArray(n)
                        buf.position(0); buf.get(arr, 0, n)
                        os.write(arr)
                        ex.advance()
                    }
                }
                return out.length() > 2048
            }
        } catch (_: Throwable) {
        } finally {
            try { ex?.release() } catch (_: Throwable) {}
            try { afd?.close() } catch (_: Throwable) {}
        }
        return false
    }

    // ---------- 2. LibVLC 转码 ----------
    private suspend fun transcodeToMp3(context: Context, item: MediaItem, out: File): Boolean =
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            var libVLC: LibVLC? = null
            var player: MediaPlayer? = null
            var media: Media? = null
            var afd: AssetFileDescriptor? = null
            val handler = Handler(Looper.getMainLooper())
            val timeout = Runnable {
                if (done.compareAndSet(false, true)) {
                    cleanupPlayer(player, media, afd, libVLC)
                    if (cont.isActive) cont.resume(out.length() > 2048)
                }
            }

            fun finish(ok: Boolean) {
                if (!done.compareAndSet(false, true)) return
                handler.removeCallbacks(timeout)
                cleanupPlayer(player, media, afd, libVLC)
                if (cont.isActive) cont.resume(ok && out.length() > 2048)
            }

            try {
                val sout = "#transcode{vcodec=none,acodec=mp3,ab=192,channels=2," +
                    "samplerate=44100}:std{access=file,mux=raw,dst=${out.absolutePath}}"
                // 必须是可变 ArrayList：LibVLC 构造时会向该列表追加 Android 专属参数
                libVLC = LibVLC(context, ArrayList<String>().apply {
                    add("--no-video-title-show")
                    add("--no-spu")
                    add("--no-osd")
                    add("--avcodec-threads=2")
                    add("--clock-jitter=0")
                    add("--clock-synchro=0")
                })
                player = MediaPlayer(libVLC)
                try {
                    afd = context.contentResolver.openAssetFileDescriptor(Uri.parse(item.uri), "r")
                } catch (_: Throwable) {}
                media = when {
                    afd != null -> Media(libVLC, afd)
                    item.path.isNotEmpty() && File(item.path).canRead() -> Media(libVLC, item.path)
                    else -> Media(libVLC, Uri.parse(item.uri))
                }
                media.addOption(":no-video")
                media.addOption(":no-sout-video")
                media.addOption(":sout-keep")
                media.addOption(":sout=$sout")
                player.setEventListener(MediaPlayer.EventListener { ev ->
                    when (ev.type) {
                        MediaPlayer.Event.EndReached -> {
                            android.util.Log.d("DU_EXPORT", "sout EndReached size=${out.length()}")
                            finish(true)
                        }
                        MediaPlayer.Event.EncounteredError -> {
                            android.util.Log.d("DU_EXPORT", "sout EncounteredError size=${out.length()}")
                            finish(false)
                        }
                    }
                })
                player.media = media
                player.play()
                handler.postDelayed(timeout, 5 * 60 * 1000L)
            } catch (e: Throwable) {
                android.util.Log.d("DU_EXPORT", "sout exception: ${e.javaClass.name} ${e.message}", e)
                finish(false)
            }
            cont.invokeOnCancellation { finish(false) }
        }

    private fun cleanupPlayer(
        player: MediaPlayer?, media: Media?, afd: AssetFileDescriptor?, libVLC: LibVLC?
    ) {
        try { player?.stop() } catch (_: Throwable) {}
        try { player?.setEventListener(null) } catch (_: Throwable) {}
        try { player?.release() } catch (_: Throwable) {}
        try { media?.release() } catch (_: Throwable) {}
        try { afd?.close() } catch (_: Throwable) {}
        try { libVLC?.release() } catch (_: Throwable) {}
    }

    // ---------- 3. 回退：无损 M4A ----------
    private fun extractToM4a(context: Context, item: MediaItem, out: File): Boolean {
        var ex: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var afd: AssetFileDescriptor? = null
        try {
            ex = MediaExtractor()
            afd = context.contentResolver.openAssetFileDescriptor(Uri.parse(item.uri), "r")
            when {
                afd != null -> ex.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                item.path.isNotEmpty() -> ex.setDataSource(item.path)
                else -> return false
            }
            var audioIdx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/") && mime != "audio/raw") {
                    audioIdx = i; fmt = f; break
                }
            }
            if (audioIdx < 0 || fmt == null) return false
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outIdx = muxer.addTrack(fmt)
            muxer.start()
            ex.selectTrack(audioIdx)
            val info = android.media.MediaCodec.BufferInfo()
            val buf = ByteBuffer.allocate(512 * 1024)
            while (true) {
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                info.set(0, n, ex.sampleTime, ex.sampleFlags)
                muxer.writeSampleData(outIdx, buf, info)
                ex.advance()
            }
            muxer.stop()
            return out.length() > 2048
        } catch (_: Throwable) {
            return false
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { ex?.release() } catch (_: Throwable) {}
            try { afd?.close() } catch (_: Throwable) {}
        }
    }

    // ---------- 写入系统音乐库 ----------
    private fun saveToMusic(context: Context, src: File, name: String, mime: String): Boolean {
      return try {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/DuPlayer")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values) ?: return false
        val written = context.contentResolver.openOutputStream(uri)?.use { os ->
            src.inputStream().use { it.copyTo(os) }; true
        } ?: false
        if (!written) { context.contentResolver.delete(uri, null, null); return false }
        values.clear()
        values.put(MediaStore.Audio.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        true
      } catch (_: Throwable) { false }
    }
}
