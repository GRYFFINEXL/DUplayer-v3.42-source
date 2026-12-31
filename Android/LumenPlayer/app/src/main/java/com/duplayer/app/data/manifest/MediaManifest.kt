package com.duplayer.app.data.manifest

/**
 * v3.34 统一媒体清单（Unified Media Manifest）。
 *
 * 这是「收集全部来源 → 合并去重 → 探测校验 → 统一排序」架构的唯一数据契约：
 * yt-dlp、平台补全解析器、通用网页解析器都只产出 [CollectedItem]，由 ManifestCompiler
 * 编译成一份 MediaManifest，再交给 LumenServer / 前端播放层。
 *
 * 本包为纯 JVM 实现（不 import android.*），可在标准 JVM 上用真实 yt-dlp JSON 做端到端测试；
 * Android 侧只负责注入网络探测与 yt-dlp 运行时适配器。
 */
enum class ManifestKind { VIDEO, GALLERY, MIXED }

enum class GalleryItemType { IMAGE, VIDEO, LIVE_PHOTO, ANIMATED_IMAGE }

/** 播放兼容性分层：排序与故障切换都按此顺序降级。 */
enum class CompatibilityTier(val rank: Int) {
    /** 单文件 H.264/AAC MP4，WebView 与 Media3 均可直接播。 */
    NATIVE_MP4_H264_AAC(0),
    /** 已探测通过、但需要单一播放器处理（HLS / WebM / DASH，交给 Media3/MSE）。 */
    SINGLE_PLAYER_STREAM(1),
    /** 探测通过但容器/编码未知，保留为可选项。 */
    PROBED_UNKNOWN(2),
    /** 视频流 + 分离音轨，必须由单一播放器合并，禁止 <audio> 手工同步。 */
    SEPARATE_AUDIO(3),
    /** 未探测（离线编译 / 测试），按元数据可信度参与排序。 */
    UNPROBED(4),
    /** 探测判定为无效候选（HTML / JSON / 403 / 空响应），不进入可选列表。 */
    INVALID(9)
}

data class ProbeResult(
    val status: Int,
    val finalUrl: String,
    val contentType: String?,
    val contentLength: Long?,
    val acceptRanges: Boolean,
    val headerKind: HeaderKind,
    val redirectCount: Int,
    val elapsedMs: Long,
    val reason: String = ""
) {
    val valid: Boolean get() = status in 200..399 && HeaderClassifier.isPlayable(headerKind)
}

enum class HeaderKind { MP4, HLS, WEBM, MPEG_TS, MPD, IMAGE, AUDIO, HTML, JSON, EMPTY, FORBIDDEN, UNKNOWN, INVALID }

/**
 * 视频候选：真实地址、请求头、像素/帧率/码率/编码/容器、是否需要分离音轨、兼容层级。
 * 不携带任何「画质标签」字符串——标签由统一排序后按真实参数生成，禁止硬编码「高清 · 无水印」。
 */
