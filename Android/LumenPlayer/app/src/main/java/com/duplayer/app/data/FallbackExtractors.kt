package com.duplayer.app.data

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream

/**
 * v3.36：不依赖 yt-dlp 的备用解析引擎。
 *
 * 目标：当 yt-dlp 引擎不可用（初始化失败/更新损坏/被站点风控/客户端失效）时，
 * 仍能解析 YouTube / X / Instagram / TikTok 的公开视频与图文内容：
 *  - X / Twitter：fxtwitter / vxtwitter 公开接口（复用 MediaCarouselExtractor）；
 *  - Instagram：embed 页面 + 移动端 v1 media info 接口（shortcode → mediaId）+ 图文/轮播/Reels；
 *  - TikTok：网页内嵌 JSON + tikwm 公开接口（复用 MediaCarouselExtractor）；
 *  - YouTube：Innertube player API 多客户端（ANDROID_VR / IOS / ANDROID / TVHTML5 / WEB）
 *    直接读取 streamingData.formats / adaptiveFormats，并自动配对最佳音轨。
 *
 * 仅支持公开内容；失败一律返回 null，由调用方保留原始错误信息。
 */
object FallbackExtractors {

    private const val MAX_JSON = 2_500_000

    fun tryExtract(url: String, host: String): LumenExtractors.Result? {
        val h = host.lowercase()
        return when {
            YtDlpEngine.isTwitterHost(h) -> runCatching { MediaCarouselExtractor.extractTwitter(url) }.getOrNull()
                ?: runCatching { extractTwitterSyndication(url) }.getOrNull()
            YtDlpEngine.isInstagramHost(h) -> extractInstagramFallback(url)
            YtDlpEngine.isTikTokHost(h) -> runCatching { MediaCarouselExtractor.extractTikTok(url) }.getOrNull()
            YtDlpEngine.isYoutubeHost(h) -> extractYoutubeFallback(url)
            else -> null
        }
    }

    // =========================================================================
    // X / Twitter（syndication 公共 JSON 补充，fxtwitter 失败时再用）
    // =========================================================================
    fun extractTwitterSyndication(url: String): LumenExtractors.Result? {
        val id = Regex("""status(?:es)?/(\d{5,25})""").find(url)?.groupValues?.getOrNull(1) ?: return null
        val headers = mapOf(
            "User-Agent" to LumenExtractors.MOBILE_UA,
            "Accept" to "application/json"
        )
        val endpoints = listOf(
            "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=zh&token=${syndicationToken(id)}",
            "https://cdn.syndication.twimg.com/tweet-result?id=$id&lang=en"
        )
        for (ep in endpoints) {
            val r = runCatching { LumenExtractors.http(ep, headers, maxBytes = 1_500_000) }.getOrNull() ?: continue
            if (r.code !in 200..299 || r.body.isBlank()) continue
            parseSyndicationTweet(r.body, headers)?.let { return it }
        }
        return null
    }

    /** 复刻 Twitter syndication token 算法：((id / 1e15) * PI).toString(36).replace('0'|'.', '') */
    internal fun syndicationToken(id: String): String {
        val n = id.toLongOrNull() ?: return ""
        val value = (n.toDouble() / 1e15) * Math.PI
        val intPart = value.toLong()
        var frac = value - intPart
        val digits = "0123456789abcdefghijklmnopqrstuvwxyz"
        val intStr = intPart.toString(36)
        val sb = StringBuilder(intStr)
        if (frac > 0) {
            sb.append('.')
            var i = 0
            while (frac > 1e-12 && i < 20) {
                frac *= 36
                val d = frac.toInt()
                sb.append(digits[d.coerceIn(0, 35)])
                frac -= d
                i += 1
            }
        }
        return sb.toString().replace(".", "").replace("0", "")
    }

    internal fun parseSyndicationTweet(body: String, headers: Map<String, String>): LumenExtractors.Result? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val title = root.optString("text").trim().ifBlank { "X 帖子" }.take(140)
        val user = root.optJSONObject("user")
        val author = user?.optString("name").orEmpty().ifBlank { user?.optString("screen_name").orEmpty() }
        val gallery = ArrayList<LumenExtractors.GalleryItem>()
        val videos = ArrayList<LumenExtractors.Candidate>()

        fun addPhoto(u: String) {
            if (!u.startsWith("http")) return
            val orig = if (u.contains("pbs.twimg.com")) {
                if (u.contains("name=")) u.replace(Regex("""name=[^&]+"""), "name=orig")
                else if (u.contains("?")) "$u&name=orig" else "$u?name=orig"
            } else u
            gallery.add(LumenExtractors.GalleryItem(orig, headers, "image", mime = "image/jpeg", label = "图片 ${gallery.size + 1}"))
        }

