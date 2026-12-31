package com.duplayer.app.data

import android.content.Context
import com.duplayer.app.data.manifest.MediaManifest
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * v3.26：在线视频解析层（重写）。
 *
 * 解析链：直链 → 哔哩哔哩(WBI/多端点/多档) → 抖音官方嵌入 → 小红书 → 微博 →
 *        快手 → 西瓜/头条 → 通用网页（<video>/JSON-LD/内联状态/多档地址）。
 *
 * v3.26 关键修复：
 *  - B 站：WBI 签名 + buvid3 Cookie + wbi/view、wbi/playurl 多端点回退，
 *    修复「解析不到哔哩哔哩视频源」；按 accept_quality 取最高几档，每档独立
 *    生成可切换候选；dash 无 durl 时给出 video-only 候选兜底。
 *  - 新增小红书、微博、西瓜/头条等站点特化提取与站点专属请求头。
 *  - 通用页面可提取多档地址，前端画质选择器可自主切换。
 *  - 站点识别接入 yt-dlp 最新支持站点清单（更新 yt-dlp 后覆盖面同步扩大）。
 *
 * 纯 JVM 同步实现（服务端线程调用），不依赖协程与三方库。
 * 所有候选流地址只登记进 LumenServer 的不透明 token，不暴露给页面、不落盘。
 */
object LumenExtractors {

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val MAX_HTML = 2_000_000

    /** 由 LumenServer 注入：本机 Application Context 与 yt-dlp 站点识别。 */
    @Volatile var appContext: Context? = null
    @Volatile var siteProvider: (String) -> Boolean = { false }

    class ExtractException(
        val code: String,
        message: String,
        val hint: String,
        val status: Int = 400,
        val rawDetail: String = ""
    ) : Exception(message)

    data class Candidate(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val kind: String = "binary",       // binary | hls
        val label: String? = null,
        val quality: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val size: Long? = null,
        val mime: String? = null,
        val bitrate: Int? = null,
        val backups: List<String> = emptyList(),  // v3.27：主源 4xx/5xx 时代理自动切换
        val audioUrl: String? = null,             // 高画质 DASH 分离音轨，单一播放器合并
        val audioHeaders: Map<String, String> = emptyMap(),
        val audioMime: String? = null,
        // v3.35：真实编码/封装/帧率由提取器透传，用于统一排序与画质说明；缺失保持 null，不伪造
        val vcodec: String? = null,
        val acodec: String? = null,
        val container: String? = null,
        val fps: Double? = null,
        val formatId: String? = null,
        val compatibility: String? = null
    )

    data class GalleryItem(
        val url: String,
        val headers: Map<String, String> = emptyMap(),
        val type: String = "image",        // image | live_photo | video
        val motionUrl: String? = null,
        val motionHeaders: Map<String, String> = emptyMap(),
        val width: Int? = null,
        val height: Int? = null,
        val mime: String? = null,
        val label: String? = null
    )

    data class Part(val index: Int, val title: String, val cid: Long? = null)

    data class Result(
        val source: String,
        val sourceLabel: String,
        val title: String,
        val author: String = "",
        val duration: Double? = null,
        val width: Int? = null,
        val height: Int? = null,
        val coverUrl: String? = null,
        val coverHeaders: Map<String, String> = emptyMap(),
        val kind: String = "video",        // video | hls | embed | gallery
        val engine: String = "native",     // native | hls.js | embed | gallery
        val candidates: List<Candidate> = emptyList(),
        val embedUrl: String? = null,
        val parts: List<Part> = emptyList(),
        val selectedPart: Int? = null,
        val gallery: List<GalleryItem> = emptyList(),
        val bgmUrl: String? = null,
        val bgmHeaders: Map<String, String> = emptyMap(),
        /** v3.34 统一清单；非空时 LumenServer 按 ManifestJson 输出质量选项与诊断。 */
        val manifest: MediaManifest? = null
    )

    // ------------------------------------------------------------------ 入口
    fun extractBlocking(rawText: String, part: Int? = null): Pair<Result, String> {
        val text = rawText.trim()
        if (text.isEmpty()) throw badInput("先粘贴一条视频链接，也可以直接粘贴整段分享文案")
        val url = extractUrl(text) ?: throw badInput("没有识别到有效链接，请粘贴完整的 http/https 视频链接")
        val normalized = normalizeUrl(url)
        val host = hostOf(normalized)
        val result: Result = when {
            directMediaKind(normalized) != null -> runCatching { extractDirect(normalized) }
                .getOrNull() ?: dispatchPage(normalized, host, part)
            isBilibiliHost(host) -> nativeThenYtDlp(normalized, part) { extractBilibili(it, part) }
            isDouyinHost(host) -> extractDouyin(normalized)
            isXiaohongshuHost(host) -> nativeThenYtDlp(normalized, part) { extractXiaohongshu(it) }
            isWeiboHost(host) -> nativeThenYtDlp(normalized, part) { extractWeibo(it) }
            isKuaishouHost(host) -> nativeThenYtDlp(normalized, part) { extractKuaishou(it) }
            isIxiguaHost(host) -> genericThenYtDlp(normalized, host, part)
            ytDlpFirst(host) -> ytDlpThenGeneric(normalized, host, part)
            else -> genericThenYtDlp(normalized, host, part)
        }
        // v3.34：绝不「第一个提取器返回东西就结束」——主结果 + 平台补全 + 通用补全
        // 全部作为采集来源，经稳定身份去重、Range 探测校验、统一排序后合成一份清单。
        val merged = completeAndMerge(result, normalized, host, part)
        val titled = if (merged.title.isBlank()) merged.copy(title = "在线视频")
        else merged.copy(title = merged.title.trim().take(180))
        // v3.37：统一清单编译后若既没有可播候选也没有图文条目，明确报错而不是返回空清单
        // （空清单曾被会话缓存 5 分钟，导致「缓存命中但无视频流」的错误页反复出现）。
        if (!titled.hasPlayableMedia()) {
            throw ExtractException(
                "NO_MEDIA",
                "没有找到可播放的视频流",
                "已尝试 yt-dlp、备用解析引擎与网页提取；该内容可能需要登录、受地区限制或站点已改版，换一个片源试试。",
                422
            )
        }
        return titled to normalized
    }

    /** 平台补全解析器不再是「异常兜底」，而是与 yt-dlp 主提取并列的一路来源。 */
    private fun completeAndMerge(
        result: Result, url: String, host: String, part: Int?
    ): Result {
        // 官方嵌入回退（如抖音 embed）不进入视频/图文合并，避免被空清单覆写
        if (result.kind == "embed" && !result.embedUrl.isNullOrBlank()) return result
        val ctx = appContext ?: return result
        val extras = ArrayList<Pair<String, Result?>>()
        val h = host.lowercase()
        try {
            when {
                YtDlpEngine.isInstagramHost(h) -> {
                    val igExtra = runCatching { MediaCarouselExtractor.extractInstagram(url) }.getOrNull()
                    // 若主结果已拿到 Instagram 视频流，丢弃仅含单张封面图的补全结果，防止单视频误变 mixed
                    val posterOnly = result.candidates.isNotEmpty() && igExtra != null &&
                        igExtra.candidates.isEmpty() && igExtra.gallery.size <= 1 &&
                        igExtra.gallery.all { it.type == "image" }
                    if (igExtra != null && !posterOnly) extras += "instagram-completion" to igExtra
                }
                YtDlpEngine.isTikTokHost(h) ->
                    extras += "tiktok-completion" to runCatching { MediaCarouselExtractor.extractTikTok(url) }.getOrNull()
                YtDlpEngine.isTwitterHost(h) ->
                    extras += "twitter-completion" to runCatching { MediaCarouselExtractor.extractTwitter(url) }.getOrNull()
                isDouyinHost(h) ->
                    extras += "douyin-completion" to runCatching { extractDouyinNative(url) }.getOrNull()
                YtDlpEngine.isYoutubeHost(h) ->
                    if (result.candidates.isEmpty() || result.manifest == null) {
                        extras += "youtube-completion" to runCatching { FallbackExtractors.tryExtract(url, host) }.getOrNull()
                    }
                isXiaohongshuHost(h) ->
                    if (result.candidates.isEmpty() && result.gallery.isEmpty()) {
                        extras += "xiaohongshu-completion" to runCatching { extractXiaohongshu(url) }.getOrNull()
                    }
            }
            // v3.37：只有主结果既无视频候选、也无图文内容时才做通用补全；
            // 避免把 Live 实况/伴音流误当普通视频混入已成功的图文结果。
            if (result.candidates.isEmpty() && result.gallery.isEmpty()) {
                if (!isBilibiliHost(h))
                    extras += "generic-completion" to runCatching { extractGeneric(url, host) }.getOrNull()
            }
        } catch (_: Throwable) { /* 补全失败不影响主结果 */ }
        // v3.36：主结果已完成统一清单编译且没有新的补全来源时，直接返回，避免重复 Range 探测拖慢解析。
        val usableExtras = extras.filter { it.second != null }
        if (usableExtras.isEmpty() && result.manifest != null && result.candidates.isNotEmpty()) return result
        // 即使没有可用的补全来源，也必须经过统一清单：Range 探测、合并去重、真实分辨率排序。
        return runCatching {
            ManifestBridge.merge(
                result, usableExtras, ctx,
                resolverUsed = result.source.ifBlank { "composite" },
                proxyPath = NetworkProxy.currentSelectedPath()?.masked
                    ?: NetworkProxy.effectiveYtDlpProxy(ctx)?.let { runCatching { NetworkProxy.parseProxyUrl(it)?.maskedUrl() }.getOrNull() }
                    ?: "直连 / TUN",
                ytDlpVersion = YtDlpEngine.installedVersion(ctx)
            )
        }.getOrDefault(result)
    }

