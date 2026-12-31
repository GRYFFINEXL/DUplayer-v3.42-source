package com.duplayer.app.data.manifest

import org.json.JSONArray
import org.json.JSONObject

/**
 * yt-dlp --dump-single-json（--dump-json 全量条目）的递归展开与全量收集。
 *
 * 替代旧 parseInfo 的三个致命行为：
 *  - 旧代码外层只扫 entries、遇到第一个可播条目就 break；这里递归展开所有层级；
 *  - 旧代码只在「完全没有视频」时才返回 gallery；这里按原始顺序同时保留图片与视频；
 *  - 旧代码 --no-playlist --playlist-items 1 把图文轮播截断成第一张；这里最多保留前 30 条。
 */
object YtDlpJson {
    const val MAX_ITEMS = 30
    private const val MAX_DEPTH = 8

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp", "avif", "heic", "heif", "gif", "jxl")
    private val AUDIO_EXTS = setOf("m4a", "mp3", "opus", "ogg", "aac", "flac", "wav", "weba", "wma")

    /** 拒绝把主页 / 话题页 / 大播放列表当成一条帖子。返回拒绝原因，null 表示通过。 */
    fun singlePostGuard(root: JSONObject, rawUrl: String): String? {
        val key = root.optString("extractor_key")
        val ie = root.optString("ie_key")
        val type = root.optString("_type").lowercase()
        val count = root.optInt("playlist_count", 0).coerceAtLeast(
            root.optJSONArray("entries")?.length() ?: 0
        )
        // 必须按词边界判断：「Instagram」里含 "stag"，简单的 contains("tag") 会误杀所有 IG 单帖
        fun words(s: String): Set<String> = s
            .replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_")
            .lowercase().split(Regex("[_.-]+")).filter { it.isNotEmpty() }.toSet()
        val pageWords = setOf("user", "channel", "playlist", "hashtag", "tag", "tab", "series", "feed")
        if ((words(key) + words(ie)).any { it in pageWords }) {
            return "该链接是主页/合集/话题页，不是单条内容；请粘贴单条帖子链接"
        }
        val path = runCatching { java.net.URI(rawUrl).path.orEmpty().lowercase() }
            .getOrDefault(rawUrl.lowercase())
        val isSinglePostPath = Regex("""/(video|photo|p|reel|tv|status|note|watch|clip|shorts|slideshow|item|detail)/\d+""").containsMatchIn(path) ||
            path.contains("/watch") || Regex("""/(p|reel|status|note|slideshow|tv|clip)/[\w-]+""").containsMatchIn(path)
        if (!isSinglePostPath && (path.matches(Regex("""/@[\w.\-]+/?""")) || path.contains("/hashtag/") ||
                path.contains("/tag/") || path.contains("/channel/") || path.contains("/playlist"))) {
            return "该链接指向主页或话题/合集页，不是单条内容"
        }
        if (count > MAX_ITEMS || (type == "playlist" && count > MAX_ITEMS)) {
            return "检测到 $count 条内容的合集（上限 $MAX_ITEMS），请粘贴单条帖子链接"
        }
        return null
    }

