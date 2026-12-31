package com.duplayer.app.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * v3.33：全平台图文 / 轮播 / 实况照片（Live Photo）解析 +
 * YouTube/X/TikTok/Instagram 代理容错补充提取器。
 *
 * 覆盖：
 *  - Instagram：帖子单图、多图/混合轮播（edge_sidecar_to_children）、最高分辨率 display_resources、Reels 视频兜底；
 *  - TikTok：图文模式（/photo/ 与 imagePost.images）、实况动图、背景音乐（bgmUrl）、最高清视频（hdplay/bitrateInfo）兜底；
 *  - X (Twitter)：原图（?name=orig）、多图/混合轮播、GIF/最高码率视频兜底（fxtwitter / vxtwitter API）；
 *  - 小红书：多图笔记 + Live Photo 实况视频（livePhoto + stream.h264）；
 *  - 微博：多图微博 + 微博实况照片（pic.type == "livephoto" + videoSrc）；
 *  - 抖音：图文笔记（/note/）+ 实况与背景音乐；
 *  - 通用网页：og:image / twitter:image / JSON-LD / 高清 img 兜底。
 */
object MediaCarouselExtractor {

    private val IMAGE_JUNK = listOf(
        "avatar", "profile_pic", "favicon", "sprite", "emoji", "icon",
        "logo", "badge", "pixel", "1x1", "spacer", "blank.", ".svg", ".ico"
    )

    private fun unescape(s: String): String = s
        .replace("\\u002F", "/").replace("\\u002f", "/").replace("\\/", "/")
        .replace("\\u0026", "&").replace("&amp;", "&")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .trim()