    fun badInput(message: String, hint: String = "检查链接后重试，或换一个片源。"): ExtractException =
        ExtractException("BAD_INPUT", message, hint, 400)

    private fun dispatchPage(url: String, host: String, part: Int?): Result = try {
        extractGeneric(url, host)
    } catch (e: ExtractException) {
        if (e.code == "BAD_INPUT") throw e
        try { extractYtDlp(url, part) } catch (yt: ExtractException) {
            runCatching { FallbackExtractors.tryExtract(url, host) }.getOrNull()?.let { return it }
            if (yt.code != "UNSUPPORTED_SITE" && yt.code != "ENGINE_INIT_FAILED" &&
                yt.code != "ENGINE_BROKEN") throw yt
            throw ExtractException(
                e.code,
                e.message ?: "这个链接暂时解析不了",
                "已尝试网页探测、yt-dlp 与备用解析引擎。仅支持公开内容；该站点可能需要登录、已改版或使用了加密流。",
                e.status
            )
        }
    }

    // -------------------------------------------------------------- v3.29 真 yt-dlp 调度
    private fun ytDlpFirst(host: String): Boolean {
        val h = host.lowercase().removePrefix("www.")
        val fixed = listOf(
            "youtube.com", "youtu.be", "youtube-nocookie.com", "x.com", "twitter.com", "t.co",
            "vxtwitter.com", "fxtwitter.com", "instagram.com", "instagr.am",
            "tiktok.com", "vimeo.com", "facebook.com", "fb.watch", "fb.com",
            "twitch.tv", "reddit.com", "redd.it", "dailymotion.com", "dai.ly",
            "soundcloud.com", "linkedin.com", "pinterest.com", "pin.it",
            "threads.net", "threads.com", "snapchat.com", "rumble.com",
            "odysee.com", "bitchute.com", "streamable.com", "imgur.com",
            "giphy.com", "nicovideo.jp", "nico.ms", "kick.com", "bandcamp.com",
            "mixcloud.com", "ted.com", "archive.org", "vk.com", "vkvideo.ru",
            "ok.ru", "bilibili.tv", "twitcasting.tv", "openrec.tv", "fc2.com"
        )
        return fixed.any { h == it || h.endsWith(".$it") } || siteProvider(host)
    }

    private fun extractYtDlp(url: String, part: Int?): Result {
        val ctx = appContext ?: throw ExtractException(
            "ENGINE_INIT_FAILED", "yt-dlp 引擎尚未就绪",
            "重新进入在线视频页后再试一次。", 500
        )
        return YtDlpEngine.extract(ctx, url, part)
    }

    private fun nativeThenYtDlp(url: String, part: Int?, native: (String) -> Result): Result {
        val nativeErr: ExtractException = try {
            return native(url)
        } catch (e: ExtractException) {
            if (e.code == "BAD_INPUT") throw e
            e
        } catch (t: Throwable) {
            ExtractException("UPSTREAM_ERROR", "站点解析失败：${t.message ?: "网络异常"}", "检查网络后重试。", 502)
        }
        val ytErr: ExtractException = try {
            return extractYtDlp(url, part)
        } catch (e: ExtractException) {
            e
        }
        if (ytErr.code != "UNSUPPORTED_SITE" && ytErr.code != "ENGINE_INIT_FAILED" &&
            ytErr.code != "ENGINE_BROKEN") throw ytErr
        throw nativeErr
    }

    private fun genericThenYtDlp(url: String, host: String, part: Int?): Result {
        val genErr: ExtractException = try {
            return extractGeneric(url, host)
        } catch (e: ExtractException) {
            if (e.code == "BAD_INPUT") throw e
            e
        }
        val ytErr: ExtractException = try {
            return extractYtDlp(url, part)
        } catch (e: ExtractException) {
            e
        }
        runCatching { FallbackExtractors.tryExtract(url, host) }.getOrNull()?.let { return it }
        if (ytErr.code != "UNSUPPORTED_SITE" && ytErr.code != "ENGINE_INIT_FAILED" &&
            ytErr.code != "ENGINE_BROKEN") throw ytErr
        throw ExtractException(
            genErr.code,
            ytErr.message?.takeIf { it.isNotBlank() && it != "yt-dlp 解析失败" } ?: genErr.message ?: "这个链接暂时解析不了",
            "已尝试网页探测、yt-dlp 与备用解析引擎。该站点可能需要登录、已改版或使用了加密流；可换一个公开片源重试。",
            genErr.status
        )
    }

    /** v3.37：结果必须真的含有可播放视频候选或图文条目（embed 除外），否则不能当成功结果返回/缓存。 */
    private fun Result.hasPlayableMedia(): Boolean {
        if (kind == "embed" && !embedUrl.isNullOrBlank()) return true
        if (candidates.isNotEmpty() || gallery.isNotEmpty()) return true
        val m = manifest
        if (m != null && (m.videoCandidates.isNotEmpty() || m.galleryItems.isNotEmpty())) return true
        return false
    }

    private fun ytDlpThenGeneric(url: String, host: String, part: Int?): Result {
        val h = host.lowercase()
        // TikTok 图文模式（/photo/）直接优先走图文轮播解析
        if (YtDlpEngine.isTikTokHost(h) && url.contains("/photo/", ignoreCase = true)) {
            runCatching { MediaCarouselExtractor.extractTikTok(url) }.getOrNull()?.let { return it }
        }
        val ytErr: ExtractException = try {
            return extractYtDlp(url, part)
        } catch (e: ExtractException) {
            if (e.code == "BAD_INPUT") throw e
            e
        }
        // v3.36：yt-dlp 失败（引擎不可用 / 客户端失效 / 站点风控）时，
        // 先用不依赖 yt-dlp 的平台备用引擎（X/Twitter、Instagram、TikTok、YouTube Innertube/Piped），
        // 再走通用网页提取；全部失败才抛回 yt-dlp 的明确失败原因。
        runCatching { FallbackExtractors.tryExtract(url, host) }.getOrNull()?.let { if (it.hasPlayableMedia()) return it }
        try {
            val generic = extractGeneric(url, host)
            if (generic.hasPlayableMedia()) return generic
        } catch (_: Throwable) { /* 保留 yt-dlp 的明确失败原因 */ }
        throw ytErr
    }

    // -------------------------------------------------------------- URL 规范化
    private val URL_RE = Regex("""https?://[^\s"'<>）)】\]，,。；;]+""", RegexOption.IGNORE_CASE)

    fun extractUrl(raw: String): String? {
        val t = raw.replace("\\u002F", "/").replace("\\/", "/")
        val m = URL_RE.find(t) ?: return null
        return m.value.trimEnd('"', '\'', ',', '，', '。', ';', '；', '、')
    }