    /** 递归展开 entries（含 url_transparent / 嵌套 playlist），返回有序叶子节点。 */
    fun flatten(root: JSONObject, maxItems: Int = MAX_ITEMS, maxDepth: Int = MAX_DEPTH): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        fun walk(node: JSONObject, depth: Int) {
            if (out.size >= maxItems || depth > maxDepth) return
            val nested = node.optJSONArray("entries")
            if (nested != null) {
                for (i in 0 until nested.length()) {
                    if (out.size >= maxItems) break
                    val child = nested.optJSONObject(i) ?: continue
                    walk(child, depth + 1)
                }
                return
            }
            node.optJSONObject("entry")?.let { walk(it, depth + 1); return }
            // url_transparent：有 url 但没有 formats/entries，向下钻取一层即可
            val transparent = node.optString("_type").equals("url_transparent", true) ||
                node.optString("_type").equals("url", true)
            if (transparent && node.optJSONArray("formats") == null && out.size < maxItems) {
                out.add(node)
                return
            }
            out.add(node)
        }
        walk(root, 0)
        return out
    }

    /** 主入口：把一份 yt-dlp JSON 变成 CollectedSources（保持原始顺序）。 */
    fun collect(root: JSONObject, rawUrl: String, extractor: String = "yt-dlp"): CollectedSources {
        val refused = singlePostGuard(root, rawUrl)
        if (refused != null) return CollectedSources(extractor, emptyList(), refused = refused)
        val leaves = flatten(root)
        val effectiveExtractor = root.optString("extractor_key").ifBlank { extractor }
        val items = ArrayList<CollectedItem>()
        var order = 0
        for (leaf in leaves) {
            val expanded = expandLeaf(leaf, effectiveExtractor) { order++ }
            for (ci in expanded) {
                if (items.size >= MAX_ITEMS) break
                items.add(ci.copy(order = items.size + 1))
            }
            if (items.size >= MAX_ITEMS) break
        }
        val first = leaves.firstOrNull()
        val info = if (root.optJSONArray("entries") != null) first ?: root else root
        return CollectedSources(
            extractor = effectiveExtractor,
            items = items,
            title = root.optString("title").ifBlank { info?.optString("title").orEmpty() }.trim(),
            author = listOf("uploader", "channel", "creator", "uploader_id", "author", "user")
                .firstNotNullOfOrNull { info?.optString(it)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty(),
            coverUrl = info?.optString("thumbnail")?.takeIf { it.startsWith("http") }
                ?: bestThumbnail(info),
            durationSec = info?.optDouble("duration", 0.0)?.takeIf { it.isFinite() && it > 0 },
            rawEntryCount = leaves.size
        )
    }

    /** 单个叶子：可能是一张图、一个视频，或 Instagram sidecar / TikTok imagePost 这样的内嵌轮播。 */
    private fun expandLeaf(
        leaf: JSONObject, extractor: String, nextOrder: () -> Int
    ): List<CollectedItem> {
        // 内嵌轮播（sidecar / imagePost / images）与叶子自身 formats 必须同时收集：
        // 旧实现「有内嵌媒体就 return」会把图文混排帖子的视频整类丢掉。
        val embedded = ArrayList<Embedded>()
        embedded.addAll(embeddedMedia(leaf))
        val own = ownMedia(leaf, extractor)
        if (own.first.isNotEmpty()) embedded.add(Embedded(own.first, null,
            leaf.optString("id").takeIf(String::isNotBlank)))
        own.second.forEach { embedded.add(Embedded(emptyList(), it,
            leaf.optString("id").takeIf(String::isNotBlank))) }
        return embedded.mapIndexed { idx, m ->
            CollectedItem(
                order = nextOrder(), extractor = extractor,
                videos = m.videos, gallery = m.gallery?.copy(order = idx + 1)?.normalized(),
                itemId = m.id, durationSec = leaf.optDouble("duration", 0.0).takeIf { it.isFinite() && it > 0 }
            )
        }
    }

    /** 叶子自身的 formats / url → (视频候选, 图片条目)；音轨自动配给分离视频流。 */
    private fun ownMedia(leaf: JSONObject, extractor: String): Pair<List<VideoCandidate>, List<GalleryItem>> {
        val infoCookies = leaf.optString("cookies").trim()
        val infoHeaders = headersOf(leaf.optJSONObject("http_headers"))
        val formats = ArrayList<JSONObject>()
        leaf.optJSONArray("formats")?.let { a ->
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { formats.add(it) }
        }
        if (formats.isEmpty() && leaf.optString("url").startsWith("http")) formats.add(leaf)

        val videos = ArrayList<VideoCandidate>()
        val images = ArrayList<GalleryItem>()
        val audios = ArrayList<VideoCandidate>()
        for (f in formats) {
            if (f.opt("has_drm") == true || f.optString("has_drm").equals("true", ignoreCase = true)) continue
            val url = normalizeUrl(f.optString("url")) ?: continue
            val proto = f.optString("protocol").lowercase()
            val ext = f.optString("ext").lowercase().substringBefore('?')
            if (proto.contains("mhtml") || ext == "mhtml") continue
            val hdr = LinkedHashMap(infoHeaders).apply {
                putAll(headersOf(f.optJSONObject("http_headers")))
                val ck = f.optString("cookies").trim().ifBlank { infoCookies }
                if (ck.isNotBlank() && keys.none { it.equals("Cookie", true) }) put("Cookie", ck)
                if (keys.none { it.equals("User-Agent", true) }) put("User-Agent", MOBILE_UA)
                if (keys.none { it.equals("Accept", true) }) put("Accept", "*/*")
            }
            if (ext in IMAGE_EXTS) {
                images.add(
                    GalleryItem(
                        order = images.size + 1, type = if (ext == "gif") GalleryItemType.ANIMATED_IMAGE else GalleryItemType.IMAGE,
                        stillUrl = url, headers = hdr,
                        width = f.optInt("width", 0).takeIf { it > 0 },
                        height = f.optInt("height", 0).takeIf { it > 0 },
                        mime = imageMime(ext), description = f.optString("alt").takeIf { it.isNotBlank() },
                        sourceExtractors = setOf(extractor)
                    )
                )
                continue
            }
            val vcodec = f.optString("vcodec").lowercase()
            val acodec = f.optString("acodec").lowercase()
            val audioOnly = vcodec == "none" || (vcodec.isBlank() && ext in AUDIO_EXTS) ||
                f.optString("resolution").equals("audio only", true) ||
                f.optString("format_note").contains("audio only", true)
            val c = buildCandidate(f, url, ext, proto, vcodec, acodec, hdr, extractor)
            if (audioOnly) {
                if (acodec != "none" && !proto.contains("m3u8")) audios.add(c)
            } else videos.add(c)
        }
        if (videos.isEmpty() && images.isEmpty() && leaf.optString("url").startsWith("http")) {
            val u = normalizeUrl(leaf.optString("url"))!!
            val ext = leaf.optString("ext").lowercase()
            if (ext in IMAGE_EXTS || isImageUrl(u)) {
                images.add(GalleryItem(1, GalleryItemType.IMAGE, stillUrl = u, headers = infoHeaders,
                    mime = imageMime(ext), sourceExtractors = setOf(extractor)))
            } else {
                videos.add(buildCandidate(leaf, u, ext, "", leaf.optString("vcodec").lowercase(),
                    leaf.optString("acodec").lowercase(), infoHeaders, extractor))
            }
        }
        // v3.35：同一「分辨率 + 编码族」只保留码率最高（同码率取高帧率）的一路，
        // 避免 YouTube 137/299 等重复档位刷屏；H.264 与其他编码各自保留。
        val collapsed = LinkedHashMap<String, VideoCandidate>()
        for (v in videos) {
            val w = v.width ?: 0; val h = v.height ?: 0
            val key = if (w > 0 && h > 0) "${w}x$h|${codecFamily(v.vcodec.orEmpty())}" else "u:${v.url}"
            val old = collapsed[key]
            val better = old == null ||
                (v.bitrateKbps ?: 0) > (old.bitrateKbps ?: 0) ||
                ((v.bitrateKbps ?: 0) == (old.bitrateKbps ?: 0) && (v.fps ?: 0.0) > (old.fps ?: 0.0))
            if (better) collapsed[key] = v
        }
        val collided = collapsed.values.toList()
        val bestM4a = audios.filter { isM4a(it) }.maxByOrNull { it.bitrateKbps ?: 0 }
        val bestWebm = audios.filter { !isM4a(it) }.maxByOrNull { it.bitrateKbps ?: 0 }
        val bestAudio = bestM4a ?: bestWebm
        val paired = collided.map { v ->
            val needAudio = v.acodec == "none" || v.requiresSeparateAudio
            if (needAudio && bestAudio != null) {
                val chosen = if (v.container == "webm" && bestWebm != null) bestWebm else (bestM4a ?: bestAudio)
                val aMime = audioMimeOf(chosen)
                v.copy(
                    requiresSeparateAudio = true,
                    audioUrl = chosen.url,
                    audioHeaders = chosen.headers,
                    audioMime = aMime,
                    acodec = chosen.acodec?.takeIf { it.isNotBlank() && it != "none" } ?: v.acodec,
                    compatibility = CompatibilityTier.SEPARATE_AUDIO
                )
            } else v
        }
        // 有图有视频 → 保持 MIXED；只有一图一视频也算两个条目，绝不互相丢弃
        return paired to images
    }

    private data class Embedded(val videos: List<VideoCandidate>, val gallery: GalleryItem?, val id: String?)

    /**
     * 平台特化内嵌轮播展开：
     *  - Instagram edge_sidecar_to_children.edges[].node
     *  - TikTok imagePost.images / images（含 live photo 的 image + video）
     *  - X/Twitter 多图 + GIF + 视频混合（extended_entities.media）
     *  - 抖音图文笔记 images / image_list / carousel
     *  - 通用 yt-dlp entries 里的 image / video 项
     */
    private fun embeddedMedia(node: JSONObject): List<Embedded> {
        val out = ArrayList<Embedded>()
        fun addImage(u: String?, motion: String?, w: Int?, h: Int?, desc: String?, id: String?) {
            val still = u?.let(::normalizeUrl)
            val mv = motion?.let(::normalizeUrl)
            if (still == null && mv == null) return
            // 实况照片必须同时有静图与动态视频；只有动态内容时按视频/动图处理，绝不冒充 LIVE_PHOTO
            val type = when {
                still != null && mv != null -> GalleryItemType.LIVE_PHOTO
                still == null -> GalleryItemType.VIDEO
                isGif(still) -> GalleryItemType.ANIMATED_IMAGE
                else -> GalleryItemType.IMAGE
            }
            val motionVideo = if (type == GalleryItemType.VIDEO && mv != null) listOf(
                VideoCandidate(url = mv, container = "mp4", mime = "video/mp4",
                    compatibility = CompatibilityTier.UNPROBED)
            ) else emptyList()
            out.add(Embedded(motionVideo, GalleryItem(out.size + 1, type, stillUrl = still, motionUrl = mv,
                width = w, height = h, description = desc,
                mime = still?.let(::imageMimeFromUrl) ?: "video/mp4"), id))
        }
        fun addVideo(u: String?, still: String?, id: String?) {
            val url = u?.let(::normalizeUrl) ?: return
            val c = VideoCandidate(url = url, container = "mp4", vcodec = "unknown", acodec = "unknown",
                compatibility = CompatibilityTier.UNPROBED, mime = "video/mp4", sourceExtractors = setOf("platform"))
            // 轮播里的视频：静图作封面，motion 为可播视频；UI 点击播放、离开页释放资源
            out.add(Embedded(listOf(c), GalleryItem(out.size + 1, GalleryItemType.VIDEO,
                stillUrl = still, motionUrl = url, mime = "image/jpeg"), id))
        }

        // Instagram sidecar
        node.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")?.let { edges ->
            for (i in 0 until edges.length()) {
                val n = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
                val still = n.optString("display_url").takeIf { it.isNotBlank() }
                    ?: n.optJSONArray("display_resources")?.optJSONObject(
                        (n.optJSONArray("display_resources")?.length() ?: 1) - 1)?.optString("src")
                val mv = n.optString("video_url").takeIf { it.isNotBlank() }
                if (still != null || mv != null) {
                    if (mv != null && !n.optBoolean("is_video", false)) addImage(still, mv, null, null, null, n.optString("id"))
                    else if (mv != null) addVideo(mv, still, n.optString("id"))
                    else addImage(still, null, n.optJSONObject("dimensions")?.optInt("width"),
                        n.optJSONObject("dimensions")?.optInt("height"), null, n.optString("id"))
                }
            }
        }
        // TikTok imagePost / Douyin 图文 / 通用 images
        val imageArrays = listOf(
            node.optJSONObject("imagePost")?.optJSONArray("images"),
            node.optJSONArray("images"), node.optJSONArray("image_list"),
            node.optJSONArray("imageList"), node.optJSONArray("carousel_media"),
            node.optJSONObject("image_post")?.optJSONArray("images")
        )
        for (arr in imageArrays) {
            if (arr == null || arr.length() == 0) continue
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i)
                val still = when {
                    e == null -> arr.optString(i).takeIf { it.startsWith("http") }
                    else -> listOf("url", "display_image", "image_url", "src", "url_list")
                        .firstNotNullOfOrNull { k -> e.optString(k).takeIf { it.startsWith("http") } }
                        ?: e.optJSONArray("url_list")?.optString(0)?.takeIf { it.startsWith("http") }
                        ?: e.optJSONObject("image")?.optJSONArray("url_list")?.optString(0)
                }
                val mv = e?.let {
                    listOf("video_url", "motion_url", "live_photo_url").firstNotNullOfOrNull { k ->
                        it.optString(k).takeIf { it.startsWith("http") }
                    } ?: it.optJSONObject("video")?.optJSONArray("url_list")?.optString(0)
                }
                val w = e?.optJSONObject("image")?.optInt("width")?.takeIf { it > 0 } ?: e?.optInt("width")?.takeIf { it > 0 }
                val h = e?.optJSONObject("image")?.optInt("height")?.takeIf { it > 0 } ?: e?.optInt("height")?.takeIf { it > 0 }
                addImage(still, mv, w, h, e?.optString("description"), e?.optString("id"))
            }
        }
        // X / Twitter extended_entities.media（多图 / GIF / 视频混合）
        val media = node.optJSONObject("extended_entities")?.optJSONArray("media")
            ?: node.optJSONArray("media")
            ?: node.optJSONObject("entities")?.optJSONArray("media")
        if (media != null && media.length() > 0) {
            for (i in 0 until media.length()) {
                val m = media.optJSONObject(i) ?: continue
                val type = m.optString("type").lowercase()
                val still = m.optString("media_url_https").takeIf { it.startsWith("http") }
                val variants = m.optJSONObject("video_info")?.optJSONArray("variants")
                val bestVideo = variants?.let { v ->
                    var best: String? = null; var bestBr = -1
                    for (j in 0 until v.length()) {
                        val e = v.optJSONObject(j) ?: continue
                        if (!e.optString("content_type").startsWith("video/")) continue
                        val br = e.optInt("bitrate", 0)
                        if (br > bestBr) { bestBr = br; best = e.optString("url") }
                    }
                    best
                }
                when {
                    type == "photo" -> addImage(still, null, m.optJSONObject("sizes")?.optJSONObject("large")?.optInt("w"),
                        m.optJSONObject("sizes")?.optJSONObject("large")?.optInt("h"), m.optString("ext_alt_text"), m.optString("id_str"))
                    type == "animated_gif" || type == "video" -> addVideo(bestVideo, still, m.optString("id_str"))
                }
            }
        }
        return out
    }

    private fun codecFamily(vcodec: String): String {
        val v = vcodec.lowercase()
        return when {
            v.contains("avc") || v.contains("264") -> "avc"
            v.contains("hev") || v.contains("hvc") || v.contains("265") -> "hevc"
            v.contains("av01") || v.contains("av1") -> "av1"
            v.contains("vp9") -> "vp9"
            v.contains("vp8") -> "vp8"
            else -> v.substringBefore('.').ifBlank { "unknown" }
        }
    }

    private fun buildCandidate(
        f: JSONObject, url: String, ext: String, proto: String,
        vcodec: String, acodec: String, headers: Map<String, String>, extractor: String
    ): VideoCandidate {
        val dims = dimensions(f)
        val isHls = proto.contains("m3u8") || ext == "m3u8" || url.contains(".m3u8", true)
        val isDash = url.substringBefore('?').endsWith(".mpd", true) || ext == "mpd"
        val tbr = listOf("tbr", "bitrate", "vbr").firstNotNullOfOrNull { k ->
            val v = f.optDouble(k, Double.NaN)
            if (v.isFinite() && v > 0) (if (k == "bitrate" && v > 100_000) v / 1000.0 else v).toInt() else null
        }
        val size = listOf("filesize", "filesize_approx").firstNotNullOfOrNull { k -> f.optLong(k, 0L).takeIf { it > 0 } }
        val container = when {
            isHls -> "hls"
            isDash -> "mpd"
            ext in setOf("mp4", "m4v") -> "mp4"
            ext.isNotBlank() -> ext
            else -> "mp4"
        }
        return VideoCandidate(
            url = url, headers = headers,
            width = dims.first.takeIf { it > 0 }, height = dims.second.takeIf { it > 0 },
            fps = f.optDouble("fps", 0.0).takeIf { it.isFinite() && it > 0 },
            vcodec = vcodec.takeIf { it.isNotBlank() }, acodec = acodec.takeIf { it.isNotBlank() },
            bitrateKbps = tbr, container = container,
            requiresSeparateAudio = acodec == "none" && vcodec != "none",
            compatibility = if (acodec == "none" && vcodec != "none") CompatibilityTier.SEPARATE_AUDIO else CompatibilityTier.UNPROBED,
            sourceExtractors = setOf(extractor), formatId = f.optString("format_id").takeIf { it.isNotBlank() },
            sizeBytes = size, mime = mimeOf(container, isHls, isDash), isHls = isHls
        )
    }

    private fun isM4a(c: VideoCandidate): Boolean {
        val a = c.acodec.orEmpty().lowercase(); val e = c.container.orEmpty()
        return e == "m4a" || e == "mp4" || a.contains("mp4a") || a.contains("aac")
    }

    private fun audioMimeOf(c: VideoCandidate): String {
        val a = c.acodec.orEmpty().lowercase()
        val e = c.container.orEmpty().lowercase()
        return when {
            e == "webm" || e == "weba" || a.contains("opus") || a.contains("vorbis") -> "audio/webm"
            e == "mp3" || a.contains("mp3") -> "audio/mpeg"
            e == "ogg" -> "audio/ogg"
            e == "flac" || a.contains("flac") -> "audio/flac"
            else -> "audio/mp4"
        }
    }

    private fun dimensions(f: JSONObject): Pair<Int, Int> {
        var w = f.optInt("width", 0); var h = f.optInt("height", 0)
        if (w <= 0 || h <= 0) {
            Regex("""(\d{2,5})\s*[xX]\s*(\d{2,5})""").find(f.optString("resolution"))?.let {
                if (w <= 0) w = it.groupValues[1].toIntOrNull() ?: 0
                if (h <= 0) h = it.groupValues[2].toIntOrNull() ?: 0
            }
        }
        return w to h
    }

    fun headersOf(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.isBlank() || k.equals("Content-Length", true) || k.equals("Host", true)) continue
            obj.optString(k).takeIf { it.isNotBlank() }?.let { out[k] = it }
        }
        return out
    }

    fun normalizeUrl(u: String): String? {
        val raw = u.trim()
        if (raw.isEmpty()) return null
        val abs = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            else -> return null
        }
        return abs.replace("\\u0026", "&").replace("&amp;", "&")
    }

    private fun isGif(u: String) = u.lowercase().substringBefore('?').endsWith(".gif") ||
        u.lowercase().contains("animated_gif") || u.lowercase().contains(".gif?")

    private fun isImageUrl(u: String): Boolean {
        val p = u.lowercase().substringBefore('?')
        return IMAGE_EXTS.any { p.endsWith(".$it") } || p.contains(".jpeg") || p.contains(".jpg")
    }

    private fun imageMime(ext: String): String = when (ext.lowercase()) {
        "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "avif" -> "image/avif"; "heic", "heif" -> "image/heic"
        else -> "image/jpeg"
    }

    private fun imageMimeFromUrl(u: String): String = IMAGE_EXTS.firstOrNull {
        u.lowercase().substringBefore('?').endsWith(".$it")
    }?.let(::imageMime) ?: "image/jpeg"

    private fun mimeOf(container: String, hls: Boolean, dash: Boolean): String = when {
        hls -> "application/vnd.apple.mpegurl"
        dash -> "application/dash+xml"
        else -> when (container) {
            "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"; "flv" -> "video/x-flv"; "ts" -> "video/mp2t"
            else -> "video/$container"
        }
    }

    private fun bestThumbnail(info: JSONObject?): String? {
        val arr = info?.optJSONArray("thumbnails") ?: return null
        var best: String? = null; var bestW = -1
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = t.optString("url")
            if (u.startsWith("http") && t.optInt("width", 0) >= bestW) { bestW = t.optInt("width", 0); best = u }
        }
        return best
    }

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
}
