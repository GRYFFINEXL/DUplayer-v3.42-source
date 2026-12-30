package com.duplayer.app.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 长按菜单展示用的完整媒体属性 */
data class MediaDetails(
    val format: String = "—",
    val container: String = "—",
    val videoCodec: String = "—",
    val audioCodec: String = "—",
    val resolution: String = "—",
    val bitrate: String = "—",
    val frameRate: String = "—",
    val duration: String = "—",
    val size: String = "—",
    val path: String = "—",
    val folder: String = "—",
    val mime: String = "—",
    val audioSampleRate: String = "—",
    val audioChannels: String = "—",
    val trackCount: Int = 0,
    val rotation: String = "—",
    val subtitle: String = "—"
)

object MediaInfo {

    suspend fun read(context: Context, item: MediaItem): MediaDetails = withContext(Dispatchers.IO) {
        var d = MediaDetails(
            format = item.ext,
            container = item.ext,
            resolution = if (item.width > 0 && item.height > 0)
                "${item.width} × ${item.height} (${item.quality})" else "—",
            duration = item.durationText,
            size = item.sizeText,
            path = item.path.ifEmpty { item.uri },
            folder = item.bucket,
            mime = item.mime.ifEmpty { "—" },
            subtitle = item.subtitle.ifEmpty { "—" }
        )
        val mmr = MediaMetadataRetriever()
        var afd: android.content.res.AssetFileDescriptor? = null
        try {
            afd = context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(item.uri), "r")
            if (afd != null) mmr.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            else if (item.path.isNotEmpty()) mmr.setDataSource(item.path)
            else mmr.setDataSource(context, android.net.Uri.parse(item.uri))

            fun meta(key: Int): String? = try { mmr.extractMetadata(key) } catch (_: Throwable) { null }

            val dur = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (dur != null && dur > 0) d = d.copy(duration = formatDuration(dur))
            val w = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: item.width
            val h = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: item.height
            if (w > 0 && h > 0) {
                val q = when { h >= 4320 -> "8K" ; h >= 2160 -> "4K" ; h >= 1440 -> "2K"
                    h >= 1080 -> "1080P" ; h >= 720 -> "720P" ; else -> "${h}P" }
                d = d.copy(resolution = "$w × $h ($q)")
            }
            val br = meta(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val computed = if (item.size > 0 && (dur ?: item.duration) > 0)
                item.size * 8 / ((dur ?: item.duration) / 1000L) else 0L
            val bitrateBps = if (br > 0) br else computed
            if (bitrateBps > 0) d = d.copy(bitrate = "${bitrateBps / 1000} kb/s (${formatSize(bitrateBps / 8)}/s)")
            if (Build.VERSION.SDK_INT >= 30) {
                meta(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()?.let {
                    if (it > 0) d = d.copy(frameRate = "%.2f fps".format(it))
                }
                meta(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull()?.let {
                    if (it > 0) d = d.copy(audioSampleRate = "$it Hz")
                }
            }
            meta(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.let {
                if (it.isNotEmpty()) d = d.copy(mime = it)
            }
            meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.let {
                d = d.copy(rotation = "$it°")
            }
        } catch (_: Throwable) {
        } finally {
            try { mmr.release() } catch (_: Throwable) {}
            try { afd?.close() } catch (_: Throwable) {}
        }

        // MediaExtractor 读取真实轨道编码信息
        var ex: MediaExtractor? = null
        var exAfd: android.content.res.AssetFileDescriptor? = null
        try {
            ex = MediaExtractor()
            exAfd = context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(item.uri), "r")
            if (exAfd != null) ex.setDataSource(exAfd.fileDescriptor, exAfd.startOffset, exAfd.length)
            else if (item.path.isNotEmpty()) ex.setDataSource(item.path)
            else {
                context.contentResolver.openFileDescriptor(android.net.Uri.parse(item.uri), "r")?.use {
                    ex.setDataSource(it.fileDescriptor)
                }
            }
            var vCodec = ""
            var aCodec = ""
            var aRate = ""
            var aCh = ""
            var fps = ""
            val n = ex.trackCount
            for (i in 0 until n) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                when {
                    mime.startsWith("video/") -> {
                        vCodec = mime.removePrefix("video/").uppercase()
                        if (Build.VERSION.SDK_INT >= 23 && f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            val r = f.getInteger(MediaFormat.KEY_FRAME_RATE)
                            if (r > 0 && d.frameRate == "—") fps = "$r fps"
                        }
                    }
                    mime.startsWith("audio/") -> {
                        aCodec = mime.removePrefix("audio/").uppercase()
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                            aRate = "${f.getInteger(MediaFormat.KEY_SAMPLE_RATE)} Hz"
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                            aCh = "${f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} ch"
                        if (f.containsKey(MediaFormat.KEY_BIT_RATE) && d.bitrate == "—") {
                            val b = f.getInteger(MediaFormat.KEY_BIT_RATE)
                            if (b > 0) d = d.copy(bitrate = "${b / 1000} kb/s")
                        }
                    }
                }
            }
            d = d.copy(
                videoCodec = vCodec.ifEmpty { "—" },
                audioCodec = aCodec.ifEmpty { "—" },
                trackCount = n,
                frameRate = if (d.frameRate != "—") d.frameRate else fps.ifEmpty { "—" },
                audioSampleRate = if (d.audioSampleRate != "—") d.audioSampleRate else aRate.ifEmpty { "—" },
                audioChannels = if (d.audioChannels != "—") d.audioChannels else aCh.ifEmpty { "—" }
            )
        } catch (_: Throwable) {
        } finally {
            try { ex?.release() } catch (_: Throwable) {}
            try { exAfd?.close() } catch (_: Throwable) {}
        }
        d
    }
}