    fun normalizeUrl(u: String): String {
        var s = u.replace("&amp;", "&").replace("\\u0026", "&")
        runCatching {
            val url = URL(s)
            if (url.protocol !in setOf("http", "https")) throw IllegalArgumentException()
            val q = url.query
            if (q.isNullOrEmpty()) return@runCatching
            val kept = q.split("&").filterNot { p ->
                val k = p.substringBefore('=').lowercase()
                k.startsWith("utm_") || k in setOf(
                    "spm_id_from", "from_source", "share_source", "share_medium",
                    "share_plat", "share_tag", "share_session_id", "bbid", "unique_k",
                    "vd_source", "share_times", "fbclid", "igshid", "si"
                )
            }
            val rebuilt = StringBuilder(url.protocol).append("://").append(url.authority).append(url.path)
            if (kept.isNotEmpty()) rebuilt.append('?').append(kept.joinToString("&"))
            if (url.ref != null) rebuilt.append('#').append(url.ref)
            s = rebuilt.toString()
        }
        return s
    }

    fun hostOf(u: String): String = runCatching { URL(u).host.lowercase() }.getOrDefault("")

    private fun isBilibiliHost(h: String) =
        h == "bilibili.com" || h.endsWith(".bilibili.com") || h == "b23.tv" || h.endsWith(".b23.tv")

    private fun isDouyinHost(h: String) =
        h.contains("douyin") || h.contains("iesdouyin") || h.contains("snssdk") || h == "v.douyin.com"

    private fun isKuaishouHost(h: String) =
        h.contains("kuaishou") || h.contains("gifshow") || h.contains("chenzhong")

    private fun isXiaohongshuHost(h: String) =
        h.contains("xiaohongshu") || h.contains("xhscdn") || h == "xhslink.com" || h.endsWith(".xhslink.com")

    private fun isWeiboHost(h: String) =
        h.contains("weibo.com") || h.contains("weibo.cn") || h == "t.cn"

    private fun isIxiguaHost(h: String) =
        h.contains("ixigua") || h.contains("toutiao") || h.contains("snssdk")

    fun sourceLabel(host: String): String = when {
        isBilibiliHost(host) -> "哔哩哔哩"
        isDouyinHost(host) -> "抖音"
        isKuaishouHost(host) -> "快手"
        isXiaohongshuHost(host) -> "小红书"
        isWeiboHost(host) -> "微博"
        isIxiguaHost(host) -> "西瓜视频"
        host.contains("zhihu") -> "知乎"
        host.contains("youtube") || host.contains("youtu.be") -> "YouTube"
        host.contains("tiktok") -> "TikTok"
        host.contains("instagram") -> "Instagram"
        host.contains("twitter.com") || host == "x.com" || host.endsWith(".x.com") -> "X"
        host.contains("vimeo") -> "Vimeo"
        host.contains("facebook") || host.contains("fb.watch") -> "Facebook"
        host.contains("twitch") -> "Twitch"
        host.contains("reddit") || host.contains("redd.it") -> "Reddit"
        host.contains("dailymotion") || host == "dai.ly" -> "Dailymotion"
        host.contains("nicovideo") || host == "nico.ms" -> "NicoNico"
        host.contains("kick.com") -> "Kick"
        host.contains("soundcloud") -> "SoundCloud"
        host.contains("pinterest") || host == "pin.it" -> "Pinterest"
        host.contains("threads.") -> "Threads"
        host.contains("rumble.com") -> "Rumble"
        host.contains("odysee.com") -> "Odysee"
        host.contains("streamable.com") -> "Streamable"
        host.contains("vk.com") || host.contains("vkvideo") -> "VK"
        host.contains("qq.com") -> "腾讯视频"
        host.contains("youku") -> "优酷"
        host.contains("iqiyi") -> "爱奇艺"
        host.contains("mgtv") -> "芒果TV"
        host.contains("bilibili") -> "哔哩哔哩"
        host.isNotEmpty() -> host
        else -> "网页视频"
    }

    fun directMediaKind(u: String): String? {
        val path = runCatching { URL(u).path.lowercase() }.getOrDefault(u.lowercase())
        return when {
            path.contains(".m3u8") -> "hls"
            path.contains(".mp4") || path.contains(".webm") || path.contains(".mov") ||
                path.contains(".mkv") || path.contains(".flv") || path.contains(".m4v") ||
                path.contains(".ts") || path.contains(".mpd") -> "binary"
            path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") ||
                path.endsWith(".webp") || path.endsWith(".avif") || path.endsWith(".heic") ||
                path.endsWith(".gif") -> "image"
            else -> null
        }
    }

    // -------------------------------------------------------------- HTTP 工具
    data class HttpResult(val code: Int, val body: String, val headers: Map<String, String>, val finalUrl: String)