    private fun imageMime(url: String): String {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".avif") -> "image/avif"
            path.endsWith(".heic") || path.endsWith(".heif") -> "image/heic"
            else -> "image/jpeg"
        }
    }

    // =========================================================================
    // 1. Instagram（图文 / 轮播 / Reels 兜底）
    // =========================================================================
    fun extractInstagram(url: String): LumenExtractors.Result? {
        var resolvedUrl = url
        var shortcode = FallbackExtractors.instagramShortcode(resolvedUrl)
        if (shortcode == null && resolvedUrl.contains("/share/", ignoreCase = true)) {
            resolvedUrl = runCatching {
                LumenExtractors.http(resolvedUrl, mapOf("User-Agent" to LumenExtractors.MOBILE_UA), method = "HEAD").finalUrl
            }.getOrDefault(resolvedUrl)
            shortcode = FallbackExtractors.instagramShortcode(resolvedUrl)
        }
        if (shortcode == null) return null

        val headers = mapOf(
            "User-Agent" to LumenExtractors.MOBILE_UA,
            "Referer" to "https://www.instagram.com/",
            "X-IG-App-ID" to "936619743392459",
            "Accept" to "text/html,application/json,*/*",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        val endpoints = listOf(
            "https://www.instagram.com/p/$shortcode/embed/captioned/",
            "https://www.instagram.com/reel/$shortcode/embed/captioned/",
            "https://www.instagram.com/tv/$shortcode/embed/captioned/",
            "https://www.instagram.com/p/$shortcode/?__a=1&__d=dis",
            "https://www.instagram.com/p/$shortcode/"
        )
        val wantsVideo = resolvedUrl.contains("/reel", true) || resolvedUrl.contains("/tv/", true)
        for (ep in endpoints) {
            val r = runCatching { LumenExtractors.http(ep, headers, maxBytes = 2_500_000) }.getOrNull() ?: continue
            if (r.code !in 200..299 || r.body.isBlank()) continue
            val parsed = parseInstagramPayload(r.body, resolvedUrl, headers) ?: continue
            // Reels/TV 链接只拿到封面图不算解析成功，继续尝试下一个入口/备用引擎
            if (wantsVideo && parsed.kind == "gallery" && parsed.gallery.all { it.type == "image" }) continue
            return parsed
        }
        return null
    }

    internal fun parseInstagramPayload(
        raw: String,
        originalUrl: String,
        headers: Map<String, String> = mapOf("User-Agent" to LumenExtractors.MOBILE_UA, "Referer" to "https://www.instagram.com/")
    ): LumenExtractors.Result? {
        val mediaObj = extractInstagramMediaJson(raw)
        if (mediaObj != null) {
            val title = mediaObj.optJSONObject("edge_media_to_caption")
                ?.optJSONArray("edges")?.optJSONObject(0)?.optJSONObject("node")?.optString("text")
                ?.takeIf { it.isNotBlank() }?.take(120)
                ?: mediaObj.optString("title").takeIf { it.isNotBlank() }
                ?: "Instagram"
            val author = mediaObj.optJSONObject("owner")?.optString("username").orEmpty()
            val gallery = ArrayList<LumenExtractors.GalleryItem>()

            // 1) 多图/混合轮播 edge_sidecar_to_children
            val edges = mediaObj.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
            if (edges != null && edges.length() > 0) {
                for (i in 0 until edges.length()) {
                    val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
                    val bestImg = pickInstagramBestImage(node)
                    val vidUrl = node.optString("video_url").takeIf { it.startsWith("http") }
                    val dims = node.optJSONObject("dimensions")
                    val w = dims?.optInt("width", 0)?.takeIf { it > 0 }
                    val h = dims?.optInt("height", 0)?.takeIf { it > 0 }
                    if (vidUrl != null) {
                        gallery.add(
                            LumenExtractors.GalleryItem(
                                url = bestImg ?: vidUrl,
                                headers = headers,
                                type = "video",
                                motionUrl = vidUrl,
                                motionHeaders = headers,
                                width = w,
                                height = h,
                                mime = "video/mp4",
                                label = "视频 ${i + 1}"
                            )
                        )
                    } else if (bestImg != null) {
                        gallery.add(
                            LumenExtractors.GalleryItem(
                                url = bestImg,
                                headers = headers,
                                type = "image",
                                width = w,
                                height = h,
                                mime = imageMime(bestImg),
                                label = "图片 ${i + 1}"
                            )
                        )
                    }
                }
            }

            if (gallery.isNotEmpty()) {
                return LumenExtractors.Result(
                    source = "instagram",
                    sourceLabel = "Instagram",
                    title = title,
                    author = author,
                    width = gallery.first().width,
                    height = gallery.first().height,
                    coverUrl = gallery.first().url,
                    coverHeaders = headers,
                    kind = "gallery",
                    engine = "gallery",
                    gallery = gallery
                )
            }

            // 2) 单视频（Reel / Post）
            val videoUrl = mediaObj.optString("video_url").takeIf { it.startsWith("http") }
            val bestImg = pickInstagramBestImage(mediaObj)
            val dims = mediaObj.optJSONObject("dimensions")
            val w = dims?.optInt("width", 0)?.takeIf { it > 0 }
            val h = dims?.optInt("height", 0)?.takeIf { it > 0 }
            if (videoUrl != null) {
                val shortSide = if (w != null && h != null) minOf(w, h) else (h ?: 0)
                val qLabel = qualityOf(shortSide)
                return LumenExtractors.Result(
                    source = "instagram",
                    sourceLabel = "Instagram",
                    title = title,
                    author = author,
                    width = w,
                    height = h,
                    coverUrl = bestImg,
                    coverHeaders = headers,
                    kind = "video",
                    engine = "native",
                    candidates = listOf(
                        LumenExtractors.Candidate(
                            url = videoUrl,
                            headers = headers,
                            kind = "binary",
                            label = qLabel,
                            quality = qLabel,
                            width = w,
                            height = h,
                            mime = "video/mp4"
                        )
                    )
                )
            }

            // 3) 单张高清静态图
            if (bestImg != null) {
                return LumenExtractors.Result(
                    source = "instagram",
                    sourceLabel = "Instagram",
                    title = title,
                    author = author,
                    width = w,
                    height = h,
                    coverUrl = bestImg,
                    coverHeaders = headers,
                    kind = "gallery",
                    engine = "gallery",
                    gallery = listOf(
                        LumenExtractors.GalleryItem(
                            url = bestImg,
                            headers = headers,
                            type = "image",
                            width = w,
                            height = h,
                            mime = imageMime(bestImg),
                            label = "原图"
                        )
                    )
                )
            }
        }

        // 3.5) v3.37：嵌入页/转义 JSON 里直接搜索 video_url / video_versions（不依赖完整 JSON 结构）
        val norm = raw
            .replace("\\u002F", "/").replace("\\u002f", "/").replace("\\/", "/")
            .replace("\\u0026", "&").replace("\\\"", "\"")
            .replace("\\u003D", "=").replace("\\u003d", "=")
        val directVideo = Regex("\"video_url\"\\s*:\\s*\"(https?:[^\"]+)\"", RegexOption.IGNORE_CASE)
            .find(norm)?.groupValues?.getOrNull(1)?.let { unescape(it).replace("\\u0026", "&") }
            ?: Regex("\"video_versions\"\\s*:\\s*\\[\\s*\\{[^}]*\"url\"\\s*:\\s*\"(https?:[^\"]+)\"",
                RegexOption.IGNORE_CASE).find(norm)?.groupValues?.getOrNull(1)?.let { unescape(it) }
        if (directVideo != null && directVideo.startsWith("http")) {
            val tNorm = unescape(raw)
            val tTitle = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(tNorm)?.groupValues?.getOrNull(1)?.let { unescape(it) }?.trim()
                ?.takeIf { it.isNotBlank() && !it.equals("Instagram", true) } ?: "Instagram"
            return LumenExtractors.Result(
                source = "instagram", sourceLabel = "Instagram", title = tTitle, author = "",
                coverUrl = pickInstagramCoverFromRaw(tNorm), coverHeaders = headers,
                kind = "video", engine = "native",
                candidates = listOf(LumenExtractors.Candidate(
                    url = directVideo, headers = headers, kind = "binary",
                    label = "原始画质", quality = "原画", mime = "video/mp4",
                    container = "mp4", formatId = "ig-raw"
                ))
            )
        }

        // 4) Embed HTML 兜底提取（EmbeddedMediaImage / og:image）
        val html = unescape(raw)
        val htmlLow = html.lowercase()
        val isLoginWall = htmlLow.contains("accounts/login") &&
            !htmlLow.contains("embeddedmediaimage") &&
            !htmlLow.contains("shortcode_media")
        val videoPostMissingStream = htmlLow.contains("\"is_video\":true") ||
            htmlLow.contains("\"media_type\":2") ||
            originalUrl.contains("/reel", ignoreCase = true) ||
            originalUrl.contains("/tv/", ignoreCase = true)
        if (isLoginWall || videoPostMissingStream) return null
        val imgUrls = LinkedHashSet<String>()
        Regex("""class=["'][^"']*EmbeddedMediaImage[^"']*["'][^>]+src=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { imgUrls.add(unescape(it.groupValues[1])) }
        Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["'](https?://[^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { imgUrls.add(unescape(it.groupValues[1])) }
        val filtered = imgUrls.filter { u -> IMAGE_JUNK.none { u.lowercase().contains(it) } }
        if (filtered.isNotEmpty()) {
            val items = filtered.mapIndexed { i, u ->
                LumenExtractors.GalleryItem(u, headers, "image", mime = imageMime(u), label = "图片 ${i + 1}")
            }
            return LumenExtractors.Result(
                source = "instagram",
                sourceLabel = "Instagram",
                title = "Instagram 图文",
                coverUrl = items.first().url,
                coverHeaders = headers,
                kind = "gallery",
                engine = "gallery",
                gallery = items
            )
        }
        return null
    }

    private fun extractInstagramMediaJson(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            runCatching {
                val root = JSONObject(trimmed)
                root.optJSONObject("graphql")?.optJSONObject("shortcode_media")?.let { return it }
                root.optJSONObject("data")?.optJSONObject("xdt_shortcode_media")?.let { return it }
                if (root.has("display_url") || root.has("edge_sidecar_to_children")) return root
            }
        }
        // Embed 页面中的 gql_data / shortcode_media 嵌套 JSON
        val markers = listOf(""""shortcode_media":""", """"gql_data":""", """"xdt_shortcode_media":""")
        for (marker in markers) {
            val idx = raw.indexOf(marker)
            if (idx < 0) continue
            val objStr = extractBalancedJson(raw, idx + marker.length) ?: continue
            val jo = runCatching { JSONObject(objStr) }.getOrNull() ?: continue
            val inner = jo.optJSONObject("shortcode_media") ?: jo
            if (inner.has("display_url") || inner.has("video_url") || inner.has("edge_sidecar_to_children")) {
                return inner
            }
        }
        // 转义字符串形式（window.__additionalDataLoaded / TimeSliceImpl）
        val unescaped = raw.replace("\\\"", "\"").replace("\\\\/", "/")
        if (unescaped != raw) {
            for (marker in markers) {
                val idx = unescaped.indexOf(marker)
                if (idx < 0) continue
                val objStr = extractBalancedJson(unescaped, idx + marker.length) ?: continue
                val jo = runCatching { JSONObject(objStr) }.getOrNull() ?: continue
                val inner = jo.optJSONObject("shortcode_media") ?: jo
                if (inner.has("display_url") || inner.has("video_url") || inner.has("edge_sidecar_to_children")) {
                    return inner
                }
            }
        }
        return null
    }

    private fun pickInstagramCoverFromRaw(html: String): String? =
        Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^'"]+)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1)?.let { unescape(it) }?.takeIf { it.startsWith("http") }

    private fun pickInstagramBestImage(node: JSONObject): String? {
        val res = node.optJSONArray("display_resources")
        var bestUrl: String? = null
        var bestWidth = -1
        if (res != null) {
            for (i in 0 until res.length()) {
                val item = res.optJSONObject(i) ?: continue
                val src = item.optString("src").takeIf { it.startsWith("http") } ?: continue
                val w = item.optInt("config_width", 0)
                if (w >= bestWidth) {
                    bestWidth = w
                    bestUrl = unescape(src)
                }
            }
        }
        return bestUrl ?: node.optString("display_url").takeIf { it.startsWith("http") }?.let { unescape(it) }
    }

    // =========================================================================
    // 2. TikTok（图文轮播 / 实况动图 / 高清视频代理兜底）
    // =========================================================================
    fun extractTikTok(url: String): LumenExtractors.Result? {
        val headers = mapOf(
            "User-Agent" to LumenExtractors.DESKTOP_UA,
            "Referer" to "https://www.tiktok.com/",
            "Accept" to "text/html,application/xhtml+xml,application/json,*/*",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        // 1) 展开短链并读取网页内嵌 JSON
        var finalUrl = url
        val page = runCatching { LumenExtractors.http(url, headers, maxBytes = 2_800_000) }.getOrNull()
        if (page != null) {
            finalUrl = page.finalUrl
            if (page.code in 200..299 && page.body.isNotBlank()) {
                parseTikTokHtml(page.body, finalUrl, headers)?.let { return it }
            }
        }
        // 2) 代理 IP 被 TikTok 网页风控拦截时，使用 tikwm 公开接口（经由同一 NetworkProxy）获取无水印高清视频或完整图集
        val encoded = URLEncoder.encode(finalUrl, "UTF-8")
        val apiRes = runCatching {
            LumenExtractors.http("https://www.tikwm.com/api/?url=$encoded&hd=1", headers, maxBytes = 1_500_000)
        }.getOrNull()
        if (apiRes != null && apiRes.code in 200..299 && apiRes.body.isNotBlank()) {
            parseTikWmJson(apiRes.body, finalUrl)?.let { return it }
        }
        return null
    }

    internal fun parseTikTokHtml(
        html: String,
        url: String,
        headers: Map<String, String> = mapOf("User-Agent" to LumenExtractors.DESKTOP_UA, "Referer" to "https://www.tiktok.com/")
    ): LumenExtractors.Result? {
        val scriptRe = Regex(
            """<script[^>]+id=["'](?:__UNIVERSAL_DATA_FOR_REHYDRATION__|SIGI_STATE)["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
        val jsonText = scriptRe.find(html)?.groupValues?.getOrNull(1)?.trim() ?: return null
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val item = root.optJSONObject("__DEFAULT_SCOPE__")
            ?.optJSONObject("webapp.video-detail")?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")
            ?: root.optJSONObject("ItemModule")?.let { mod ->
                val keys = mod.keys()
                if (keys.hasNext()) mod.optJSONObject(keys.next()) else null
            }
            ?: return null

        val title = item.optString("desc").trim().ifBlank { "TikTok" }.take(140)
        val author = item.optJSONObject("author")?.optString("nickname").orEmpty()
            .ifBlank { item.optJSONObject("author")?.optString("uniqueId").orEmpty() }
        val bgmUrl = item.optJSONObject("music")?.optString("playUrl")?.takeIf { it.startsWith("http") }

        // 1) 图文模式 / Live Photo 轮播
        val imagePost = item.optJSONObject("imagePost")
        val imagesArr = imagePost?.optJSONArray("images")
        if (imagesArr != null && imagesArr.length() > 0) {
            val gallery = ArrayList<LumenExtractors.GalleryItem>()
            for (i in 0 until imagesArr.length()) {
                val imgObj = imagesArr.optJSONObject(i) ?: continue
                val urlList = imgObj.optJSONObject("imageURL")?.optJSONArray("urlList")
                    ?: imgObj.optJSONObject("displayImage")?.optJSONArray("urlList")
                val imgUrl = pickBestUrlFromArray(urlList) ?: continue
                val w = imgObj.optInt("imageWidth", 0).takeIf { it > 0 }
                val h = imgObj.optInt("imageHeight", 0).takeIf { it > 0 }
                // 检查单张是否带 Live Photo 动图视频
                val liveVid = imgObj.optJSONObject("video")?.optString("playAddr")?.takeIf { it.startsWith("http") }
                    ?: pickBestUrlFromArray(imgObj.optJSONObject("video")?.optJSONObject("playAddr")?.optJSONArray("urlList"))
                    ?: imgObj.optJSONObject("livePhoto")?.optString("url")?.takeIf { it.startsWith("http") }
                    ?: pickBestUrlFromArray(imgObj.optJSONObject("livePhoto")?.optJSONObject("playAddr")?.optJSONArray("urlList"))
                gallery.add(
                    LumenExtractors.GalleryItem(
                        url = imgUrl,
                        headers = headers,
                        type = if (liveVid != null) "live_photo" else "image",
                        motionUrl = liveVid,
                        motionHeaders = headers,
                        width = w,
                        height = h,
                        mime = imageMime(imgUrl),
                        label = if (liveVid != null) "实况 ${i + 1}" else "图片 ${i + 1}"
                    )
                )
            }
            if (gallery.isNotEmpty()) {
                return LumenExtractors.Result(
                    source = "tiktok",
                    sourceLabel = "TikTok",
                    title = title,
                    author = author,
                    width = gallery.first().width,
                    height = gallery.first().height,
                    coverUrl = gallery.first().url,
                    coverHeaders = headers,
                    kind = "gallery",
                    engine = "gallery",
                    gallery = gallery,
                    bgmUrl = bgmUrl,
                    bgmHeaders = headers
                )
            }
        }

        // 2) 高清视频流（按 bitrateInfo 最高分辨率 + 最高码率排序）
        val video = item.optJSONObject("video") ?: return null
        val candidates = ArrayList<LumenExtractors.Candidate>()
        val bitrateInfo = video.optJSONArray("bitrateInfo")
        if (bitrateInfo != null && bitrateInfo.length() > 0) {
            data class TtStream(val url: String, val w: Int, val h: Int, val bitrate: Int, val backups: List<String>)
            val list = ArrayList<TtStream>()
            for (i in 0 until bitrateInfo.length()) {
                val b = bitrateInfo.optJSONObject(i) ?: continue
                val playAddr = b.optJSONObject("PlayAddr") ?: continue
                val urls = extractUrlsFromArray(playAddr.optJSONArray("UrlList"))
                if (urls.isEmpty()) continue
                val w = playAddr.optInt("Width", video.optInt("width", 0))
                val h = playAddr.optInt("Height", video.optInt("height", 0))
                val br = b.optInt("Bitrate", 0)
                list.add(TtStream(urls.first(), w, h, br, urls.drop(1)))
            }
            list.sortedWith(compareByDescending<TtStream> { minOf(it.w, it.h) }.thenByDescending { it.bitrate })
                .distinctBy { minOf(it.w, it.h) }
                .take(4)
                .forEach { st ->
                    val q = qualityOf(if (st.w > 0 && st.h > 0) minOf(st.w, st.h) else st.h)
                    candidates.add(
                        LumenExtractors.Candidate(
                            url = st.url,
                            headers = headers,
                            kind = "binary",
                            label = q,
                            quality = q,
                            width = st.w.takeIf { it > 0 },
                            height = st.h.takeIf { it > 0 },
                            mime = "video/mp4",
                            bitrate = (st.bitrate / 1000).takeIf { it > 0 },
                            backups = st.backups
                        )
                    )
                }
        }
        if (candidates.isEmpty()) {
            val playUrl = video.optString("playAddr").takeIf { it.startsWith("http") }
                ?: video.optString("downloadAddr").takeIf { it.startsWith("http") }
            if (playUrl != null) {
                val w = video.optInt("width", 0).takeIf { it > 0 }
                val h = video.optInt("height", 0).takeIf { it > 0 }
                val q = qualityOf(if (w != null && h != null) minOf(w, h) else (h ?: 0))
                candidates.add(
                    LumenExtractors.Candidate(playUrl, headers, "binary", q, q, w, h, mime = "video/mp4")
                )
            }
        }
        if (candidates.isEmpty()) return null
        val cover = video.optString("originCover").takeIf { it.startsWith("http") }
            ?: video.optString("cover").takeIf { it.startsWith("http") }
        return LumenExtractors.Result(
            source = "tiktok",
            sourceLabel = "TikTok",
            title = title,
            author = author,
            duration = video.optDouble("duration", 0.0).takeIf { it > 0 },
            width = candidates.first().width,
            height = candidates.first().height,
            coverUrl = cover,
            coverHeaders = headers,
            kind = "video",
            engine = "native",
            candidates = candidates
        )
    }

    internal fun parseTikWmJson(jsonStr: String, url: String): LumenExtractors.Result? {
        val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
        if (root.optInt("code", -1) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val headers = mapOf("User-Agent" to LumenExtractors.MOBILE_UA)
        val title = data.optString("title").trim().ifBlank { "TikTok" }.take(140)
        val author = data.optJSONObject("author")?.optString("nickname").orEmpty()
        val bgm = data.optString("music").takeIf { it.startsWith("http") }

        // 图文轮播
        val imgs = data.optJSONArray("images")
        if (imgs != null && imgs.length() > 0) {
            val gallery = ArrayList<LumenExtractors.GalleryItem>()
            for (i in 0 until imgs.length()) {
                val u = imgs.optString(i).takeIf { it.startsWith("http") } ?: continue
                gallery.add(
                    LumenExtractors.GalleryItem(u, headers, "image", mime = imageMime(u), label = "图片 ${i + 1}")
                )
            }
            if (gallery.isNotEmpty()) {
                return LumenExtractors.Result(
                    source = "tiktok",
                    sourceLabel = "TikTok",
                    title = title,
                    author = author,
                    coverUrl = gallery.first().url,
                    coverHeaders = headers,
                    kind = "gallery",
                    engine = "gallery",
                    gallery = gallery,
                    bgmUrl = bgm,
                    bgmHeaders = headers
                )
            }
        }

        // 高清无水印视频（hdplay 优先于 play）
        val hd = data.optString("hdplay").takeIf { it.startsWith("http") }
        val sd = data.optString("play").takeIf { it.startsWith("http") }
        val candidates = ArrayList<LumenExtractors.Candidate>()
        if (hd != null) {
            candidates.add(LumenExtractors.Candidate(hd, headers, "binary", "高清原画", "1080P", mime = "video/mp4"))
        }
        if (sd != null && sd != hd) {
            candidates.add(LumenExtractors.Candidate(sd, headers, "binary", "标准画质", "720P", mime = "video/mp4"))
        }
        if (candidates.isEmpty()) return null
        val cover = data.optString("origin_cover").takeIf { it.startsWith("http") }
            ?: data.optString("cover").takeIf { it.startsWith("http") }
        return LumenExtractors.Result(
            source = "tiktok",
            sourceLabel = "TikTok",
            title = title,
            author = author,
            duration = data.optDouble("duration", 0.0).takeIf { it > 0 },
            coverUrl = cover,
            coverHeaders = headers,
            kind = "video",
            engine = "native",
            candidates = candidates
        )
    }

    // =========================================================================
    // 3. X / Twitter（原图轮播 / 最高画质视频代理兜底）
    // =========================================================================
    fun extractTwitter(url: String): LumenExtractors.Result? {
        var resolved = url
        if (LumenExtractors.hostOf(url) == "t.co") {
            resolved = runCatching {
                LumenExtractors.http(url, mapOf("User-Agent" to LumenExtractors.DESKTOP_UA), method = "HEAD").finalUrl
            }.getOrDefault(url)
        }
        val m = Regex("""(?:x\.com|twitter\.com|vxtwitter\.com|fxtwitter\.com)/([^/]+)/status/(\d+)""", RegexOption.IGNORE_CASE)
            .find(resolved)
        val user = m?.groupValues?.getOrNull(1) ?: "i"
        val id = m?.groupValues?.getOrNull(2)
            ?: Regex("""status/(\d+)""").find(resolved)?.groupValues?.getOrNull(1)
            ?: return null

        val headers = mapOf(
            "User-Agent" to LumenExtractors.DESKTOP_UA,
            "Accept" to "application/json"
        )
        val apis = listOf(
            "https://api.fxtwitter.com/$user/status/$id",
            "https://api.vxtwitter.com/$user/status/$id"
        )
        for (api in apis) {
            val r = runCatching { LumenExtractors.http(api, headers, maxBytes = 1_500_000) }.getOrNull() ?: continue
            if (r.code !in 200..299 || r.body.isBlank()) continue
            parseTwitterApiJson(r.body, resolved)?.let { return it }
        }
        return null
    }

    internal fun parseTwitterApiJson(jsonStr: String, url: String): LumenExtractors.Result? {
        val root = runCatching { JSONObject(jsonStr) }.getOrNull() ?: return null
        val tweet = root.optJSONObject("tweet") ?: root
        val headers = mapOf("User-Agent" to LumenExtractors.MOBILE_UA)
        val title = tweet.optString("text").trim().ifBlank { "X 帖子" }.take(140)
        val author = tweet.optJSONObject("author")?.optString("name").orEmpty()
            .ifBlank { tweet.optString("user_name").orEmpty() }

        val media = tweet.optJSONObject("media")
        val photos = media?.optJSONArray("photos")
        val videos = media?.optJSONArray("videos")
        val extended = tweet.optJSONArray("media_extended")

        val gallery = ArrayList<LumenExtractors.GalleryItem>()
        val videoCandidates = ArrayList<LumenExtractors.Candidate>()

        // fxtwitter 格式
        if (photos != null) {
            for (i in 0 until photos.length()) {
                val p = photos.optJSONObject(i) ?: continue
                val rawU = p.optString("url").takeIf { it.startsWith("http") } ?: continue
                val origUrl = upgradeTwitterImageToOrig(rawU)
                gallery.add(
                    LumenExtractors.GalleryItem(
                        url = origUrl,
                        headers = headers,
                        type = "image",
                        width = p.optInt("width", 0).takeIf { it > 0 },
                        height = p.optInt("height", 0).takeIf { it > 0 },
                        mime = imageMime(origUrl),
                        label = "原图 ${gallery.size + 1}"
                    )
                )
            }
        }
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val best = pickTwitterBestVideo(v, headers) ?: continue
                val thumb = v.optString("thumbnail_url").takeIf { it.startsWith("http") } ?: best.url
                if (gallery.isNotEmpty() || videos.length() > 1) {
                    val isGif = v.optString("type").equals("gif", true)
                    gallery.add(
                        LumenExtractors.GalleryItem(
                            url = thumb,
                            headers = headers,
                            type = if (isGif) "live_photo" else "video",
                            motionUrl = best.url,
                            motionHeaders = headers,
                            width = best.width,
                            height = best.height,
                            mime = best.mime,
                            label = if (isGif) "动图 ${gallery.size + 1}" else "视频 ${gallery.size + 1}"
                        )
                    )
                } else {
                    videoCandidates.addAll(extractTwitterAllVariants(v, headers))
                }
            }
        }

        // fxtwitter media.all 兜底
        val allMedia = media?.optJSONArray("all")
        if (gallery.isEmpty() && videoCandidates.isEmpty() && allMedia != null) {
            for (i in 0 until allMedia.length()) {
                val m = allMedia.optJSONObject(i) ?: continue
                val mt = m.optString("type").lowercase()
                if (mt == "photo" || mt == "image") {
                    val rawU = m.optString("url").takeIf { it.startsWith("http") } ?: continue
                    val orig = upgradeTwitterImageToOrig(rawU)
                    gallery.add(
                        LumenExtractors.GalleryItem(
                            url = orig,
                            headers = headers,
                            type = "image",
                            width = m.optInt("width", 0).takeIf { it > 0 },
                            height = m.optInt("height", 0).takeIf { it > 0 },
                            mime = imageMime(orig),
                            label = "原图 ${gallery.size + 1}"
                        )
                    )
                } else if (mt == "video" || mt == "gif") {
                    val best = pickTwitterBestVideo(m, headers) ?: continue
                    if (allMedia.length() > 1) {
                        val thumb = m.optString("thumbnail_url").takeIf { it.startsWith("http") } ?: best.url
                        gallery.add(
                            LumenExtractors.GalleryItem(
                                url = thumb,
                                headers = headers,
                                type = if (mt == "gif") "live_photo" else "video",
                                motionUrl = best.url,
                                motionHeaders = headers,
                                width = best.width,
                                height = best.height,
                                mime = best.mime,
                                label = if (mt == "gif") "动图 ${gallery.size + 1}" else "视频 ${gallery.size + 1}"
                            )
                        )
                    } else {
                        videoCandidates.addAll(extractTwitterAllVariants(m, headers))
                    }
                }
            }
        }

        // vxtwitter 格式兜底
        if (gallery.isEmpty() && videoCandidates.isEmpty() && extended != null) {
            for (i in 0 until extended.length()) {
                val m = extended.optJSONObject(i) ?: continue
                val u = m.optString("url").takeIf { it.startsWith("http") } ?: continue
                val t = m.optString("type").lowercase()
                val sizeObj = m.optJSONObject("size")
                val w = sizeObj?.optInt("width", 0)?.takeIf { it > 0 }
                val h = sizeObj?.optInt("height", 0)?.takeIf { it > 0 }
                if (t == "image") {
                    val orig = upgradeTwitterImageToOrig(u)
                    gallery.add(LumenExtractors.GalleryItem(orig, headers, "image", width = w, height = h, mime = imageMime(orig), label = "原图 ${gallery.size + 1}"))
                } else if (t == "video" || t == "gif") {
                    if (extended.length() > 1) {
                        val thumb = m.optString("thumbnail_url").takeIf { it.startsWith("http") } ?: u
                        gallery.add(LumenExtractors.GalleryItem(thumb, headers, if (t == "gif") "live_photo" else "video", u, headers, w, h, "video/mp4", if (t == "gif") "动图" else "视频"))
                    } else {
                        val q = qualityOf(if (w != null && h != null) minOf(w, h) else (h ?: 0))
                        videoCandidates.add(LumenExtractors.Candidate(u, headers, "binary", q, q, w, h, mime = "video/mp4"))
                    }
                }
            }
        }

        if (gallery.isNotEmpty()) {
            return LumenExtractors.Result(
                source = "twitter",
                sourceLabel = "X",
                title = title,
                author = author,
                width = gallery.first().width,
                height = gallery.first().height,
                coverUrl = gallery.first().url,
                coverHeaders = headers,
                kind = "gallery",
                engine = "gallery",
                gallery = gallery
            )
        }
        if (videoCandidates.isNotEmpty()) {
            val sorted = videoCandidates.sortedWith(
                compareByDescending<LumenExtractors.Candidate> { c ->
                    val w = c.width ?: 0; val h = c.height ?: 0
                    if (w > 0 && h > 0) minOf(w, h) else maxOf(w, h)
                }.thenByDescending { it.bitrate ?: 0 }
            ).distinctBy { it.url }
            val first = sorted.first()
            return LumenExtractors.Result(
                source = "twitter",
                sourceLabel = "X",
                title = title,
                author = author,
                width = first.width,
                height = first.height,
                coverUrl = videos?.optJSONObject(0)?.optString("thumbnail_url")?.takeIf { it.startsWith("http") },
                coverHeaders = headers,
                kind = if (first.kind == "hls") "hls" else "video",
                engine = "native",
                candidates = sorted
            )
        }
        return null
    }

    private fun upgradeTwitterImageToOrig(url: String): String {
        if (!url.contains("pbs.twimg.com")) return url
        return if (url.contains("name=")) url.replace(Regex("""name=[^&]+"""), "name=orig")
        else if (url.contains("?")) "$url&name=orig"
        else "$url?name=orig"
    }

    private fun extractTwitterAllVariants(v: JSONObject, headers: Map<String, String>): List<LumenExtractors.Candidate> {
        val out = ArrayList<LumenExtractors.Candidate>()
        val w = v.optInt("width", 0).takeIf { it > 0 }
        val h = v.optInt("height", 0).takeIf { it > 0 }
        val variants = v.optJSONArray("variants")
        if (variants != null && variants.length() > 0) {
            for (i in 0 until variants.length()) {
                val vr = variants.optJSONObject(i) ?: continue
                val u = vr.optString("url").takeIf { it.startsWith("http") } ?: continue
                val ct = vr.optString("content_type").lowercase()
                val isHls = ct.contains("mpegurl") || u.contains(".m3u8", true)
                val br = vr.optInt("bitrate", 0)
                val dims = Regex("""/(\d{3,4})x(\d{3,4})/""").find(u)
                val vw = dims?.groupValues?.getOrNull(1)?.toIntOrNull() ?: w
                val vh = dims?.groupValues?.getOrNull(2)?.toIntOrNull() ?: h
                val shortSide = if (vw != null && vh != null) minOf(vw, vh) else (vh ?: 0)
                val q = qualityOf(shortSide)
                out.add(
                    LumenExtractors.Candidate(
                        url = u,
                        headers = headers,
                        kind = if (isHls) "hls" else "binary",
                        label = if (isHls) "$q HLS" else q,
                        quality = q,
                        width = vw,
                        height = vh,
                        mime = if (isHls) "application/vnd.apple.mpegurl" else "video/mp4",
                        bitrate = (br / 1000).takeIf { it > 0 }
                    )
                )
            }
        }
        val mainUrl = v.optString("url").takeIf { it.startsWith("http") }
        if (mainUrl != null && out.none { it.url == mainUrl }) {
            val shortSide = if (w != null && h != null) minOf(w, h) else (h ?: 0)
            val q = qualityOf(shortSide)
            out.add(LumenExtractors.Candidate(mainUrl, headers, "binary", q, q, w, h, mime = "video/mp4"))
        }
        return out
    }

    private fun pickTwitterBestVideo(v: JSONObject, headers: Map<String, String>): LumenExtractors.Candidate? =
        extractTwitterAllVariants(v, headers)
            .sortedWith(compareByDescending<LumenExtractors.Candidate> { it.kind != "hls" }.thenByDescending { it.bitrate ?: 0 })
            .firstOrNull()

    // =========================================================================
    // 4. 小红书（图文笔记 + 实况照片 Live Photo）
    // =========================================================================
    internal fun extractXiaohongshuGallery(
        html: String,
        headers: Map<String, String>,
        title: String
    ): LumenExtractors.Result? {
        // v3.37：兼容 PC SSR(__INITIAL_STATE__/noteDetailMap) 与移动 H5(noteData.data.noteData)，
        // 以及 JSON 字段带空格、值为 undefined(:undefined) 的变体；遍历所有 imageList 取第一个可用数组。
        val htmlClean = html
            .replace(":undefined", ":null")
            .replace("\\u002F", "/").replace("\\u002f", "/").replace("\\/", "/")
        val markerRegex = Regex(""""imageList"\s*:\s*\[""")
        val gallery = ArrayList<LumenExtractors.GalleryItem>()
        val seen = HashSet<String>()
        for (m in markerRegex.findAll(htmlClean).take(12)) {
            val arrStart = htmlClean.indexOf('[', m.range.first)
            if (arrStart < 0) continue
            val arrStr = extractBalancedArray(htmlClean, arrStart) ?: continue
            val arr = runCatching { JSONArray(arrStr) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val rawImg = pickXhsImageUrl(item)
                val rawMotion = pickXhsLiveMotion(item)
                val still = rawImg ?: rawMotion ?: continue
                if (!seen.add(still)) continue
                val motionOnly = rawImg == null && rawMotion != null
                val isLive = !motionOnly && rawMotion != null && (item.optBoolean("livePhoto", false) || item.has("stream"))
                val itemType = when {
                    motionOnly -> "video"
                    isLive -> "live_photo"
                    else -> "image"
                }
                val w = item.optInt("width", 0).takeIf { it > 0 }
                val h = item.optInt("height", 0).takeIf { it > 0 }
                gallery.add(
                    LumenExtractors.GalleryItem(
                        url = still,
                        headers = headers,
                        type = itemType,
                        motionUrl = if (motionOnly || isLive) rawMotion else null,
                        motionHeaders = if (motionOnly || isLive) headers else emptyMap(),
                        width = w,
                        height = h,
                        mime = if (motionOnly) "video/mp4" else imageMime(still),
                        label = when {
                            motionOnly -> "视频 ${gallery.size + 1}"
                            isLive -> "实况 ${gallery.size + 1}"
                            else -> "图片 ${gallery.size + 1}"
                        }
                    )
                )
            }
            if (gallery.isNotEmpty()) break
        }
        if (gallery.isEmpty()) return null
        return LumenExtractors.Result(
            source = "xiaohongshu",
            sourceLabel = "小红书",
            title = title.ifBlank { "小红书图文" },
            width = gallery.first().width,
            height = gallery.first().height,
            coverUrl = gallery.first().url,
            coverHeaders = headers,
            kind = "gallery",
            engine = "gallery",
            gallery = gallery
        )
    }

    private fun pickXhsImageUrl(item: JSONObject): String? {
        for (k in listOf("urlDefault", "urlPre", "url", "src")) {
            val v = item.optString(k)
            if (v.startsWith("http") && !v.contains("{") && !v.contains(" ")) return unescape(v)
        }
        val infoList = item.optJSONArray("infoList")
        if (infoList != null) {
            for (j in infoList.length() - 1 downTo 0) {
                val u = infoList.optJSONObject(j)?.optString("url")
                if (u != null && u.startsWith("http")) return unescape(u)
            }
        }
        return null
    }

    /** 小红书实况照片动态流：stream.h264/h265/av1[0].masterUrl，其次 backupUrls / url。 */
    private fun pickXhsLiveMotion(item: JSONObject): String? {
        val stream = item.optJSONObject("stream") ?: return null
        for (k in listOf("h264", "h265", "av1", "h266")) {
            val arr = stream.optJSONArray(k) ?: continue
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                for (f in listOf("masterUrl", "master_url", "url")) {
                    val u = v.optString(f)
                    if (u.startsWith("http")) return unescape(u)
                }
                val backups = v.optJSONArray("backupUrls") ?: v.optJSONArray("backup_urls")
                if (backups != null) {
                    for (j in 0 until backups.length()) {
                        val u = backups.optString(j)
                        if (u.startsWith("http")) return unescape(u)
                    }
                }
            }
        }
        return null
    }

    // =========================================================================
    // 5. 微博（多图 + 微博 Live Photo）
    // =========================================================================
    internal fun extractWeiboGallery(
        statusJson: JSONObject,
        headers: Map<String, String>,
        title: String
    ): LumenExtractors.Result? {
        val pics = statusJson.optJSONArray("pics") ?: return null
        if (pics.length() == 0) return null
        val gallery = ArrayList<LumenExtractors.GalleryItem>()
        for (i in 0 until pics.length()) {
            val p = pics.optJSONObject(i) ?: continue
            val large = p.optJSONObject("large")
            val imgUrl = (large?.optString("url")?.takeIf { it.startsWith("http") }
                ?: p.optString("url").takeIf { it.startsWith("http") })?.let { unescape(it) } ?: continue
            val isLive = p.optString("type").equals("livephoto", true) || p.has("videoSrc")
            val videoSrc = p.optString("videoSrc").takeIf { it.startsWith("http") }?.let { unescape(it) }
            val geo = large?.optJSONObject("geo") ?: p.optJSONObject("geo")
            val w = geo?.optInt("width", 0)?.takeIf { it > 0 }
            val h = geo?.optInt("height", 0)?.takeIf { it > 0 }
            gallery.add(
                LumenExtractors.GalleryItem(
                    url = imgUrl,
                    headers = headers,
                    type = if (isLive && videoSrc != null) "live_photo" else "image",
                    motionUrl = videoSrc,
                    motionHeaders = headers,
                    width = w,
                    height = h,
                    mime = imageMime(imgUrl),
                    label = if (isLive && videoSrc != null) "实况 ${i + 1}" else "图片 ${i + 1}"
                )
            )
        }
        if (gallery.isEmpty()) return null
        return LumenExtractors.Result(
            source = "weibo",
            sourceLabel = "微博",
            title = title.ifBlank { "微博图文" },
            width = gallery.first().width,
            height = gallery.first().height,
            coverUrl = gallery.first().url,
            coverHeaders = headers,
            kind = "gallery",
            engine = "gallery",
            gallery = gallery
        )
    }

    // =========================================================================
    // 6. 抖音（图文笔记 / 实况）
    // =========================================================================
    internal fun extractDouyinGallery(
        pages: Map<String, String>,
        headers: Map<String, String>,
        title: String
    ): LumenExtractors.Result? {
        val gallery = ArrayList<LumenExtractors.GalleryItem>()
        var bgmUrl: String? = null
        val seen = HashSet<String>()
        val imagesMarker = Regex(""""images"\s*:\s*\[""")
        for ((_, html) in pages) {
            for (m in imagesMarker.findAll(html).take(8)) {
                val arrStart = html.indexOf('[', m.range.first)
                if (arrStart < 0) continue
                val arrStr = extractBalancedArray(html, arrStart) ?: continue
                val arr = runCatching { JSONArray(arrStr) }.getOrNull() ?: continue
                if (arr.length() == 0) continue
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val u = pickBestUrlFromArray(obj.optJSONArray("url_list"))
                        ?: obj.optString("url").takeIf { it.startsWith("http") }?.let { unescape(it) }
                        ?: continue
                    if (!seen.add(u)) continue
                    val videoObj = obj.optJSONObject("video")
                    val playAddr = videoObj?.optJSONObject("play_addr")
                    val liveVid = playAddr?.optJSONArray("url_list")?.let { pickBestUrlFromArray(it) }
                        ?: playAddr?.optString("url")?.takeIf { it.startsWith("http") }?.let { unescape(it) }
                    gallery.add(
                        LumenExtractors.GalleryItem(
                            url = u,
                            headers = headers,
                            type = if (liveVid != null) "live_photo" else "image",
                            motionUrl = liveVid,
                            motionHeaders = if (liveVid != null) headers else emptyMap(),
                            width = obj.optInt("width", 0).takeIf { it > 0 },
                            height = obj.optInt("height", 0).takeIf { it > 0 },
                            mime = imageMime(u),
                            label = if (liveVid != null) "实况 ${gallery.size + 1}" else "图片 ${gallery.size + 1}"
                        )
                    )
                }
                if (gallery.isNotEmpty()) break
            }
            if (bgmUrl == null) {
                Regex(""""play_url"\s*:\s*\{[^}]*"url_list"\s*:\s*\[\s*"(https?://[^"]+)"""").find(html)
                    ?.groupValues?.getOrNull(1)?.let { bgmUrl = unescape(it) }
            }
        }
        if (gallery.isEmpty()) return null
        return LumenExtractors.Result(
            source = "douyin",
            sourceLabel = "抖音",
            title = title.ifBlank { "抖音图文" },
            width = gallery.first().width,
            height = gallery.first().height,
            coverUrl = gallery.first().url,
            coverHeaders = headers,
            kind = "gallery",
            engine = "gallery",
            gallery = gallery,
            bgmUrl = bgmUrl,
            bgmHeaders = headers
        )
    }

    // =========================================================================
    // 7. 通用网页图文提取（适用于 Pinterest / Reddit / Threads / Imgur / 任意网站）
    // =========================================================================
    internal fun extractGenericGallery(
        html: String,
        finalUrl: String,
        host: String,
        headers: Map<String, String>,
        title: String
    ): LumenExtractors.Result? {
        val urls = LinkedHashSet<String>()
        fun addCandidate(raw: String) {
            val clean = unescape(raw).trim()
            if (clean.length < 12) return
            val abs = LumenExtractors.absolutize(finalUrl, clean)
            if (!abs.startsWith("http")) return
            val low = abs.lowercase()
            if (IMAGE_JUNK.any { low.contains(it) }) return
            urls.add(abs)
        }
        Regex("""<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image(?::src)?)["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { addCandidate(it.groupValues[1]) }
        Regex(""""image"\s*:\s*"(https?://[^"]+\.(?:jpg|jpeg|png|webp|avif)[^"]*)"""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { addCandidate(it.groupValues[1]) }
        Regex("""<img[^>]+src=["'](https?://[^"']+\.(?:jpg|jpeg|png|webp|avif)[^"']*)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).take(24).forEach { addCandidate(it.groupValues[1]) }

        val list = urls.take(16).toList()
        if (list.isEmpty()) return null
        val gallery = list.mapIndexed { i, u ->
            LumenExtractors.GalleryItem(u, headers, "image", mime = imageMime(u), label = "图片 ${i + 1}")
        }
        return LumenExtractors.Result(
            source = "generic",
            sourceLabel = LumenExtractors.sourceLabel(host),
            title = title.ifBlank { LumenExtractors.sourceLabel(host) },
            coverUrl = gallery.first().url,
            coverHeaders = headers,
            kind = "gallery",
            engine = "gallery",
            gallery = gallery
        )
    }

    // =========================================================================
    // 辅助工具
    // =========================================================================
    private fun pickBestUrlFromArray(arr: JSONArray?): String? {
        val list = extractUrlsFromArray(arr)
        return list.firstOrNull { !it.contains("watermark", true) } ?: list.firstOrNull()
    }

    private fun extractUrlsFromArray(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val u = arr.optString(i).takeIf { it.startsWith("http") }?.let { unescape(it) }
            if (u != null) out.add(u)
        }
        return out
    }

    private fun qualityOf(shortSide: Int): String = when {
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

    private fun extractBalancedJson(text: String, fromIndex: Int): String? =
        extractBalanced(text, fromIndex, '{', '}')

    private fun extractBalancedArray(text: String, fromIndex: Int): String? =
        extractBalanced(text, fromIndex, '[', ']')

    private fun extractBalanced(text: String, fromIndex: Int, open: Char, close: Char): String? {
        var i = fromIndex
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != open) return null
        val start = i
        var depth = 0
        var inStr = false
        var esc = false
        val limit = minOf(text.length, start + 600_000)
        while (i < limit) {
            val c = text[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }
}