data class VideoCandidate(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val vcodec: String? = null,
    val acodec: String? = null,
    val bitrateKbps: Int? = null,
    val container: String? = null,
    val requiresSeparateAudio: Boolean = false,
    val audioUrl: String? = null,
    val audioHeaders: Map<String, String> = emptyMap(),
    val audioMime: String? = null,
    val compatibility: CompatibilityTier = CompatibilityTier.UNPROBED,
    val sourceExtractors: Set<String> = emptySet(),
    val backups: List<String> = emptyList(),
    val formatId: String? = null,
    val sizeBytes: Long? = null,
    val mime: String? = null,
    val probe: ProbeResult? = null,
    val isHls: Boolean = false
) {
    /** 真实像素分辨率（短边用于竖屏视频的档位判定，长边用于同档位细分）。 */
    val shortSide: Int get() {
        val w = width ?: 0; val h = height ?: 0
        return if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
    }
    val longSide: Int get() = maxOf(width ?: 0, height ?: 0)
    val pixelCount: Long get() = (width ?: 0).toLong() * (height ?: 0).toLong()

    /** 显示的档位名称，只由真实分辨率推导。 */
    val tierLabel: String get() = when {
        shortSide >= 4320 -> "8K"
        shortSide >= 2160 -> "4K"
        shortSide >= 1440 -> "2K"
        shortSide >= 1080 -> "1080P"
        shortSide >= 720 -> "720P"
        shortSide >= 480 -> "480P"
        shortSide >= 360 -> "360P"
        shortSide > 0 -> "${shortSide}P"
        else -> "自动"
    }

    /** 画质条目里展示的编码/帧率/体积摘要；不含任何未经验证的营销标签。 */
    fun describe(): String = buildString {
        append(if (width != null && height != null) "${width}×${height}" else tierLabel)
        if (fps != null && fps >= 1) append(" · ").append("%.0f".format(fps)).append("fps")
        val codec = codecLabel()
        if (codec.isNotEmpty()) append(" · ").append(codec)
        if (container != null) append(" · ").append(container.uppercase())
        if (bitrateKbps != null && bitrateKbps > 0) append(" · ").append(bitrateKbps / 1000.0).append(" Mbps")
    }

    fun codecLabel(): String {
        val v = vcodec.orEmpty().lowercase()
        val a = acodec.orEmpty().lowercase()
        val vc = when {
            v.contains("avc") || v.contains("h264") || v.contains("264") -> "H.264"
            v.contains("hev") || v.contains("h265") || v.contains("265") -> "H.265"
            v.contains("vp9") -> "VP9"
            v.contains("av01") || v.contains("av1") -> "AV1"
            v.isNotBlank() && v != "none" -> v.uppercase()
            else -> ""
        }
        val ac = when {
            a.contains("mp4a") || a.contains("aac") -> "AAC"
            a.contains("opus") -> "Opus"
            a.isNotBlank() && a != "none" -> a.uppercase()
            else -> ""
        }
        return listOf(vc, ac).filter { it.isNotEmpty() }.joinToString("/")
    }

    fun estimatedSizeBytes(durationSec: Double?): Long? {
        sizeBytes?.let { return it }
        val br = bitrateKbps ?: return null
        val d = durationSec ?: return null
        if (br <= 0 || d <= 0) return null
        return (br * 1000.0 / 8.0 * d).toLong()
    }
}

/** 轮播条目：序号、类型、静图、动图/实况视频、像素尺寸与描述。 */
data class GalleryItem(
    val order: Int,
    val type: GalleryItemType,
    val stillUrl: String? = null,
    val motionUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val motionHeaders: Map<String, String> = emptyMap(),
    val width: Int? = null,
    val height: Int? = null,
    val description: String? = null,
    val sourceExtractors: Set<String> = emptySet(),
    val video: VideoCandidate? = null,
    val mime: String? = null
) {
    /** 实况照片必须同时具备静图与动态视频；只有动态内容时降级为动图/视频。 */
    fun normalized(): GalleryItem = when (type) {
        GalleryItemType.LIVE_PHOTO -> if (stillUrl == null || motionUrl == null) {
            if (stillUrl == null && motionUrl != null) copy(type = GalleryItemType.VIDEO)
            else copy(type = GalleryItemType.IMAGE)
        } else this
        else -> this
    }
}

/** 一站一阶段的可追溯诊断记录，用于「记录实际使用的解析器 / 代理路径 / 日志证据」。 */
data class DiagnosticStage(
    val name: String,
    val ok: Boolean,
    val detail: String = "",
    val elapsedMs: Long = 0,
    val resolver: String = ""
)

data class Diagnostics(
    val stages: List<DiagnosticStage> = emptyList(),
    val resolverUsed: String = "",
    val proxyPath: String = "",
    val ytDlpVersion: String = "",
    val maxResolution: String = "",
    val playbackResolution: String = "",
    val notes: List<String> = emptyList()
) {
    fun withStage(s: DiagnosticStage) = copy(stages = stages + s)
    fun note(s: String) = copy(notes = notes + s)
}

/** 收集阶段的一个原始条目（保持 yt-dlp entries 的原始顺序）。 */
data class CollectedItem(
    val order: Int,
    val extractor: String,
    val videos: List<VideoCandidate> = emptyList(),
    val gallery: GalleryItem? = null,
    val title: String? = null,
    val author: String? = null,
    val coverUrl: String? = null,
    val durationSec: Double? = null,
    val itemId: String? = null
)

/** 一次采集（可来自 yt-dlp、平台补全或通用解析器）。 */
data class CollectedSources(
    val extractor: String,
    val items: List<CollectedItem>,
    val title: String = "",
    val author: String = "",
    val coverUrl: String? = null,
    val durationSec: Double? = null,
    val refused: String? = null,
    val rawEntryCount: Int = 0
)