        val details = root.optJSONArray("mediaDetails")
        if (details != null) {
            val singleVideo = details.length() == 1 &&
                details.optJSONObject(0)?.optString("type").equals("video", ignoreCase = true)
            for (i in 0 until details.length()) {
                val m = details.optJSONObject(i) ?: continue
                when (m.optString("type").lowercase()) {
                    "photo" -> addPhoto(m.optString("media_url_https"))
                    "video", "animated_gif" -> {
                        val variants = m.optJSONObject("video_info")?.optJSONArray("variants")
                        var bestUrl: String? = null
                        var bestRate = -1
                        var hlsUrl: String? = null
                        val allMp4 = ArrayList<Pair<String, Int>>()
                        if (variants != null) {
                            for (j in 0 until variants.length()) {
                                val v = variants.optJSONObject(j) ?: continue
                                val u = v.optString("url")
                                if (!u.startsWith("http")) continue
                                val ct = v.optString("content_type").lowercase()
                                if (ct.contains("mpegurl") || u.contains(".m3u8", true)) {
                                    if (hlsUrl == null) hlsUrl = u
                                    continue
                                }
                                if (!ct.contains("mp4")) continue
                                val rate = v.optInt("bitrate", 0)
                                allMp4.add(u to rate)
                                if (rate > bestRate) { bestRate = rate; bestUrl = u }
                            }
                        }
                        val thumb = m.optString("media_url_https").takeIf { it.startsWith("http") } ?: bestUrl
                        val w = m.optJSONObject("original_info")?.optInt("width", 0)?.takeIf { it > 0 }
                        val h = m.optJSONObject("original_info")?.optInt("height", 0)?.takeIf { it > 0 }
                        if (singleVideo && (allMp4.isNotEmpty() || hlsUrl != null)) {
                            allMp4.sortedByDescending { it.second }.forEach { (u, rate) ->
                                val dims = Regex("""/(\d{3,4})x(\d{3,4})/""").find(u)
                                val vw = dims?.groupValues?.getOrNull(1)?.toIntOrNull() ?: w
                                val vh = dims?.groupValues?.getOrNull(2)?.toIntOrNull() ?: h
                                val ss = if (vw != null && vh != null) minOf(vw, vh) else (vh ?: 0)
                                val q = when {
                                    ss >= 1080 -> "1080P"; ss >= 720 -> "720P"; ss >= 480 -> "480P"
                                    ss >= 360 -> "360P"; else -> "原画"
                                }
                                videos.add(LumenExtractors.Candidate(
                                    url = u, headers = headers, kind = "binary", label = q, quality = q,
                                    width = vw, height = vh, mime = "video/mp4",
                                    bitrate = (rate / 1000).takeIf { it > 0 }, container = "mp4"
                                ))
                            }
                            if (hlsUrl != null) {
                                videos.add(LumenExtractors.Candidate(
                                    url = hlsUrl, headers = headers, kind = "hls", label = "HLS", quality = "自动",
                                    width = w, height = h, mime = "application/vnd.apple.mpegurl", container = "hls"
                                ))
                            }
                        } else if (bestUrl != null || hlsUrl != null) {
                            val playU = bestUrl ?: hlsUrl!!
                            val isGif = m.optString("type").equals("animated_gif", true)
                            gallery.add(LumenExtractors.GalleryItem(
                                thumb ?: playU, headers, if (isGif) "live_photo" else "video",
                                motionUrl = playU, motionHeaders = headers, width = w, height = h,
                                mime = if (bestUrl != null) "video/mp4" else "application/vnd.apple.mpegurl",
                                label = if (isGif) "动图 ${gallery.size + 1}" else "视频 ${gallery.size + 1}"
                            ))
                        }
                    }
                }
            }
        }
        // 旧格式兜底：photos / video.variants
        val photos = root.optJSONArray("photos")
        if (details == null && photos != null) {
            for (i in 0 until photos.length()) {
                addPhoto(photos.optJSONObject(i)?.optString("url").orEmpty())
            }
        }
        val video = root.optJSONObject("video")
        if (details == null && photos == null && video != null) {
            val variants = video.optJSONArray("variants")
            var bestUrl: String? = null
            var bestRate = -1
            if (variants != null) {
                for (j in 0 until variants.length()) {
                    val v = variants.optJSONObject(j) ?: continue
                    val u = v.optString("src").ifBlank { v.optString("url") }
                    if (!u.startsWith("http")) continue
                    val rate = v.optInt("bitrate", 0)
                    if (rate > bestRate) { bestRate = rate; bestUrl = u }
                }
            }
            if (bestUrl != null) {
                videos.add(LumenExtractors.Candidate(bestUrl, headers, "binary", "视频", mime = "video/mp4"))
            }
        }
        if (gallery.isNotEmpty()) {
            return LumenExtractors.Result(
                source = "x-syndication", sourceLabel = "X", title = title, author = author,
                coverUrl = gallery.first().url, coverHeaders = headers,
                kind = "gallery", engine = "gallery", gallery = gallery
            )
        }
        if (videos.isNotEmpty()) {
            val thumb = details?.optJSONObject(0)?.optString("media_url_https")?.takeIf { it.startsWith("http") }
                ?: video?.optString("thumbnail_url")?.takeIf { it.startsWith("http") }
            val first = videos.first()
            return LumenExtractors.Result(
                source = "x-syndication", sourceLabel = "X", title = title, author = author,
                width = first.width, height = first.height,
                coverUrl = thumb, coverHeaders = headers,
                kind = if (first.kind == "hls") "hls" else "video",
                engine = if (first.kind == "hls") "hls.js" else "native",
                candidates = videos
            )
        }
        return null
    }

    // =========================================================================
    // Instagram（v1 media info，不依赖 yt-dlp）
    // =========================================================================
    private val IG_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    internal fun instagramMediaId(shortcode: String): String? {
        if (shortcode.isEmpty()) return null
        var id = BigInteger.ZERO
        val base = BigInteger.valueOf(64)
        for (ch in shortcode) {
            val idx = IG_ALPHABET.indexOf(ch)
            if (idx < 0) return null
            id = id.multiply(base).add(BigInteger.valueOf(idx.toLong()))
        }
        return id.toString()
    }

    internal fun instagramShortcode(url: String): String? =
        Regex("""instagram\.com/(?:[^/?#]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
            .find(url)?.groupValues?.getOrNull(1)
            ?: Regex("""instagr\.am/(?:p|reel|reels|tv)/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.getOrNull(1)

    private fun extractInstagramFallback(url: String): LumenExtractors.Result? {
        // 1) 现有 embed 页面解析（含轮播 edge_sidecar_to_children）
        runCatching { MediaCarouselExtractor.extractInstagram(url) }.getOrNull()?.let { return it }
        // 2) 移动端 v1 media info 接口（支持 /share/ 短链先展开）
        var targetUrl = url
        var code = instagramShortcode(targetUrl)
        if (code == null && targetUrl.contains("/share/", ignoreCase = true)) {
            targetUrl = runCatching {
                LumenExtractors.http(targetUrl, mapOf("User-Agent" to LumenExtractors.MOBILE_UA), method = "HEAD").finalUrl
            }.getOrDefault(targetUrl)
            code = instagramShortcode(targetUrl)
        }
        if (code == null) return null
        val wantsVideo = targetUrl.contains("/reel", true) || targetUrl.contains("/tv/", true)
        val mediaId = instagramMediaId(code) ?: return null
        val headers = mapOf(
            "User-Agent" to "Instagram 360.0.0.52.192 Android (34/14; 420dpi; 1080x2400; samsung; SM-S918B; dm3q; qcom; en_US; 674182594)",
            "X-IG-App-ID" to "936619743392459",
            "Accept" to "application/json",
            "Referer" to "https://www.instagram.com/"
        )
        val endpoints = listOf(
            "https://i.instagram.com/api/v1/media/$mediaId/info/",
            "https://www.instagram.com/api/v1/media/$mediaId/info/"
        )
        for (ep in endpoints) {
            val r = runCatching { LumenExtractors.http(ep, headers, maxBytes = MAX_JSON) }.getOrNull() ?: continue
            if (r.code !in 200..299 || r.body.isBlank()) continue
            val parsed = parseInstagramApiV1(r.body, headers) ?: continue
            if (wantsVideo && parsed.kind == "gallery" && parsed.gallery.all { it.type == "image" }) continue
            return parsed
        }
        return null
    }

    internal fun parseInstagramApiV1(body: String, headers: Map<String, String>): LumenExtractors.Result? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val items = root.optJSONArray("items") ?: return null
        val item = items.optJSONObject(0) ?: return null

        fun pickImage(node: JSONObject): String? {
            val cands = node.optJSONObject("image_versions2")?.optJSONArray("candidates") ?: return null
            var best: String? = null
            var bestW = -1
            for (i in 0 until cands.length()) {
                val c = cands.optJSONObject(i) ?: continue
                val u = c.optString("url")
                if (!u.startsWith("http")) continue
                val w = c.optInt("width", 0)
                if (w > bestW) { bestW = w; best = u }
            }
            return best ?: node.optString("display_url").takeIf { it.startsWith("http") }
        }

        fun pickVideo(node: JSONObject): Triple<String, Int, Int>? {
            val direct = node.optString("video_url").takeIf { it.startsWith("http") }
            val vs = node.optJSONArray("video_versions")
                ?: return direct?.let { Triple(it, 0, 0) }
            var best: JSONObject? = null
            var bestScore = -1
            for (i in 0 until vs.length()) {
                val v = vs.optJSONObject(i) ?: continue
                val u = v.optString("url")
                if (!u.startsWith("http")) continue
                val score = v.optInt("width", 0) * 1000 + v.optInt("height", 0)
                if (score > bestScore) { bestScore = score; best = v }
            }
            val b = best
            if (b != null) {
                return Triple(b.optString("url"), b.optInt("width", 0), b.optInt("height", 0))
            }
            return direct?.let { Triple(it, 0, 0) }
        }

        val title = (item.optJSONObject("caption")?.optString("text").orEmpty()
            .ifBlank { if (item.opt("caption") is String) item.optString("caption") else "" })
            .trim().ifBlank { "Instagram" }.take(120)
        val author = item.optJSONObject("user")?.optString("username").orEmpty()

        // 轮播（多图/混合）
        val carousel = item.optJSONArray("carousel_media")
        if (carousel != null && carousel.length() > 0) {
            val gallery = ArrayList<LumenExtractors.GalleryItem>()
            for (i in 0 until carousel.length()) {
                val node = carousel.optJSONObject(i) ?: continue
                val mediaType = node.optInt("media_type", 1)
                val img = pickImage(node)
                val vid = pickVideo(node)
                val w = node.optInt("original_width", 0).takeIf { it > 0 }
                val h = node.optInt("original_height", 0).takeIf { it > 0 }
                if (mediaType == 2 && vid != null) {
                    gallery.add(LumenExtractors.GalleryItem(
                        url = img ?: vid.first, headers = headers, type = "video",
                        motionUrl = vid.first, motionHeaders = headers,
                        width = vid.second.takeIf { it > 0 } ?: w, height = vid.third.takeIf { it > 0 } ?: h,
                        mime = "video/mp4", label = "视频 ${i + 1}"
                    ))
                } else if (img != null) {
                    gallery.add(LumenExtractors.GalleryItem(
                        url = img, headers = headers, type = "image",
                        width = w, height = h, mime = "image/jpeg", label = "图片 ${i + 1}"
                    ))
                }
            }
            if (gallery.isNotEmpty()) {
                return LumenExtractors.Result(
                    source = "instagram-api", sourceLabel = "Instagram", title = title, author = author,
                    width = gallery.first().width, height = gallery.first().height,
                    coverUrl = gallery.first().url, coverHeaders = headers,
                    kind = "gallery", engine = "gallery", gallery = gallery
                )
            }
        }

        val mediaType = item.optInt("media_type", 1)
        val img = pickImage(item)
        val vid = pickVideo(item)
        val w = item.optInt("original_width", 0).takeIf { it > 0 }
        val h = item.optInt("original_height", 0).takeIf { it > 0 }
        if (mediaType == 2 && vid != null) {
            val vw = vid.second.takeIf { it > 0 } ?: w
            val vh = vid.third.takeIf { it > 0 } ?: h
            val shortSide = if (vw != null && vh != null) minOf(vw, vh) else (vh ?: 0)
            val q = when {
                shortSide >= 2160 -> "4K"; shortSide >= 1440 -> "2K"; shortSide >= 1080 -> "1080P"
                shortSide >= 720 -> "720P"; shortSide >= 480 -> "480P"; else -> "原画"
            }
            return LumenExtractors.Result(
                source = "instagram-api", sourceLabel = "Instagram", title = title, author = author,
                width = vw, height = vh, coverUrl = img, coverHeaders = headers,
                kind = "video", engine = "native",
                candidates = listOf(LumenExtractors.Candidate(
                    url = vid.first, headers = headers, kind = "binary", label = q, quality = q,
                    width = vw, height = vh, mime = "video/mp4", container = "mp4", formatId = "ig-video"
                ))
            )
        }
        if (img != null) {
            return LumenExtractors.Result(
                source = "instagram-api", sourceLabel = "Instagram", title = title, author = author,
                width = w, height = h, coverUrl = img, coverHeaders = headers,
                kind = "gallery", engine = "gallery",
                gallery = listOf(LumenExtractors.GalleryItem(img, headers, "image", width = w, height = h, mime = "image/jpeg", label = "原图"))
            )
        }
        return null
    }

    // =========================================================================
    // YouTube（Innertube 直接解析，多客户端尝试）
    // =========================================================================
    private data class InnertubeClient(
        val name: String,
        val version: String,
        val key: String,
        val ua: String,
        val extra: Map<String, Any> = emptyMap()
    )

    private val YT_CLIENTS = listOf(
        InnertubeClient(
            "ANDROID_VR", "1.60.19", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12; en_US; Quest 3 Build/SQ3A.220605.009.A1; Cronet/127.0.6545.0)",
            mapOf("androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12",
                "deviceMake" to "Oculus", "deviceModel" to "Quest 3")
        ),
        InnertubeClient(
            "IOS", "19.45.4", "AIzaSyB-63vPrdThhKuerbB2N_l7Kwwcxj6yUAc",
            "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)",
            mapOf("deviceMake" to "Apple", "deviceModel" to "iPhone16,2", "osName" to "iPhone",
                "osVersion" to "18.1.0.22B83")
        ),
        InnertubeClient(
            "ANDROID", "19.44.38", "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w",
            "com.google.android.youtube/19.44.38 (Linux; U; Android 11) gzip",
            mapOf("androidSdkVersion" to 30, "osName" to "Android", "osVersion" to "11")
        ),
        InnertubeClient(
            "TVHTML5", "7.20241201.18.00", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
            mapOf("platform" to "TV", "osName" to "Tizen", "osVersion" to "6.0")
        ),
        InnertubeClient(
            "WEB", "2.20241202.07.00", "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            LumenExtractors.DESKTOP_UA,
            mapOf("platform" to "DESKTOP")
        )
    )

    fun youtubeVideoId(url: String): String? {
        val patterns = listOf(
            Regex("""[?&]v=([A-Za-z0-9_-]{11})"""),
            Regex("""youtu\.be/([A-Za-z0-9_-]{11})"""),
            Regex("""/(?:shorts|embed|live|v)/([A-Za-z0-9_-]{11})""")
        )
        for (p in patterns) {
            p.find(url)?.groupValues?.getOrNull(1)?.let { return it }
        }
        return null
    }

    private fun postJson(url: String, body: String, headers: Map<String, String>, timeoutMs: Int = 8000): LumenExtractors.HttpResult? {
        var current = url
        repeat(3) {
            val conn = try { NetworkProxy.openConnection(LumenExtractors.appContext, current) } catch (_: Throwable) { return null }
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs + 4000
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Accept", "application/json")
                // v3.37：不再手动声明 gzip（HttpURLConnection 不会自动解压手动设置的 Accept-Encoding，
                // 之前 Innertube 返回的 gzip 响应被当作文本解析，导致 YouTube 备用解析恒失败）
                conn.setRequestProperty("Accept-Encoding", "identity")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: return null
                    current = LumenExtractors.absolutize(current, loc)
                    conn.disconnect()
                    return@repeat
                }
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val bytes = runCatching {
                    stream?.use { s ->
                        val buf = java.io.ByteArrayOutputStream()
                        val tmp = ByteArray(16_384)
                        var total = 0
                        while (total < MAX_JSON) {
                            val n = s.read(tmp, 0, minOf(tmp.size, MAX_JSON - total))
                            if (n <= 0) break
                            buf.write(tmp, 0, n); total += n
                        }
                        buf.toByteArray()
                    } ?: ByteArray(0)
                }.getOrDefault(ByteArray(0))
                val encoding = conn.getHeaderField("Content-Encoding").orEmpty().lowercase()
                conn.disconnect()
                val decoded = if (encoding.contains("gzip") && bytes.isNotEmpty()) {
                    runCatching {
                        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                    }.getOrDefault(bytes)
                } else bytes
                return LumenExtractors.HttpResult(code, String(decoded, Charsets.UTF_8), emptyMap(), current)
            } catch (_: Throwable) {
                runCatching { conn.disconnect() }
                return null
            }
        }
        return null
    }

    /** 并行执行多条备用请求，谁先拿到可用结果就立即返回，避免逐个客户端超时拖慢解析。 */
    private fun <T : Any> raceTasks(tasks: List<() -> T?>, timeoutMs: Long): T? {
        if (tasks.isEmpty()) return null
        val pool = Executors.newFixedThreadPool(minOf(tasks.size, 4)) { r ->
            Thread(r, "du-fallback").apply { isDaemon = true }
        }
        val ref = AtomicReference<T?>()
        val done = CountDownLatch(1)
        val lock = Any()
        var pending = tasks.size
        tasks.forEach { task ->
            pool.execute {
                val v = runCatching { task() }.getOrNull()
                if (v != null && ref.compareAndSet(null, v)) done.countDown()
                synchronized(lock) {
                    pending -= 1
                    if (pending <= 0) done.countDown()
                }
            }
        }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        pool.shutdownNow()
        return ref.get()
    }

    private fun extractYoutubeFallback(url: String): LumenExtractors.Result? {
        val id = youtubeVideoId(url) ?: return null
        // 1) Innertube player API 多客户端并发尝试（总时限 7s）
        val clientTasks: List<() -> LumenExtractors.Result?> = YT_CLIENTS.map { client ->
            {
                val ctx = JSONObject()
                    .put("client", JSONObject()
                        .put("clientName", client.name)
                        .put("clientVersion", client.version)
                        .put("hl", "en")
                        .put("gl", "US")
                        .put("utcOffsetMinutes", 0)
                        .also { o -> client.extra.forEach { (k, v) -> o.put(k, v) } }
                    )
                    .put("user", JSONObject().put("lockedSafetyMode", false))
                    .put("request", JSONObject().put("useSsl", true))
                val body = JSONObject()
                    .put("context", ctx)
                    .put("videoId", id)
                    .put("contentCheckOk", true)
                    .put("racyCheckOk", true)
                    .toString()
                val endpoint = "https://www.youtube.com/youtubei/v1/player?key=${client.key}&prettyPrint=false"
                val headers = mapOf(
                    "User-Agent" to client.ua,
                    "X-YouTube-Client-Name" to clientIdNumber(client.name),
                    "X-YouTube-Client-Version" to client.version,
                    "Origin" to "https://www.youtube.com"
                )
                val res = postJson(endpoint, body, headers, timeoutMs = 6500)
                if (res == null || res.code !in 200..299 || res.body.isBlank()) null
                else runCatching { parseInnertubePlayer(res.body, id, client.ua) }.getOrNull()
            }
        }
        raceTasks(clientTasks, 7000)?.let { return it }
        // 2) 观看页/嵌入页内嵌的 ytInitialPlayerResponse（不依赖 POST /youtubei）
        runCatching { extractYoutubeHtml(id) }.getOrNull()?.let { return it }
        // 3) Piped 公共实例（并发，可用性不保证，失败即忽略）
        runCatching { tryPiped(id) }.getOrNull()?.let { return it }
        // 4) Invidious 公共实例（直接给直链，不需要解签）
        return tryInvidious(id)
    }

    /** 从观看页/嵌入页 HTML 中取出 ytInitialPlayerResponse 并复用统一解析。 */
    private fun extractYoutubeHtml(id: String): LumenExtractors.Result? {
        val headers = mapOf(
            "User-Agent" to LumenExtractors.DESKTOP_UA,
            "Accept" to "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        val pages = listOf(
            "https://www.youtube.com/watch?v=$id&hl=en&gl=US",
            "https://www.youtube.com/embed/$id?hl=en&gl=US"
        )
        val markers = listOf(
            Regex("""ytInitialPlayerResponse\s*=\s*\{"""),
            Regex(""""playerResponse"\s*:\s*\{""")
        )
        for (page in pages) {
            val r = runCatching {
                LumenExtractors.http(page, headers, connectMs = 4000, readMs = 6000, maxBytes = 2_600_000)
            }.getOrNull() ?: continue
            if (r.code !in 200..299 || r.body.isBlank()) continue
            val html = r.body
            for (re in markers) {
                val m = re.find(html) ?: continue
                val brace = html.indexOf('{', m.range.first)
                if (brace < 0) continue
                val objStr = extractBalancedObject(html, brace) ?: continue
                val parsed = runCatching {
                    parseInnertubePlayer(objStr, id, LumenExtractors.DESKTOP_UA)
                }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        return null
    }

    private fun extractBalancedObject(text: String, fromIndex: Int): String? {
        var i = fromIndex
        while (i < text.length && text[i].isWhitespace()) i++
        if (i >= text.length || text[i] != '{') return null
        val start = i
        var depth = 0
        var inStr = false
        var esc = false
        val limit = minOf(text.length, start + 3_000_000)
        while (i < limit) {
            val c = text[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        return null
    }

    private fun clientIdNumber(name: String): String = when (name) {
        "ANDROID" -> "3"
        "IOS" -> "5"
        "WEB" -> "1"
        "TVHTML5" -> "7"
        "ANDROID_VR" -> "28"
        else -> "1"
    }

    private fun tryPiped(id: String): LumenExtractors.Result? {
        val instances = listOf(
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.adminforge.de",
            "https://api.piped.private.coffee",
            "https://pipedapi.reallyaweso.me",
            "https://pipedapi.drgns.space",
            "https://pipedapi.leptons.xyz"
        )
        val headers = mapOf("User-Agent" to LumenExtractors.MOBILE_UA, "Accept" to "application/json")
        val tasks: List<() -> LumenExtractors.Result?> = instances.map { base ->
            {
                val r = runCatching {
                    LumenExtractors.http("$base/streams/$id", headers, connectMs = 3500, readMs = 4500, maxBytes = MAX_JSON)
                }.getOrNull()
                if (r == null || r.code !in 200..299 || r.body.isBlank()) null
                else parsePipedStreams(r.body, id, headers)
            }
        }
        return raceTasks(tasks, 4500)
    }

    private fun tryInvidious(id: String): LumenExtractors.Result? {
        val instances = listOf(
            "https://inv.nadeko.net",
            "https://invidious.nerdvpn.de",
            "https://yewtu.be",
            "https://iv.melmac.space",
            "https://invidious.f5.si"
        )
        val headers = mapOf("User-Agent" to LumenExtractors.MOBILE_UA, "Accept" to "application/json")
        val tasks: List<() -> LumenExtractors.Result?> = instances.map { base ->
            {
                val r = runCatching {
                    LumenExtractors.http("$base/api/v1/videos/$id", headers, connectMs = 3500, readMs = 5000, maxBytes = MAX_JSON)
                }.getOrNull()
                if (r == null || r.code !in 200..299 || r.body.isBlank()) null
                else parseInvidiousVideo(r.body, id, headers)
            }
        }
        return raceTasks(tasks, 5000)
    }

    internal fun parseInvidiousVideo(body: String, videoId: String, headers: Map<String, String>): LumenExtractors.Result? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val muxed = root.optJSONArray("formatStreams")
        val adaptive = root.optJSONArray("adaptiveFormats")
        data class F(val url: String, val mime: String, val w: Int, val h: Int, val bitrate: Int, val itag: Int, val container: String, val encoding: String)
        fun parse(v: JSONObject): F? {
            val u = v.optString("url").takeIf { it.startsWith("http") } ?: return null
            val type = v.optString("type")
            val mime = type.substringBefore(';').trim()
            val (w, h) = Regex("""(\d+)x(\d+)""").find(v.optString("resolution"))?.destructured?.let {
                (it.component1().toIntOrNull() ?: 0) to (it.component2().toIntOrNull() ?: 0)
            } ?: (0 to 0)
            val bitrate = v.optInt("bitrate", 0).let { if (it <= 0) v.optInt("bitrateAvg", 0) else it }
            return F(u, mime, w, h, bitrate, v.optInt("itag", 0), v.optString("container").ifBlank {
                if (mime.contains("webm")) "webm" else "mp4"
            }, (v.optString("encoding").trim() + " " + type))
        }
        val muxList = ArrayList<F>()
        muxed?.let { arr ->
            for (i in 0 until arr.length()) parse(arr.optJSONObject(i) ?: continue)?.let { muxList += it }
        }
        val videoOnly = ArrayList<F>()
        val audios = ArrayList<F>()
        adaptive?.let { arr ->
            for (i in 0 until arr.length()) {
                val f = parse(arr.optJSONObject(i) ?: continue) ?: continue
                if (f.mime.startsWith("audio/")) audios += f else if (f.mime.startsWith("video/")) videoOnly += f
            }
        }
        val bestAudio = audios.sortedWith(
            compareByDescending<F> { it.mime.contains("mp4", true) }.thenByDescending { it.bitrate }
        ).firstOrNull()
        val candidates = ArrayList<LumenExtractors.Candidate>()
        fun tier(shortSide: Int): String = when {
            shortSide >= 4320 -> "8K"; shortSide >= 2160 -> "4K"; shortSide >= 1440 -> "2K"
            shortSide >= 1080 -> "1080P"; shortSide >= 720 -> "720P"; shortSide >= 480 -> "480P"
            shortSide >= 360 -> "360P"; else -> "原画"
        }
        fun add(f: F, audio: F?) {
            val w = f.w.takeIf { it > 0 }
            val h = f.h.takeIf { it > 0 }
            val ss = if (w != null && h != null) minOf(w, h) else (h ?: 0)
            val q = tier(ss)
            val vcodec = when {
                f.encoding.contains("vp9", true) || f.encoding.contains("vp09", true) ||
                    f.mime.contains("vp9", true) || f.mime.contains("vp09", true) -> "vp9"
                f.encoding.contains("av1", true) || f.encoding.contains("av01", true) ||
                    f.mime.contains("av01", true) || f.mime.contains("av1", true) -> "av1"
                f.encoding.contains("avc", true) || f.encoding.contains("h264", true) ||
                    f.mime.contains("avc", true) || f.mime.contains("h264", true) -> "h264"
                else -> null
            }
            candidates.add(LumenExtractors.Candidate(
                url = f.url, headers = headers, kind = "binary", label = q, quality = q,
                width = w, height = h, mime = f.mime.ifBlank { "video/mp4" },
                bitrate = (f.bitrate / 1000).takeIf { it > 0 },
                audioUrl = audio?.url, audioHeaders = if (audio == null) emptyMap() else headers,
                audioMime = audio?.mime ?: if (audio == null) null else "audio/mp4",
                vcodec = vcodec, acodec = if (audio == null) null else "aac",
                container = f.container, formatId = "inv-$videoId-${f.itag}"
            ))
        }
        muxList.forEach { add(it, null) }
        if (bestAudio != null) videoOnly.forEach { add(it, bestAudio) }
        if (candidates.isEmpty()) return null
        val title = root.optString("title").ifBlank { "YouTube" }
        val author = root.optString("author").ifBlank { "YouTube" }
        return LumenExtractors.Result(
            source = "youtube-invidious", sourceLabel = "YouTube", title = title, author = author,
            duration = root.optLong("lengthSeconds", 0).takeIf { it > 0 }?.toDouble(),
            coverUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            coverHeaders = mapOf("User-Agent" to LumenExtractors.MOBILE_UA),
            kind = "video", engine = "native",
            candidates = candidates.sortedByDescending { c ->
                (((c.width ?: 0).coerceAtMost(c.height ?: 0)) * 10000) + (c.bitrate ?: 0)
            }
        )
    }

    internal fun parsePipedStreams(body: String, videoId: String, headers: Map<String, String>): LumenExtractors.Result? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val videoStreams = root.optJSONArray("videoStreams") ?: return null
        val audioStreams = root.optJSONArray("audioStreams")
        var bestAudio: JSONObject? = null
        var bestAudioScore = -1
        if (audioStreams != null) {
            for (i in 0 until audioStreams.length()) {
                val a = audioStreams.optJSONObject(i) ?: continue
                val u = a.optString("url")
                if (!u.startsWith("http")) continue
                val mime = a.optString("mimeType")
                val isMp4 = mime.contains("mp4", true)
                val score = (if (isMp4) 1_000_000 else 0) + a.optInt("bitrate", 0)
                if (score > bestAudioScore) { bestAudioScore = score; bestAudio = a }
            }
        }
        data class VS(val o: JSONObject, val url: String, val w: Int, val h: Int, val muxed: Boolean, val mime: String)
        val list = ArrayList<VS>()
        for (i in 0 until videoStreams.length()) {
            val v = videoStreams.optJSONObject(i) ?: continue
            val u = v.optString("url")
            if (!u.startsWith("http")) continue
            val mime = v.optString("mimeType").substringBefore(';')
            val muxed = v.optBoolean("videoOnly", false).not()
            list.add(VS(v, u, v.optInt("width", 0), v.optInt("height", 0), muxed, mime))
        }
        if (list.isEmpty()) return null
        val candidates = ArrayList<LumenExtractors.Candidate>()
        val bestPerTier = LinkedHashMap<String, VS>()
        list.filter { it.muxed }.forEach { v ->
            val key = "mux:${v.h}"
            val cur = bestPerTier[key]
            if (cur == null || v.o.optInt("bitrate", 0) > cur.o.optInt("bitrate", 0)) bestPerTier[key] = v
        }
        list.filter { !it.muxed }.forEach { v ->
            val shortSide = if (v.w > 0 && v.h > 0) minOf(v.w, v.h) else v.h
            val key = "vo:$shortSide:${v.mime}"
            val cur = bestPerTier[key]
            if (cur == null || v.o.optInt("bitrate", 0) > cur.o.optInt("bitrate", 0)) bestPerTier[key] = v
        }
        val audioUrl = bestAudio?.optString("url")?.takeIf { it.startsWith("http") }
        val audioMime = bestAudio?.optString("mimeType")?.substringBefore(';') ?: "audio/mp4"
        bestPerTier.values.forEach { v ->
            val w = v.w.takeIf { it > 0 }
            val h = v.h.takeIf { it > 0 }
            val shortSide = if (w != null && h != null) minOf(w, h) else (h ?: 0)
            val q = when {
                shortSide >= 4320 -> "8K"; shortSide >= 2160 -> "4K"; shortSide >= 1440 -> "2K"
                shortSide >= 1080 -> "1080P"; shortSide >= 720 -> "720P"; shortSide >= 480 -> "480P"
                shortSide >= 360 -> "360P"; else -> "原画"
            }
            val muxed = v.muxed
            if (!muxed && audioUrl == null) return@forEach
            val codecs = v.o.optString("codecs").lowercase()
            val vcodec = when {
                codecs.contains("av01") || codecs.contains("av1") -> "av1"
                codecs.contains("vp9") || codecs.contains("vp09") -> "vp9"
                codecs.contains("avc") || codecs.contains("h264") -> "h264"
                else -> null
            }
            val container = if (v.mime.contains("webm", true)) "webm" else "mp4"
            candidates.add(LumenExtractors.Candidate(
                url = v.url, headers = headers, kind = "binary", label = q, quality = q,
                width = w, height = h, mime = v.mime.ifBlank { "video/mp4" },
                bitrate = (v.o.optInt("bitrate", 0) / 1000).takeIf { it > 0 },
                audioUrl = if (muxed) null else audioUrl,
                audioHeaders = if (muxed || audioUrl == null) emptyMap() else headers,
                audioMime = if (muxed) null else audioMime,
                vcodec = vcodec, acodec = if (muxed) null else "aac", container = container,
                fps = v.o.optInt("fps", 0).takeIf { it > 0 }?.toDouble(),
                formatId = "piped-${v.o.optInt("itag", 0)}-$shortSide"
            ))
        }
        if (candidates.isEmpty()) return null
        val title = root.optString("title").ifBlank { "YouTube" }
        val uploader = root.optString("uploader").ifBlank { root.optString("uploaderName") }
        val cover = root.optString("thumbnailUrl").takeIf { it.startsWith("http") }
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        return LumenExtractors.Result(
            source = "youtube-piped", sourceLabel = "YouTube", title = title, author = uploader,
            duration = root.optLong("duration", 0).takeIf { it > 0 }?.toDouble(),
            coverUrl = cover, coverHeaders = mapOf("User-Agent" to LumenExtractors.MOBILE_UA),
            kind = "video", engine = "native",
            candidates = candidates.sortedByDescending { c ->
                ((c.width ?: 0).coerceAtMost(c.height ?: 0) * 10000) + (c.bitrate ?: 0)
            }
        )
    }

    internal fun parseInnertubePlayer(body: String, videoId: String, clientUa: String): LumenExtractors.Result? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val status = root.optJSONObject("playabilityStatus")?.optString("status")
        if (!status.isNullOrBlank() && status != "OK") return null
        val sd = root.optJSONObject("streamingData") ?: return null
        val vd = root.optJSONObject("videoDetails")
        val title = vd?.optString("title").orEmpty().ifBlank { "YouTube" }
        val author = vd?.optString("author").orEmpty()
        val duration = vd?.optString("lengthSeconds")?.toDoubleOrNull()?.takeIf { it > 0 }
        val headers = mapOf("User-Agent" to clientUa, "Accept" to "*/*")

        data class Fmt(
            val url: String, val mime: String, val w: Int, val h: Int, val fps: Int,
            val bitrate: Int, val itag: Int, val vcodec: String?, val container: String,
            val audioOnly: Boolean
        )

        fun vcodecOf(codecs: String): String? {
            val c = codecs.lowercase()
            return when {
                c.contains("av01") || c.contains("av1") -> "av1"
                c.contains("vp9") || c.contains("vp09") -> "vp9"
                c.contains("avc") || c.contains("h264") -> "h264"
                else -> null
            }
        }

        fun fmtOf(o: JSONObject): Fmt? {
            if (o.optString("signatureCipher").isNotBlank()) return null // 需 JS 解签的格式无法直接播放，跳过
            val u = o.optString("url")
            if (!u.startsWith("http")) return null // 无直链（只有 cipher）的格式无法在无 JS 环境直接解签，跳过
            val mimeFull = o.optString("mimeType")
            val mime = mimeFull.substringBefore(';').trim()
            if (!mime.startsWith("video/") && !mime.startsWith("audio/")) return null
            val codecs = Regex("""codecs="([^"]+)"""").find(mimeFull)?.groupValues?.getOrNull(1).orEmpty()
            val container = if (mime.contains("webm", true)) "webm" else "mp4"
            val audioOnly = mime.startsWith("audio/")
            return Fmt(
                url = u, mime = mime,
                w = o.optInt("width", 0), h = o.optInt("height", 0),
                fps = o.optInt("fps", 0), bitrate = o.optInt("bitrate", 0),
                itag = o.optInt("itag", 0),
                vcodec = if (audioOnly) null else vcodecOf(codecs),
                container = container, audioOnly = audioOnly
            )
        }

        val muxed = ArrayList<Fmt>()
        val videoOnly = ArrayList<Fmt>()
        val audios = ArrayList<Fmt>()
        sd.optJSONArray("formats")?.let { arr ->
            for (i in 0 until arr.length()) fmtOf(arr.optJSONObject(i) ?: continue)?.let {
                if (it.audioOnly) audios.add(it) else muxed.add(it)
            }
        }
        sd.optJSONArray("adaptiveFormats")?.let { arr ->
            for (i in 0 until arr.length()) fmtOf(arr.optJSONObject(i) ?: continue)?.let {
                if (it.audioOnly) audios.add(it) else videoOnly.add(it)
            }
        }
        val bestAudio = audios.sortedWith(
            compareByDescending<Fmt> { it.mime.contains("mp4", true) }.thenByDescending { it.bitrate }
        ).firstOrNull()
        val bestAudioCodec = bestAudio?.let { if (it.mime.contains("webm", true)) "opus" else "aac" }

        val candidates = ArrayList<LumenExtractors.Candidate>()
        data class TierKey(val shortSide: Int, val container: String)
        val keepMuxed = LinkedHashMap<TierKey, Fmt>()
        muxed.forEach { f ->
            val ss = if (f.w > 0 && f.h > 0) minOf(f.w, f.h) else f.h
            val k = TierKey(ss, f.container)
            val cur = keepMuxed[k]
            if (cur == null || f.bitrate > cur.bitrate) keepMuxed[k] = f
        }
        val keepVo = LinkedHashMap<TierKey, Fmt>()
        videoOnly.forEach { f ->
            val ss = if (f.w > 0 && f.h > 0) minOf(f.w, f.h) else f.h
            val k = TierKey(ss, f.container)
            val cur = keepVo[k]
            if (cur == null || f.bitrate > cur.bitrate) keepVo[k] = f
        }
        fun qualityOf(shortSide: Int): String = when {
            shortSide >= 4320 -> "8K"; shortSide >= 2160 -> "4K"; shortSide >= 1440 -> "2K"
            shortSide >= 1080 -> "1080P"; shortSide >= 720 -> "720P"; shortSide >= 480 -> "480P"
            shortSide >= 360 -> "360P"; shortSide > 0 -> "${shortSide}P"; else -> "原画"
        }
        keepMuxed.values.forEach { f ->
            val ss = if (f.w > 0 && f.h > 0) minOf(f.w, f.h) else f.h
            val q = qualityOf(ss)
            candidates.add(LumenExtractors.Candidate(
                url = f.url, headers = headers, kind = "binary", label = q, quality = q,
                width = f.w.takeIf { it > 0 }, height = f.h.takeIf { it > 0 },
                mime = f.mime, bitrate = (f.bitrate / 1000).takeIf { it > 0 },
                vcodec = f.vcodec, acodec = "aac", container = f.container,
                fps = f.fps.takeIf { it > 0 }?.toDouble(),
                formatId = "yt-$videoId-${f.itag}-mux"
            ))
        }
        if (bestAudio != null) {
            keepVo.values.forEach { f ->
                val ss = if (f.w > 0 && f.h > 0) minOf(f.w, f.h) else f.h
                val q = qualityOf(ss)
                candidates.add(LumenExtractors.Candidate(
                    url = f.url, headers = headers, kind = "binary", label = q, quality = q,
                    width = f.w.takeIf { it > 0 }, height = f.h.takeIf { it > 0 },
                    mime = f.mime, bitrate = (f.bitrate / 1000).takeIf { it > 0 },
                    audioUrl = bestAudio.url, audioHeaders = headers, audioMime = bestAudio.mime,
                    vcodec = f.vcodec, acodec = bestAudioCodec, container = f.container,
                    fps = f.fps.takeIf { it > 0 }?.toDouble(),
                    formatId = "yt-$videoId-${f.itag}-vo"
                ))
            }
        }
        // HLS manifest support for YouTube livestreams or HLS-only clients (e.g. iOS)
        val hlsUrl = sd.optString("hlsManifestUrl").takeIf { it.startsWith("http") }
        if (hlsUrl != null) {
            candidates.add(LumenExtractors.Candidate(
                url = hlsUrl, headers = headers, kind = "hls", label = "HLS 自适应", quality = "自动",
                mime = "application/vnd.apple.mpegurl", container = "hls",
                formatId = "yt-$videoId-hls"
            ))
        }
        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedByDescending { c ->
            (((c.width ?: 0).coerceAtMost(c.height ?: 0)) * 10000) + (c.bitrate ?: 0)
        }
        val first = sorted.first()
        return LumenExtractors.Result(
            source = "youtube-innertube", sourceLabel = "YouTube", title = title, author = author,
            duration = duration,
            coverUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            coverHeaders = mapOf("User-Agent" to LumenExtractors.MOBILE_UA),
            kind = if (first.kind == "hls") "hls" else "video",
            engine = if (first.kind == "hls") "hls.js" else "native",
            candidates = sorted
        )
    }
}
