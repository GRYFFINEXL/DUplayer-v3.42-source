package com.duplayer.app.player

import com.duplayer.app.ui.I18n
import android.content.Context
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.duplayer.app.data.MediaItem
import java.io.File

/**
 * 解码方式自动判定（v3.13 重写为「硬件能力探测」）。
 *
 * 旧版按「体积 / 码率」猜（≥4GB 或 >30Mbps 一律软解），结果把 200Mb/s 的 4K60 母带
 * 直接推去软解 —— 那在任何手机上都跑不满 60fps，表现就是「完全播不动」。
 * MX / XPlayer 这类播放器之所以能播，是因为它们**从不因为文件大就降级**，直接上硬解。
 *
 * 现行策略：
 * - 视频：用 MediaCodecList 查「该 mime + 分辨率」是否有硬解器支持，支持就硬解；
 *   注意**不拿 bitrateRange / 帧率上限当门槛** —— 框架给的上限是按 level 推算的保守值，
 *   经常远低于芯片真实能力（实测 4K60 200Mb/s 的片子硬解能跑，但框架报 120Mb/s 上限；
 *   v3.28 起帧率上限同理：4K60 HEVC 是 Level 5.1，只声明到 5.0 的解码器会报 4K≤30fps）。
 * - 音频：冷门编码（Opus/Vorbis/WMA/APE/DTS…）继续软解，音频软解开销可忽略。
 * - 硬解失败 / 黑屏交给播放期自愈链路（handleError → 软解重试、softRepair → 降级）。
 *
 * 探测只读容器头（MediaExtractor），结果按 uri 缓存，同一条目只读一次（通常 <15ms）。
 */
object CodecProbe {

    /** mime → 展示名。key 全部小写，比较前统一 lowercase。 */
    private val NAMES = mapOf(
        "video/x-vnd.on2.vp9" to "VP9",
        "video/x-vnd.on2.vp8" to "VP8",
        "video/av01" to "AV1",
        "video/mp4v-es" to "MPEG-4",
        "video/x-vnd.on2.theora" to "Theora",
        "video/x-ms-wmv" to "VC-1",
        "video/vc1" to "VC-1",
        "video/hevc" to "HEVC",
        "video/dolby-vision" to "Dolby Vision",
        "video/avc" to "H.264",
        "video/3gpp" to "H.263",
        "audio/vorbis" to "Vorbis",
        "audio/x-vorbis" to "Vorbis",
        "audio/opus" to "Opus",
        "audio/ogg" to "OGG",
        "audio/x-ms-wma" to "WMA",
        "audio/x-ape" to "APE",
        "audio/ape" to "APE",
        "audio/vnd.dts" to "DTS",
        "audio/x-dts" to "DTS",
        "audio/ac3" to "AC3",
        "audio/eac3" to "EAC3",
        "audio/true-hd" to "TrueHD",
        "audio/wavpack" to "WavPack",
        "audio/x-tta" to "TTA",
        "audio/flac" to "FLAC",
        "audio/alac" to "ALAC",
        "audio/mpeg" to "MP3",
        "audio/mp4a-latm" to "AAC"
    )

    /** 硬解在这些编码上不可靠：命中就直接软解。 */
    private val RISKY_VIDEO = setOf(
        "video/x-vnd.on2.vp9", "video/x-vnd.on2.vp8", "video/av01",
        "video/mp4v-es", "video/x-vnd.on2.theora", "video/x-ms-wmv", "video/vc1"
    )
    private val RISKY_AUDIO = setOf(
        "audio/vorbis", "audio/x-vorbis", "audio/opus", "audio/ogg",
        "audio/x-ms-wma", "audio/x-ape", "audio/ape", "audio/vnd.dts",
        "audio/x-dts", "audio/ac3", "audio/eac3", "audio/true-hd",
        "audio/wavpack", "audio/x-tta", "audio/flac", "audio/alac"
    )