    fun http(
        url: String,
        headers: Map<String, String> = emptyMap(),
        method: String = "GET",
        connectMs: Int = 10_000,
        readMs: Int = 15_000,
        maxBytes: Int = MAX_HTML
    ): HttpResult {
        var current = url
        repeat(5) {
            val conn = NetworkProxy.openConnection(appContext, current)
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Connection", "keep-alive")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val code = conn.responseCode
            if (code in 301..308) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return HttpResult(code, "", emptyMap(), current)
                current = absolutize(current, loc)
                return@repeat
            }
            val hs = HashMap<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v.isNotEmpty()) hs[k.lowercase()] = v.joinToString("; ")
            }
            if (method == "HEAD") {
                conn.disconnect()
                return HttpResult(code, "", hs, current)
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = try {
                val buf = java.io.ByteArrayOutputStream()
                stream?.use { input ->
                    val tmp = ByteArray(16_384)
                    var read = 0
                    while (read < maxBytes) {
                        val n = input.read(tmp, 0, minOf(tmp.size, maxBytes - read))
                        if (n <= 0) break
                        buf.write(tmp, 0, n)
                        read += n
                    }
                }
                buf.toByteArray()
            } catch (_: Throwable) { ByteArray(0) }
            conn.disconnect()
            return HttpResult(code, String(bytes, Charsets.UTF_8), hs, current)
        }
        throw ExtractException("UPSTREAM_TIMEOUT", "视频站点连续重定向", "换一个链接重试。", 502)
    }

    fun absolutize(base: String, ref: String): String = runCatching {
        if (ref.startsWith("//")) "${URL(base).protocol}:$ref"
        else URL(URL(base), ref).toString()
    }.getOrDefault(ref)

    private fun unescape(s: String): String = s
        .replace("\\u002F", "/").replace("\\u002f", "/").replace("\\/", "/")
        .replace("\\u0026", "&").replace("&amp;", "&")
        .replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
        .trim()

    // WBI 签名要求 RFC3986 编码（空格是 %20，不能是表单编码的 +）
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        .replace("+", "%20").replace("*", "%2A").replace("%7E", "~")

    private fun md5(s: String): String = MessageDigest.getInstance("MD5")
        .digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // -------------------------------------------------------------- 站点请求头
    private fun siteHeaders(host: String, url: String = "", desktop: Boolean = false): Map<String, String> {
        val ref = when {
            isBilibiliHost(host) -> "https://www.bilibili.com/"
            isXiaohongshuHost(host) -> "https://www.xiaohongshu.com/"
            isWeiboHost(host) -> "https://weibo.com/"
            isDouyinHost(host) -> "https://www.douyin.com/"
            isKuaishouHost(host) -> "https://www.kuaishou.com/"
            isIxiguaHost(host) -> "https://www.ixigua.com/"
            else -> "https://$host/"
        }
        return buildMap {
            put("User-Agent", if (desktop) DESKTOP_UA else MOBILE_UA)
            put("Referer", ref)
            put("Origin", ref.trimEnd('/'))
            put("Accept", "*/*")
            put("Accept-Language", "zh-CN,zh;q=0.9")
        }
    }

    // -------------------------------------------------------------- 直链
    private fun extractDirect(url: String): Result {
        val kind = directMediaKind(url) ?: throw ExtractException("NO_MEDIA", "不是可播放的直链", "换一个片源。")
        val host = hostOf(url)
        val head = runCatching { http(url, siteHeaders(host), method = "HEAD", connectMs = 6000, readMs = 8000) }.getOrNull()
        val ct = head?.headers?.get("content-type")?.substringBefore(';')?.trim()
        if (head != null && head.code in 400..499)
            throw ExtractException("UPSTREAM_4XX", "视频源拒绝访问（HTTP ${head.code}）", "链接可能已过期，重新解析或换一个片源。", 502)
        val len = head?.headers?.get("content-length")?.toLongOrNull()
        val title = runCatching { URLDecoder.decode(URL(url).path.substringAfterLast('/'), "UTF-8") }
            .getOrDefault("在线媒体").ifBlank { "在线媒体" }
        if (kind == "image") {
            val imgMime = ct?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
            return Result(
                source = "direct", sourceLabel = sourceLabel(host), title = title,
                coverUrl = url, coverHeaders = siteHeaders(host),
                kind = "gallery", engine = "gallery",
                gallery = listOf(GalleryItem(url, siteHeaders(host), "image", mime = imgMime, label = "原图"))
            )
        }
        return Result(
            source = "direct", sourceLabel = sourceLabel(host), title = title,
            coverUrl = null,
            kind = if (kind == "hls") "hls" else "video",
            engine = if (kind == "hls") "hls.js" else "native",
            candidates = listOf(
                Candidate(
                    url = url, headers = siteHeaders(host),
                    kind = kind, label = if (kind == "hls") "自动" else "原始画质", quality = "自动",
                    size = len,
                    mime = ct ?: if (kind == "hls") "application/vnd.apple.mpegurl" else "video/mp4"
                )
            )
        )
    }

    // -------------------------------------------------------------- 哔哩哔哩 WBI
    private val MIXIN_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49,
        33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13, 37, 48, 7, 16, 24, 55, 40,
        61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11,
        36, 20, 34, 44, 52
    )
    @Volatile private var wbiKeys: Pair<String, String>? = null
    @Volatile private var wbiKeysAt: Long = 0L
    @Volatile private var buvidCookie: String? = null
    private const val WBI_KEY_TTL_MS = 6L * 60 * 60 * 1000

    /** 用户自己登录后保存的 B 站会话 + 匿名 buvid；只发给 bilibili.com 接口。 */
    private fun biliCookieHeader(): String =
        BiliCookies.merge(BiliAuth.cookieHeader(appContext), buvidCookie)

    private fun biliHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out.putAll(siteHeaders("bilibili.com", desktop = true))
        out["Accept"] = "application/json, text/plain, */*"
        val cookie = biliCookieHeader()
        if (cookie.isNotBlank()) out["Cookie"] = cookie
        out.putAll(extra)
        return out
    }

    /** CDN 媒体流请求头：只带 UA / Referer，不把账号 Cookie 发给第三方 CDN。 */
    private fun biliCdnHeaders(bv: String?): Map<String, String> = buildMap {
        put("User-Agent", DESKTOP_UA)
        put("Referer", "https://www.bilibili.com/video/${bv ?: ""}")
        put("Origin", "https://www.bilibili.com")
        put("Accept", "*/*")
        put("Accept-Language", "zh-CN,zh;q=0.9")
    }

    /** 从 nav 接口取 img_key / sub_key（WBI 签名密钥，6 小时 TTL），失败返回 null 走无签名回退。 */
    private fun wbiKeys(forceRefresh: Boolean = false): Pair<String, String>? {
        val now = System.currentTimeMillis()
        if (!forceRefresh && wbiKeys != null && now - wbiKeysAt < WBI_KEY_TTL_MS) return wbiKeys
        val r = runCatching { http("https://api.bilibili.com/x/web-interface/nav", biliHeaders()) }.getOrNull()
        val img = r?.let { runCatching {
            JSONObject(it.body).optJSONObject("data")?.optJSONObject("wbi_img")?.optString("img_url")
        }.getOrNull() }
        val sub = r?.let { runCatching {
            JSONObject(it.body).optJSONObject("data")?.optJSONObject("wbi_img")?.optString("sub_url")
        }.getOrNull() }
        val a = img?.substringAfterLast('/')?.substringBefore('.')
        val b = sub?.substringAfterLast('/')?.substringBefore('.')
        if (a.isNullOrBlank() || b.isNullOrBlank()) return wbiKeys
        val k = a to b
        wbiKeys = k
        wbiKeysAt = now
        return k
    }

    /** buvid3/buvid4：B 站未登录态风控必需；拿不到就不带，不伪造。 */
    private fun ensureBuvid() {
        if (buvidCookie != null) return
        val hd = siteHeaders("bilibili.com", desktop = true)
        val r = runCatching {
            http("https://api.bilibili.com/x/frontend/finger/spi", hd)
        }.getOrNull()
        val d = r?.let { runCatching { JSONObject(it.body).optJSONObject("data") }.getOrNull() }
        val b3 = d?.optString("b_3").orEmpty(); val b4 = d?.optString("b_4").orEmpty()
        if (b3.isNotBlank()) {
            buvidCookie = buildString {
                append("buvid3=").append(b3)
                if (b4.isNotBlank()) append("; buvid4=").append(b4)
                append("; b_nut=100")
            }
            return
        }
        // spi 被风控时从首页 Set-Cookie 取匿名 buvid，仍拿不到就不带
        val home = runCatching { http("https://www.bilibili.com/", hd) }.getOrNull()
        val sc = home?.headers?.get("set-cookie").orEmpty()
        val fb3 = Regex("""buvid3=([^;,\s]+)""").find(sc)?.groupValues?.getOrNull(1)
        val fb4 = Regex("""buvid4=([^;,\s]+)""").find(sc)?.groupValues?.getOrNull(1)
        if (!fb3.isNullOrBlank()) buvidCookie = buildString {
            append("buvid3=").append(fb3)
            if (!fb4.isNullOrBlank()) append("; buvid4=").append(fb4)
            append("; b_nut=100")
        }
    }

    private fun signed(params: Map<String, String>, keys: Pair<String, String>?): String {
        val p = LinkedHashMap(params)
        p["wts"] = (System.currentTimeMillis() / 1000L).toString()
        if (keys != null) {
            val orig = keys.first + keys.second
            val mixin = buildString { MIXIN_TAB.forEach { if (it < orig.length) append(orig[it]) } }.take(32)
            val query = p.toSortedMap().entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            p["w_rid"] = md5(query + mixin)
        }
        return p.toSortedMap().entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    }

    private fun qnLabel(q: Int): String = when (q) {
        127 -> "8K 超高清"; 126 -> "杜比视界"; 120 -> "4K 超清"; 116 -> "1080P 60帧"
        112 -> "1080P 高码率"; 80 -> "1080P 高清"; 74 -> "720P 60帧"; 64 -> "720P 高清"
        48 -> "720P"; 32 -> "480P 清晰"; 16 -> "360P 流畅"; else -> "${q}P"
    }

    private fun qnSize(q: Int): Pair<Int, Int> = when {
        q >= 127 -> 7680 to 4320
        q >= 120 -> 3840 to 2160
        q >= 80 -> 1920 to 1080
        q >= 48 -> 1280 to 720
        q >= 32 -> 852 to 480
        else -> 640 to 360
    }

    private fun extractBilibili(url: String, part: Int?): Result {
        // b23.tv 短链跳转不携带账号 SESSDATA Cookie，仅对 bilibili.com 接口发送登录态
        val resolved = if (hostOf(url).contains("b23.tv"))
            runCatching { http(url, siteHeaders("bilibili.com", desktop = true), method = "HEAD").finalUrl }.getOrDefault(url) else url
        val bv = Regex("BV[0-9A-Za-z]{10}").find(resolved)?.value
        val av = Regex("(?i)av(\\d+)").find(resolved)?.groupValues?.get(1)
        if (bv == null && av == null)
            throw ExtractException("BAD_INPUT", "没有识别到 B 站视频编号", "请粘贴完整的 bilibili.com/video/BV… 链接。", 400)
        val idMap = if (bv != null) mapOf("bvid" to bv) else mapOf("aid" to (av ?: "0"))
        ensureBuvid()
        val keys = wbiKeys()
        val ref = biliHeaders()

        // 1) 视频信息：wbi/view 优先，view 兜底
        val infoBodies = listOf(
            "https://api.bilibili.com/x/web-interface/wbi/view?" + signed(idMap, keys),
            "https://api.bilibili.com/x/web-interface/view?" + idMap.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }
        )
        var data: JSONObject? = null
        for (u in infoBodies) {
            val body = runCatching { http(u, ref).body }.getOrNull() ?: continue
            val d = runCatching { JSONObject(body).optJSONObject("data") }.getOrNull()
            if (d != null && d.optLong("cid", 0L) > 0L) { data = d; break }
        }
        if (data == null) throw ExtractException("UPSTREAM_ERROR", "读取哔哩哔哩视频信息失败",
            "链接可能失效、被风控或接口限流，稍后重试；也可以换一个 B 站视频。", 502)
        val info = data!!
        val pages = info.optJSONArray("pages")
        val parts = ArrayList<Part>()
        if (pages != null) for (i in 0 until pages.length()) {
            val p = pages.optJSONObject(i) ?: continue
            parts.add(Part(p.optInt("page", i + 1), p.optString("part", "P${i + 1}"), p.optLong("cid", 0L)))
        }
        val chosen = part ?: 1
        val cid = parts.firstOrNull { it.index == chosen }?.cid?.takeIf { it > 0 }
            ?: info.optLong("cid", 0L)
        if (cid <= 0L) throw ExtractException("NO_MEDIA", "没有拿到视频 cid", "链接可能失效或需要登录。", 502)
        val title = info.optString("title").ifBlank { "哔哩哔哩视频" }
        val author = info.optJSONObject("owner")?.optString("name") ?: ""
        val duration = info.optInt("duration", 0).takeIf { it > 0 }?.toDouble()
        val cover = info.optString("pic").takeIf { it.startsWith("http") }

        // 2) playurl：wbi 签名优先；有登录态时账号允许的画质由接口实际返回
        fun playUrlEndpoints(q: Int, fnval: Int): List<String> {
            val p = HashMap(idMap)
            p["cid"] = cid.toString(); p["qn"] = q.toString()
            p["fnval"] = fnval.toString(); p["fnver"] = "0"; p["fourk"] = "1"
            val plain = p.toSortedMap().entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
            return listOf(
                "https://api.bilibili.com/x/player/wbi/playurl?" + signed(p, keys),
                "https://api.bilibili.com/x/player/playurl?" + signed(p, keys),
                "https://api.bilibili.com/x/player/playurl?$plain",
                "https://api.bilibili.com/x/player/playurl?$plain&platform=html5&high_quality=1"
            )
        }
        fun requestPlay(q: Int, fnval: Int): JSONObject? {
            for (u in playUrlEndpoints(q, fnval)) {
                val body = runCatching { http(u, ref).body }.getOrNull() ?: continue
                val jo = runCatching { JSONObject(body) }.getOrNull() ?: continue
                if (jo.optInt("code", -1) != 0) continue
                val d = jo.optJSONObject("data") ?: continue
                val hasDash = (d.optJSONObject("dash")?.optJSONArray("video")?.length() ?: 0) > 0
                val hasDurl = (d.optJSONArray("durl")?.length() ?: 0) > 0
                if (hasDash || hasDurl) return d
            }
            return null
        }

        // 先请求最高 qn（实际可播档位由服务端降到账号权限内）；失败再依次降级
        val play = requestPlay(127, 4048) ?: requestPlay(120, 4048) ?: requestPlay(80, 4048)
            ?: requestPlay(80, 0) ?: requestPlay(64, 0) ?: requestPlay(32, 0)
            ?: throw ExtractException(
                "NO_MEDIA",
                if (BiliAuth.isLoggedIn(appContext)) "当前账号没有拿到可播放的 B 站视频流"
                else "该视频需要登录或更高权限，暂无法在线播放",
                "可在「B 站登录」完成网页版登录后重试（仅保存你本人账号的登录态）；大会员画质以账号权限为准。",
                403
            )

        val cdnHd = biliCdnHeaders(bv)
        val candidates = ArrayList<Candidate>()
        val seenUrls = HashSet<String>()

        fun addCandidate(c: Candidate) {
            if (c.url.startsWith("http") && seenUrls.add(c.url)) candidates.add(c)
        }

        fun backupList(obj: JSONObject, primary: String): List<String> {
            val out = ArrayList<String>()
            obj.optJSONArray("backupUrl")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.startsWith("http") && it != primary }?.let { out.add(it) }
            }
            obj.optJSONArray("backup_url")?.let { arr ->
                for (i in 0 until arr.length()) arr.optString(i).takeIf { it.startsWith("http") && it != primary }?.let { out.add(it) }
            }
            return out.distinct().take(6)
        }
        fun primaryUrl(obj: JSONObject): String =
            obj.optString("baseUrl").ifBlank { obj.optString("base_url") }
                .ifBlank { obj.optJSONArray("backupUrl")?.optString(0).orEmpty() }
                .ifBlank { obj.optJSONArray("backup_url")?.optString(0).orEmpty() }
        fun parseFps(raw: String): Double? {
            if (raw.isBlank()) return null
            val parts = raw.split('/')
            val n = parts.getOrNull(0)?.toDoubleOrNull() ?: return null
            val d = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
            if (d <= 0.0) return null
            val v = n / d
            return v.takeIf { it.isFinite() && it > 0 && it <= 240 }
        }
        fun codecOf(id: Int, codecs: String): String {
            val c = codecs.lowercase()
            return when {
                c.contains("avc") || c.contains("264") || id == 7 -> "avc1"
                c.contains("hev") || c.contains("hvc") || c.contains("265") || id == 12 -> "hvc1"
                c.contains("av01") || c.contains("av1") || id == 13 -> "av01"
                codecs.isNotBlank() -> codecs
                else -> "unknown"
            }
        }

        // DASH：逐个保留「分辨率 + 编码族」里码率最高的一路，音轨单独配对（由单一播放器合并）
        val dash = play.optJSONObject("dash")
        val dashVideos = dash?.optJSONArray("video")
        if (dashVideos != null && dashVideos.length() > 0) {
            data class BiliAudio(val url: String, val backups: List<String>, val codecs: String, val mime: String, val kbps: Int)
            val audios = ArrayList<BiliAudio>()
            fun collectAudios(arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONObject(i) ?: continue
                    val u = primaryUrl(a)
                    if (!u.startsWith("http")) continue
                    val codecs = a.optString("codecs")
                    val kbps = (a.optInt("bandwidth", 0) / 1000).coerceAtLeast(0)
                    val aac = codecs.lowercase().contains("mp4a") || codecs.lowercase().contains("aac")
                    // 优先兼容的 AAC；仅当没有 AAC 时才用其它编码
                    audios.add(BiliAudio(u, backupList(a, u), codecs, a.optString("mimeType").ifBlank { "audio/mp4" },
                        kbps + if (aac) 1_000_000 else 0))
                }
            }
            dash.optJSONArray("audio")?.let { collectAudios(it) }
            val bestAudio = audios.maxByOrNull { it.kbps }

            data class DashVid(val obj: JSONObject, val url: String, val family: String, val height: Int, val bandwidth: Int)
            val grouped = LinkedHashMap<String, DashVid>()
            for (i in 0 until dashVideos.length()) {
                val v = dashVideos.optJSONObject(i) ?: continue
                val u = primaryUrl(v)
                if (!u.startsWith("http")) continue
                val h = v.optInt("height", 0)
                if (h <= 0) continue
                val id = v.optInt("codecid", 0)
                val family = codecOf(id, v.optString("codecs"))
                val bw = v.optInt("bandwidth", 0)
                val key = "$h|$family"
                val old = grouped[key]
                if (old == null || bw > old.bandwidth) grouped[key] = DashVid(v, u, family, h, bw)
            }
            for ((_, dv) in grouped) {
                val v = dv.obj
                val w = v.optInt("width", 0).takeIf { it > 0 }
                val fps = parseFps(v.optString("frameRate"))
                val backups = backupList(v, dv.url)
                addCandidate(
                    Candidate(
                        url = dv.url, headers = cdnHd, kind = "binary",
                        label = null, quality = null, width = w, height = dv.height,
                        size = null, mime = v.optString("mimeType").ifBlank { "video/mp4" },
                        bitrate = (dv.bandwidth / 1000).takeIf { it > 0 },
                        backups = backups,
                        audioUrl = bestAudio?.url,
                        audioHeaders = if (bestAudio != null) cdnHd else emptyMap(),
                        audioMime = bestAudio?.mime ?: "audio/mp4",
                        vcodec = codecOf(v.optInt("codecid", 0), v.optString("codecs")),
                        acodec = bestAudio?.codecs?.takeIf { it.isNotBlank() },
                        container = "mp4",
                        fps = fps,
                        formatId = "dash-${v.optInt("id", 0)}-${v.optInt("codecid", 0)}"
                    )
                )
            }
        }

        // 渐进 MP4（无 DASH 或接口同时返回时）：带备用 CDN 节点
        val durlArr = play.optJSONArray("durl")
        if (durlArr != null && durlArr.length() > 0) {
            val du = durlArr.optJSONObject(0)
            val u = du?.optString("url").orEmpty()
            if (u.startsWith("http")) {
                val realQ = play.optInt("quality", 0).takeIf { it > 0 } ?: 80
                val (w, h) = qnSize(realQ)
                addCandidate(
                    Candidate(
                        url = u, headers = cdnHd, kind = "binary",
                        label = null, quality = null,
                        width = w, height = h,
                        size = du?.optLong("size", 0L)?.takeIf { it > 0 },
                        mime = "video/mp4",
                        backups = du?.let { backupList(it, u) } ?: emptyList(),
                        vcodec = "avc1", acodec = "mp4a", container = "mp4",
                        formatId = "durl-${realQ}"
                    )
                )
            }
        }
        // 二次确认音轨：若 DASH 有音轨但某个视频漏配，统一由 ManifestBridge 保留可选项
        if (candidates.isEmpty())
            throw ExtractException("NO_MEDIA", "没有拿到可播放的 B 站视频流",
                "重新登录或换一个公开视频重试。", 403)

        return Result(
            source = "bilibili", sourceLabel = "哔哩哔哩", title = if (parts.size > 1)
                "$title · P$chosen ${parts.firstOrNull { it.index == chosen }?.title ?: ""}".trim() else title,
            author = author, duration = duration, coverUrl = cover,
            coverHeaders = biliHeaders(),
            kind = "video", engine = "native", candidates = candidates,
            parts = parts, selectedPart = if (parts.size > 1) chosen else null
        )
    }

    // -------------------------------------------------------------- 抖音（真实直链优先）
    /**
     * v3.27：不再直接回退官方嵌入播放器（小屏、无法全屏）。
     * 分享短链 → 展开 aweme_id → 读分享页/网页里的 play_addr / bit_rate_list，
     * 拿到直链后走本地代理 → 原生 <video>，可切档、可全屏。
     * 只有全部直链通道都失败时，才降级到 embed（前端已给 embed 补齐全屏能力）。
     */
    private fun douyinIdIn(s: String): String? =
        Regex("""/(?:video|note)/(\d{8,})""").find(s)?.groupValues?.get(1)
            ?: Regex("""[?&](?:vid|aweme_id|item_id|modal_id)=(\d{8,})""").find(s)?.groupValues?.get(1)
            ?: Regex("""aweme_id["':=\s]+(\d{8,})""").find(s)?.groupValues?.get(1)
            ?: Regex("""(?:^|\D)(\d{15,20})(?:\D|$)""").find(s)?.groupValues?.get(1)

    private fun resolveDouyinId(url: String): String? {
        douyinIdIn(url)?.let { return it }
        val hd = siteHeaders("douyin.com")
        val r = runCatching { http(url, hd, maxBytes = 1_500_000) }.getOrNull() ?: return null
        return douyinIdIn(r.finalUrl) ?: douyinIdIn(unescape(r.body))
            ?: Regex("""(?:^|\D)(\d{15,20})(?:\D|$)""").find(r.finalUrl)?.groupValues?.get(1)
    }

    /** 从抖音页面 JSON 的 video / bit_rate_list 里取真实宽高与码率，取不到返回 null。 */
    private fun videoMetaOf(html: String): Triple<Int?, Int?, Int?>? {
        val w = Regex(""""width"\s*:\s*(\d{3,5})""").find(html)?.groupValues?.get(1)?.toIntOrNull()
        val h = Regex(""""height"\s*:\s*(\d{3,5})""").find(html)?.groupValues?.get(1)?.toIntOrNull()
        val br = Regex(""""bit_rate"\s*:\s*(\d{4,9})""").find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { (it / 1000).takeIf { v -> v > 0 } }
        return if (w == null && h == null && br == null) null else Triple(w, h, br)
    }

    /**
     * v3.29：抖音解析顺序改为「原生直链 → 真 yt-dlp → 官方嵌入兜底」。
     * 直链一旦拿到就走本地代理与原生 <video>，画质切换和全屏都稳定；
     * yt-dlp 负责覆盖页面改版/短链变化；最后才使用已补齐真全屏的嵌入播放器。
     */
    private fun extractDouyin(url: String): Result {
        val nativeErr: ExtractException = try {
            return extractDouyinNative(url)
        } catch (e: ExtractException) {
            if (e.code == "BAD_INPUT") throw e
            e
        } catch (t: Throwable) {
            ExtractException("NO_MEDIA", "抖音直链解析失败", "稍后重试或换一个公开视频。", 502)
        }
        val ytErr: ExtractException = try {
            return extractYtDlp(url, null).copy(source = "douyin", sourceLabel = "抖音")
        } catch (e: ExtractException) {
            e
        }
        val id = resolveDouyinId(url)
        if (id != null) {
            return Result(
                source = "douyin", sourceLabel = "抖音",
                title = "抖音视频 · $id",
                kind = "embed", engine = "embed",
                embedUrl = "https://open.douyin.com/player/video?vid=$id&autoplay=0"
            )
        }
        if (ytErr.code != "UNSUPPORTED_SITE" && ytErr.code != "ENGINE_INIT_FAILED" && ytErr.code != "NO_MEDIA") throw ytErr
        throw nativeErr
    }

    private fun extractDouyinNative(url: String): Result {
        val hd = siteHeaders("douyin.com")
        val pages = LinkedHashMap<String, String>()   // url -> html
        fun fetch(u: String) {
            runCatching {
                val r = http(u, hd, maxBytes = 3_000_000)
                if (r.code in 200..299 && r.body.isNotBlank()) {
                    pages[r.finalUrl] = unescape(r.body)
                    if (!r.finalUrl.equals(u, true)) pages[u] = unescape(r.body)
                }
            }
        }

        // 短链先展开（HEAD 不通就 GET），拿到 finalUrl 里的 /video/<id>
        var resolved = url
        runCatching {
            val r = http(url, hd, method = "HEAD", connectMs = 6000, readMs = 8000)
            if (r.finalUrl != url) resolved = r.finalUrl
        }
        var id = douyinIdIn(resolved) ?: douyinIdIn(url)
        if (id == null) {
            runCatching {
                val r = http(url, hd, maxBytes = 3_000_000)
                resolved = r.finalUrl
                pages[r.finalUrl] = unescape(r.body)
                id = douyinIdIn(r.finalUrl) ?: douyinIdIn(unescape(r.body))
            }
        }
        if (id == null) throw ExtractException("NO_MEDIA", "没有取到抖音视频 ID",
            "短链可能已过期，复制完整分享链接或换个视频重试。", 502)

        // 多个页面/接口通道，任一拿到直链即可
        fetch("https://www.iesdouyin.com/share/video/$id/")
        fetch("https://www.iesdouyin.com/share/note/$id/")
        fetch("https://www.douyin.com/video/$id")
        fetch("https://www.douyin.com/note/$id")
        fetch("https://www.iesdouyin.com/web/api/v2/aweme/iteminfo/?item_ids=$id")
        if (resolved.startsWith("http") && !pages.containsKey(resolved)) fetch(resolved)

        val scored = LinkedHashMap<String, Int>()
        fun addPlay(rawUrl: String, base: String, boost: Int) {
            val clean = unescape(rawUrl).trim().trim('"', '\'')
            if (clean.isBlank()) return
            val abs = runCatching { absolutize(base, clean) }.getOrDefault(clean)
            if (!abs.startsWith("http")) return
            // v3.34：禁止把 playwm 机械替换成 play 或追加参数；只登记 API 真实返回的地址，
            // 由统一清单的 Range 探测（HTTP 状态 / Content-Type / 文件头）判定是否可播。
            val variants = linkedSetOf(abs)
            variants.forEachIndexed { vi, u ->
                val low = u.lowercase()
                // 只保留视频类地址，滤掉头像/封面/音乐/静态资源
                if (JUNK.any { low.contains(it) }) return@forEachIndexed
                if (low.contains("avatar") || low.contains("/music/")) return@forEachIndexed
                // v3.37：图文笔记里的背景音乐/实况伴音不是可播放视频流，避免「只有声音没有图像」
                if (isAudioLikeUrl(low) || low.contains("ies-music")) return@forEachIndexed
                if (!low.contains(".mp4") && !low.contains(".m3u8") &&
                    !low.contains("aweme") && !low.contains("douyinvod") &&
                    !low.contains("/play/") && !low.contains("video") &&
                    !low.contains("vod") && !low.contains("snssdk") &&
                    !low.contains("zjcdn") && !low.contains("ixigua")) return@forEachIndexed
                val score = boost +
                    (if (!low.contains("playwm")) 28 else 0) +
                    when {
                        low.contains("douyinvod") || low.contains("aweme") -> 50
                        low.contains("/play/") -> 60
                        low.contains(".mp4") -> 36
                        low.contains(".m3u8") -> 24
                        else -> 0
                    } - vi * 2
                if ((scored[u] ?: Int.MIN_VALUE) < score) scored[u] = score
            }
        }
        for ((base, html) in pages) {
            // 1) 精准截取 play_addr 对象窗口，避免把页面里其它 URL 混进来
            Regex(""""play_addr"\s*:\s*\{""").findAll(html).take(16).forEach { m ->
                val start = m.range.first
                val win = html.substring(start, minOf(html.length, start + 1600))
                Regex("""https?://[^"'\s\\<>]+""").findAll(win).forEach { hit ->
                    addPlay(hit.value, base, 90)
                }
            }
            // 2) 通用扫描（兼容 bit_rate_list / 旧版数据结构）
            val found = runCatching { pickPlayUrls(html, 10) }.getOrNull() ?: continue
            found.forEachIndexed { i, u -> addPlay(u, base, 12 - i.coerceAtMost(10)) }
        }
        val plays = scored.entries.sortedByDescending { it.value }.map { it.key }.take(4)
        val title = pages.values.firstNotNullOfOrNull { metaTitle(it).takeIf(String::isNotBlank) }
            ?.let { it.replace(Regex("""\s*-\s*抖音.*$"""), "").trim() }
            ?: "抖音视频"
        val cover = pages.values.firstNotNullOfOrNull { ogImage(it, resolved) }

        // v3.37：抖音图文笔记（含 Live 实况）必须优先按图文结构解析。
        // 笔记页里同时存在 music.play_url / 实况 mp4 等地址，旧逻辑先当视频返回，
        // 结果只播出了伴音或静默实况、看不到图片与 Live 实况。
        MediaCarouselExtractor.extractDouyinGallery(pages, hd, title)?.let { return it }
        if (plays.isEmpty()) {
            throw ExtractException("NO_MEDIA", "抖音页面没有给出可直接播放的地址",
                "可能是直播间或触发验证；稍后重试或换一个链接。", 422)
        }

        val mediaHd = hd + mapOf(
            "Referer" to "https://www.douyin.com/",
            "Origin" to "https://www.douyin.com"
        )
        // 真实宽度/高度/码率只从 API 数据里取；取不到就留空，绝不硬编码「高清 · 无水印 / video/mp4」
        val meta = pages.values.firstNotNullOfOrNull { videoMetaOf(it) }
        val candidates = plays.mapIndexed { i, u ->
            val hls = u.contains(".m3u8", true)
            Candidate(
                url = u, headers = mediaHd, kind = if (hls) "hls" else "binary",
                label = "候选 ${i + 1}", quality = "自动",
                width = meta?.first, height = meta?.second,
                bitrate = meta?.third,
                mime = if (hls) "application/vnd.apple.mpegurl" else null
            )
        }
        return Result(
            source = "douyin", sourceLabel = "抖音", title = title,
            coverUrl = cover, coverHeaders = hd,
            kind = if (candidates[0].kind == "hls") "hls" else "video",
            engine = if (candidates[0].kind == "hls") "hls.js" else "native",
            candidates = candidates
        )
    }

    // -------------------------------------------------------------- 小红书
    private fun extractXiaohongshu(url: String): Result {
        val host = hostOf(url)
        val hd = siteHeaders(host)
        val r = http(url, hd)
        if (r.code !in 200..299) throw ExtractException("UPSTREAM_${r.code}", "小红书页面读取失败",
            "短链可能过期或触发验证，换完整笔记链接重试。", 502)
        val html = unescape(r.body)
        val title = metaTitle(html).ifBlank { "小红书视频" }
        val gallery = runCatching {
            MediaCarouselExtractor.extractXiaohongshuGallery(html, hd, title)
        }.getOrNull()
        val found = LinkedHashSet<String>()
        fun addIfVideo(raw: String) {
            val u = unescape(raw).replace("\\u002F", "/")
            if (!u.startsWith("http") || u.length !in 20..1800) return
            val low = u.lowercase()
            if (JUNK.any { low.contains(it) } || isAudioLikeUrl(low)) return
            // v3.37：排除封面/笔记图片 CDN（仅保留真正的视频流/实况流）
            if (low.contains("sns-webpic") || low.contains("sns-img") || low.contains("imageview")) return
            found.add(u)
        }
        // 先收集明确的视频流字段（masterUrl / video_url / stream / mp4 / xhscdn video）
        Regex(""""masterUrl"\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE).findAll(html)
            .forEach { addIfVideo(it.groupValues[1]) }
        Regex(""""(?:video_url|videoUrl|playAddr|play_addr|stream_url)"\s*:\s*"(https?://[^"]+)"""",
            RegexOption.IGNORE_CASE).findAll(html).forEach { addIfVideo(it.groupValues[1]) }
        Regex("""(https?://[^"'\s\\<>]+\.mp4[^"'\s\\<>]*)""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { addIfVideo(it.groupValues[1]) }
        Regex("""(https?://[^"'\s\\<>]*xhscdn[^"'\s\\<>]*(?:video|stream)[^"'\s\\<>]*)""",
            RegexOption.IGNORE_CASE).findAll(html).forEach { addIfVideo(it.groupValues[1]) }
        val list = found.take(4)

        // v3.37：图文笔记（含 Live 实况）优先返回 gallery；单个实况视频流不能被当成普通视频播。
        if (gallery != null && (list.isEmpty() || gallery.gallery.any { it.type == "live_photo" } || gallery.gallery.size > 1)) {
            return gallery
        }
        if (list.isEmpty()) {
            if (gallery != null) return gallery
            throw ExtractException("NO_MEDIA", "小红书笔记没有给出可播放地址",
                "该笔记可能需要登录或仅 App 内查看。", 422)
        }
        val cover = ogImage(html, r.finalUrl)
        return Result(
            source = "xiaohongshu", sourceLabel = "小红书", title = title,
            coverUrl = cover, coverHeaders = hd,
            kind = "video", engine = "native",
            candidates = list.mapIndexed { i, u ->
                val isHls = u.contains(".m3u8", true)
                Candidate(u, hd, if (isHls) "hls" else "binary",
                    if (list.size > 1) "画质 ${i + 1}" else "原始画质", "自动", null, null, null,
                    if (isHls) "application/vnd.apple.mpegurl" else "video/mp4")
            }
        )
    }

    // -------------------------------------------------------------- 微博
    private fun extractWeibo(url: String): Result {
        val hd = siteHeaders(hostOf(url))
        val id = Regex("""(?:status|detail|show)/?([0-9A-Za-z]{8,})""").find(url)?.groupValues?.get(1)
            ?: Regex("""[?&]id=(\d+)""").find(url)?.groupValues?.get(1)
        val found = LinkedHashSet<String>()
        var title = ""
        var cover: String? = null
        var finalUrl = url
        if (id != null) {
            val api = "https://m.weibo.cn/statuses/show?id=$id"
            val body = runCatching { http(api, hd).body }.getOrNull()
            if (!body.isNullOrBlank()) runCatching {
                val d = JSONObject(body).optJSONObject("data") ?: JSONObject(body)
                val p = d.optJSONObject("page_info")
                val m = p?.optJSONObject("media_info")
                listOf(
                    m?.optString("stream_url_hd"), m?.optString("stream_url"),
                    m?.optString("mp4_url"), p?.optString("stream_url"),
                    p?.optJSONObject("media_info")?.optString("stream_url")
                ).forEach { u -> if (!u.isNullOrBlank() && u.startsWith("http")) found.add(u) }
                title = p?.optString("page_title").orEmpty().ifBlank { d.optString("text") }
                    .replace(Regex("""<[^>]+>"""), "").take(80)
                cover = p?.optString("page_pic")?.takeIf { it.startsWith("http") }
                    ?: d.optJSONObject("user")?.optString("profile_image_url")
                if (found.isEmpty()) {
                    MediaCarouselExtractor.extractWeiboGallery(d, hd, title)?.let { return it }
                }
            }
        }
        if (found.isEmpty()) {
            val r = http(url, hd)
            finalUrl = r.finalUrl
            val html = unescape(r.body)
            if (title.isBlank()) title = metaTitle(html).ifBlank { "微博视频" }
            cover = cover ?: ogImage(html, r.finalUrl)
            Regex(""""(?:stream_url_hd|stream_url|mp4_url|video_url|playback_list)"\s*:\s*"(https?://[^"]+)"""",
                RegexOption.IGNORE_CASE).findAll(html).forEach { found.add(it.groupValues[1]) }
            pickPlayUrl(html)?.let { found.add(it) }
        }
        // v3.32：pickPlayUrl 可能返回 /video/xxx.mp4 这类相对路径；旧实现直接当绝对地址塞给
        // 本地代理，NSURL 解析失败变黑屏。统一按最终落地页补全并去重。
        val list = found.map { absolutize(finalUrl, unescape(it).trim()) }
            .filter { it.length in 20..1800 }.distinct().take(4)
        if (list.isEmpty()) throw ExtractException("NO_MEDIA", "微博没有给出可播放地址",
            "该微博可能需要登录、是图文或仅 App 内播放。", 422)
        return Result(
            source = "weibo", sourceLabel = "微博", title = title.ifBlank { "微博视频" },
            coverUrl = cover, coverHeaders = hd,
            kind = "video", engine = "native",
            candidates = list.mapIndexed { i, u ->
                val isHls = u.contains(".m3u8", true)
                Candidate(u, hd, if (isHls) "hls" else "binary",
                    if (list.size > 1) "画质 ${i + 1}" else "原始画质", "自动", null, null, null,
                    if (isHls) "application/vnd.apple.mpegurl" else "video/mp4")
            }
        )
    }

    // -------------------------------------------------------------- 快手
    private fun extractKuaishou(url: String): Result {
        val r = http(url, siteHeaders(hostOf(url)))
        val html = unescape(r.body)
        val urls = ArrayList<String>()
        Regex(""""mainMvUrls"\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)
            ?.let { block -> Regex("""https?://[^"'\s\\]+""").findAll(block).forEach { urls.add(it.value) } }
        if (urls.isEmpty())
            Regex("""https?://[^"'\s<>]+\.mp4[^"'\s<>]*""").findAll(html).forEach { urls.add(it.value) }
        val play = urls.firstOrNull { it.startsWith("http") && !it.contains(".jpg") }
            ?: throw ExtractException("NO_MEDIA", "快手页面没有给出可播放地址", "短链可能过期或触发了人机验证，换完整分享链接重试。", 502)
        val title = Regex(""""caption"\s*:\s*"([^"]{1,120})"""").find(html)?.groupValues?.get(1)
            ?: metaTitle(html).ifBlank { "快手视频" }
        val cover = Regex(""""coverUrl"\s*:\s*"([^"]+)"""").find(html)?.groupValues?.get(1)?.let { unescape(it) }
        val hd = siteHeaders(hostOf(url))
        return Result(
            source = "kuaishou", sourceLabel = "快手", title = title,
            coverUrl = cover?.takeIf { it.startsWith("http") }, coverHeaders = hd,
            kind = "video", engine = "native",
            candidates = listOf(
                Candidate(play, hd, "binary", "原始画质", "自动", null, null, null, "video/mp4")
            )
        )
    }

    // -------------------------------------------------------------- 通用网页
    private val URL_IN_TEXT = Regex("""https?://[^\s"'<>\)\]\},]+""")
    private val KEYS = listOf(
        "contentUrl", "play_addr", "playAddr", "url_list", "masterUrl", "download_addr",
        "video_url", "videoUrl", "stream", "og:video", "video_src", "src_url",
        "m3u8", "manifest", "videoUrlList", "srcUrl", "quality", "stream_url_hd",
        "stream_url", "mp4_url", "backupUrl", "baseUrl", "h264", "h265"
    )
    private val JUNK = listOf(".jpg", ".jpeg", ".png", ".webp", ".css", ".js", ".svg",
        ".gif", ".woff", ".woff2", ".ico", ".ttf", ".map")

    private fun isAudioLikeUrl(low: String): Boolean {
        val path = low.substringBefore('?')
        return path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".aac") ||
            path.endsWith(".wav") || path.endsWith(".ogg") || path.endsWith(".opus") ||
            path.endsWith(".flac") || low.contains("/audio/") || low.contains("audio/mpeg") ||
            low.contains("audioonly")
    }

    private fun extractGeneric(url: String, host: String): Result {
        val hd = siteHeaders(host, url)
        val r = http(url, hd)
        if (r.code !in 200..299)
            throw ExtractException("UPSTREAM_${r.code}", "页面读取失败（HTTP ${r.code}）", "检查链接是否有效，或该站点是否限制网页访问。", 502)
        val html = unescape(r.body)
        // v3.26：多档候选。命中 yt-dlp 支持站点清单时放宽字段窗口，覆盖更多站点。
        val relaxed = siteProvider(host) || isIxiguaHost(host) || host.contains("zhihu")
        val plays = pickPlayUrls(html, if (relaxed) 6 else 4)
        if (plays == null) {
            MediaCarouselExtractor.extractGenericGallery(html, r.finalUrl, host, hd, metaTitle(html))?.let { return it }
            throw ExtractException("NO_MEDIA", "未在该页面找到可播放地址", "该站点可能需要登录、仅 App 内播放或使用了加密流。", 422)
        }
        val title = metaTitle(html).ifBlank { sourceLabel(host) }
        val cover = ogImage(html, r.finalUrl)
        val first = plays[0]
        val isHls = first.contains(".m3u8", true)
        return Result(
            source = "generic", sourceLabel = sourceLabel(host), title = title,
            coverUrl = cover, coverHeaders = hd,
            kind = if (isHls) "hls" else "video",
            engine = if (isHls) "hls.js" else "native",
            candidates = plays.mapIndexed { i, best ->
                val hls = best.contains(".m3u8", true)
                Candidate(absolutize(r.finalUrl, best), hd, if (hls) "hls" else "binary",
                    if (plays.size > 1) "画质 ${i + 1}" else "原始画质", "自动", null, null, null,
                    if (hls) "application/vnd.apple.mpegurl" else null)
            }
        )
    }

    /** 返回按可信度排序的多个地址，供前端画质选择器自主切换。 */
    private fun pickPlayUrls(html: String, limit: Int): List<String>? {
        val scored = LinkedHashMap<String, Int>()
        fun collect(text: String, bonus: Int) {
            URL_IN_TEXT.findAll(text).forEach { m ->
                val u = m.value.replace("\\", "")
                if (u.length < 20 || u.length > 1800) return@forEach
                val low = u.lowercase()
                val score = when {
                    JUNK.any { low.contains(it) } -> -1000
                    low.contains(".m3u8") -> 100 + bonus
                    low.contains(".mp4") -> 90 + bonus
                    low.contains("m3u8") -> 80 + bonus
                    low.contains("video") || low.contains("/play/") || low.contains("vod") ||
                        low.contains("aweme") || low.contains("stream") -> 60 + bonus
                    else -> 8 + bonus
                }
                if (score > 0 && (scored[u] ?: Int.MIN_VALUE) < score) scored[u] = score
            }
        }
        Regex("""<(?:video|source)[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { scored[unescape(it.groupValues[1])] = 200 }
        Regex("""<meta[^>]+property=["']og:video[^"']*["'][^>]+content=["']([^"']+)""",
            RegexOption.IGNORE_CASE).findAll(html).forEach { scored[unescape(it.groupValues[1])] = 160 }
        Regex(""""contentUrl"\s*:\s*"(https?://[^"]+)"""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { scored[unescape(it.groupValues[1])] = 155 }
        KEYS.forEach { key ->
            var from = 0; var guard = 0
            while (guard < 16) {
                val i = html.indexOf(key, from, ignoreCase = true)
                if (i < 0) break
                collect(html.substring(i, (i + 1000).coerceAtMost(html.length)), 40)
                from = i + key.length; guard++
            }
        }
        collect(html, 0)
        val list = scored.entries.sortedByDescending { it.value }.take(limit)
            .map { it.key.replace("&amp;", "&") }
        return list.ifEmpty { null }
    }

    private fun pickPlayUrl(html: String): String? = pickPlayUrls(html, 1)?.firstOrNull()

    private fun ogImage(html: String, base: String): String? =
        Regex("""<meta[^>]+(?:property|name)=["']og:image["'][^>]+content=["']([^"']+)""",
            RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
            ?.let { absolutize(base, unescape(it)) }

    private fun metaTitle(html: String): String {
        val og = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)""",
            RegexOption.IGNORE_CASE).find(html)?.groupValues?.getOrNull(1)
        if (!og.isNullOrBlank()) return unescape(og)
        val t = Regex("""<title[^>]*>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)?.groupValues?.getOrNull(1)
        return if (t.isNullOrBlank()) "" else unescape(t.trim())
    }
}