    /** 框架读不到头时按扩展名兜底：只列「装的基本都是冷门编码」的容器。 */
    private val RISKY_VIDEO_EXT = setOf("webm", "ogv", "wmv", "asf", "vc1", "rm", "rmvb", "flv", "f4v", "3gp")
    private val RISKY_AUDIO_EXT = setOf("ogg", "oga", "opus", "spx", "weba", "wma", "ape", "dts", "ac3", "eac3", "wv", "tta", "flac", "alac", "mka")

    data class Info(
        val videoCodec: String? = null,
        val audioCodec: String? = null,
        val risky: Boolean = false,
        val reason: String = ""
    )

    private val cache = HashMap<String, Info>()
    private val lock = Any()

    /** 该条目是否必须走软解（结果带缓存，一次播放生命周期内不重复探测）。 */
    fun needsSoftware(ctx: Context, item: MediaItem): Boolean = info(ctx, item).risky

    /** 展示用：命中时返回编码名（如 "VP9" / "OGG"），未命中返回 null。 */
    fun riskyCodecName(ctx: Context, item: MediaItem): String? =
        info(ctx, item).takeIf { it.risky }?.reason

    /** 诊断开关：交付前置 false（release 不留日志）。 */
    private const val LOG = false


    fun info(ctx: Context, item: MediaItem): Info {
        val key = item.uri.ifEmpty { item.path }
        synchronized(lock) { cache[key]?.let { return it } }
        val fresh = runCatching { probe(ctx, item) }.getOrDefault(Info())
        if (LOG) android.util.Log.d(
            "DUCODEC",
            "probe ${item.name} video=${fresh.videoCodec} audio=${fresh.audioCodec} risky=${fresh.risky} reason=${fresh.reason} size=${item.size} dur=${item.duration}"
        )
        synchronized(lock) {
            if (cache.size > 256) cache.clear()
            cache[key] = fresh
        }
        return fresh
    }

    private fun probe(ctx: Context, item: MediaItem): Info {
        val r = readTracks(ctx, item)
        var vName: String? = null
        var aName: String? = null
        var vMime: String? = null
        var aMime: String? = null
        for (m in r.mimes) {
            val n = NAMES[m]
            if (m.startsWith("video/")) { if (vMime == null) { vMime = m; vName = n } }
            else if (m.startsWith("audio/")) { if (aMime == null) { aMime = m; aName = n } }
        }
        if (item.isVideo) {
            val w = if (r.videoWidth > 0) r.videoWidth else item.width
            val h = if (r.videoHeight > 0) r.videoHeight else item.height
            if (vMime == null) return Info(vName, aName, false, "")
            // v3.28：杜比视界轨（dvh1 / dvhe → video/dolby-vision）没有 DV 解码器的机器上，
            // 其 HEVC 基础层仍可硬解（iPhone 的 Profile 8.x 与 HDR10 / HLG 兼容）。
            // 只按 DV mime 查会被误判成「硬解不支持」→ 4K60 被推去 ffmpeg 软解。
            val ok = canHardwareDecode(vMime, w, h) ||
                (vMime == "video/dolby-vision" && canHardwareDecode("video/hevc", w, h))
            return if (ok) Info(vName, aName, false, vName ?: "")
            else Info(vName, aName, true, "${vName ?: I18n.l("该编码", "This codec")} " + I18n.l("硬解不支持", "hardware decode not supported"))
        }
        val audioRisky = aMime != null && aMime in RISKY_AUDIO
        return if (audioRisky) Info(vName, aName, true, aName ?: I18n.l("冷门音频编码"))
        else Info(vName, aName, false, aName ?: "")
    }

    /**
     * 这台机器的硬解器能不能解这个「编码 + 分辨率 + 帧率」。
     *
     * 刻意**不判码率**：`VideoCapabilities.bitrateRange.upper` 是框架按 level 推的保守值，
     * 4K 常见只报 100~120Mb/s，而实际芯片能跑到 200Mb/s+（MX 能播、我们一刀切成软解就是栽在这）。
     * 真解不动由运行期自愈兜底，比开机就降级正确。
     */
    private fun canHardwareDecode(mime: String, w: Int, h: Int): Boolean {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (ci in list.codecInfos) {
                if (ci.isEncoder) continue
                if (!ci.supportedTypes.any { it.equals(mime, true) }) continue
                if (!ci.isHardwareAccelerated) continue
                val vc = runCatching {
                    ci.getCapabilitiesForType(mime).videoCapabilities
                }.getOrNull() ?: continue
                if (w > 0 && h > 0) {
                    // 向きに依存させない：MediaStore の WIDTH/HEIGHT は竖拍（rotation=90）だと
                    // 入れ替わって返ることがあり、解码器のサイズ範囲が非対称（宽 4096 / 高 2304）だと
                    // 2160×3840 を誤って「不支持」にしてしまう。
                    val sizeOk = runCatching {
                        vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w)
                    }.getOrDefault(false)
                    if (!sizeOk) continue
                }
                // v3.28：不再拿「帧率上限」当门槛。getSupportedFrameRatesFor 与 bitrateRange 同源，
                // 都是按声明的 profile level 推出来的保守值：HEVC 4K60 是 Level 5.1，只声明到 5.0
                // 的解码器会把 4K 上限报成 30fps，实际芯片却能解。这里一旦判成「不支持」，
                // libVLC 就被强制 :avcodec-hw=none，4K60 10bit 在手机 CPU 上必然跑不动。
                // 真解不动由运行期丢帧 / 自愈兜底，比开播就降级软解正确。
                return true
            }
            false
        } catch (_: Throwable) {
            // 查不到就当支持：交给运行期，比直接降级软解更合理
            true
        }
    }

    private class TrackProbe(
        val mimes: Set<String> = emptySet(),
        val videoBitRate: Long = 0L,
        val frameRate: Float = 0f,
        val videoWidth: Int = 0,
        val videoHeight: Int = 0
    )

    /**
     * 只读容器头，拿轨道 mime 与视频轨码率。任何异常都当成「读不到」，不阻塞播放。
     */
    private fun readTracks(ctx: Context, item: MediaItem): TrackProbe {
        val out = LinkedHashSet<String>()
        var videoBitRate = 0L
        var frameRate = 0f
        var videoWidth = 0
        var videoHeight = 0
        var ex: MediaExtractor? = null
        try {
            ex = MediaExtractor()
            // 本地路径优先（最快、最稳）：file:// 的 ASSET fd 常常拿不到 declaredLength，
            // 直接 setDataSource(fd,offset,len) 会抛错，白白丢掉 mime 判定。
            val localPath = item.path.ifEmpty {
                runCatching { Uri.parse(item.uri).path }.getOrNull().orEmpty()
            }
            if (localPath.isNotEmpty() && File(localPath).canRead()) {
                ex.setDataSource(localPath)
            } else {
                val afd = runCatching {
                    if (item.uri.isNotEmpty())
                        ctx.contentResolver.openAssetFileDescriptor(Uri.parse(item.uri), "r") else null
                }.getOrNull()
                when {
                    afd == null && item.uri.isNotEmpty() -> ex.setDataSource(ctx, Uri.parse(item.uri), null)
                    afd == null -> return TrackProbe(out)
                    afd.declaredLength >= 0L ->
                        ex.setDataSource(afd.fileDescriptor, afd.startOffset, afd.declaredLength)
                    else -> ex.setDataSource(afd.fileDescriptor)
                }
                runCatching { afd?.close() }
            }
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase() ?: continue
                out.add(mime)
                if (mime.startsWith("video/")) {
                    val br = runCatching { fmt.getInteger(MediaFormat.KEY_BIT_RATE).toLong() }.getOrDefault(0L)
                    if (br > videoBitRate) videoBitRate = br
                    val fr = runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrDefault(0f)
                    if (fr > frameRate) frameRate = fr
                    val w = runCatching { fmt.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                    val h = runCatching { fmt.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                    if (w > videoWidth) { videoWidth = w; videoHeight = h }
                }
            }
        } catch (_: Throwable) {
            out.clear()
        } finally {
            runCatching { ex?.release() }
        }
        return TrackProbe(out, videoBitRate, frameRate, videoWidth, videoHeight)
    }
}
