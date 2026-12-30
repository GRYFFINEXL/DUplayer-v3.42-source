package com.duplayer.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * v3.21：在线视频链接解析（只解析、只在线播放，不提供任何下载 / 落盘能力）。
 *
 * 覆盖三类输入：
 *  1. 直接可播的媒体直链（mp4 / m3u8 / mkv / webm / mov / mpd）；
 *  2. 哔哩哔哩：公开 web 接口取 cid + playurl，可挑清晰度，附带 Referer；
 *  3. 通用网页 / 分享页（抖音、快手、小红书、微博、各类网页视频）：
 *     抓页面后在常见播放地址字段附近提取最高可信度的直链，附站点 Referer / UA。
 *
 * 说明：站点自身的反爬与加密策略随时可能变化，解析失败会给出明确原因，
 * 不会伪装成「已支持」。解析结果只交给 VlcEngine 在线播放，不写文件。
 */
object OnlineResolver {

    data class Result(
        val title: String,
        val playUrl: String,
        val site: String,
        val referer: String,
        val userAgent: String,
        val format: String,
        val quality: String
    )

    const val UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0 Mobile Safari/537.36"

    /** 16 流畅 / 32 清晰 / 64 高清 / 80 超清（B 站 qn 口径，超清可能受登录态限制）。 */
    suspend fun resolve(raw: String, quality: Int = 80): Result =
        withContext(Dispatchers.IO) { resolveBlocking(raw, quality) }

    private fun resolveBlocking(raw: String, quality: Int): Result {
        val url = normalize(raw)
            ?: throw IllegalArgumentException("没有识别到有效链接，请粘贴完整的 http/https 视频链接")
        if (isDirect(url)) {
            val host = hostOf(url)
            return Result(
                title = url.substringAfterLast('/').substringBefore('?').ifEmpty { host },
                playUrl = url, site = siteName(host), referer = "https://$host/",
                userAgent = UA, format = formatOf(url), quality = "原始画质"
            )
        }
        val host = hostOf(url)
        if (host.contains("bilibili") || host.contains("b23.tv")) {
            return resolveBili(url, quality)
        }
        val referer = "https://$host/"
        val html = httpGet(url, referer)
            ?: throw IllegalStateException("页面读取失败：请检查网络、链接是否有效，或该站点是否限制网页访问")
        val clean = html
            .replace("\\u002F", "/")
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        val title = extractTitle(clean).ifEmpty { siteName(host) }
        val play = extractPlayUrl(clean)
            ?: throw IllegalStateException(
                "未在该页面找到可播放地址：该站点可能需要登录、仅 App 内播放或使用了加密流"
            )
        return Result(title, play, siteName(host), referer, UA, formatOf(play), "跟随源站")
    }

    // ---------- 链接规范化 ----------
    private val URL_RE = Regex("""https?://[^\s"'<>）)】\]]+""")

    private fun normalize(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val u = URL_RE.find(t)?.value ?: return null
        return u.trimEnd('，', ',', '。', ';', '；', '"', '\'', '、')
    }

    private fun hostOf(url: String): String =
        runCatching { URL(url).host.lowercase() }.getOrDefault("")

    private fun isDirect(u: String): Boolean {
        val low = u.lowercase()
        return listOf(".m3u8", ".mp4", ".mkv", ".webm", ".mov", ".mpd", ".flv")
            .any { low.contains(it) }
    }

    private fun siteName(host: String): String = when {
        host.contains("bilibili") || host.contains("b23.tv") -> "哔哩哔哩"
        host.contains("douyin") || host.contains("snssdk") || host.contains("iesdouyin") -> "抖音"
        host.contains("kuaishou") || host.contains("gifshow") || host.contains("chenzhong") -> "快手"
        host.contains("xiaohongshu") || host.contains("xhscdn") || host.contains("xhs") -> "小红书"
        host.contains("weibo") -> "微博"
        host.contains("youtube") || host.contains("youtu.be") -> "YouTube"
        host.isNotEmpty() -> host
        else -> "网页视频"
    }

    private fun formatOf(u: String): String = when {
        u.contains(".m3u8", true) -> "HLS"
        u.contains(".mpd", true) -> "DASH"
        u.contains(".mp4", true) -> "MP4"
        u.contains(".mkv", true) -> "MKV"
        u.contains(".flv", true) -> "FLV"
        else -> "流媒体"
    }

    private fun qualityLabel(qn: Int): String = when (qn) {
        80 -> "1080P"
        64 -> "720P"
        32 -> "480P"
        16 -> "360P"
        else -> "${qn}P"
    }

    // ---------- 网络读取 ----------
    private fun httpGet(url: String, referer: String? = null): String? = try {
        val conn = NetworkProxy.openConnection(LumenExtractors.appContext, url)
        conn.connectTimeout = 12_000
        conn.readTimeout = 15_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept", "text/html,application/json,*/*")
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
        if (!referer.isNullOrEmpty()) conn.setRequestProperty("Referer", referer)
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        conn.disconnect()
        text.take(2_000_000)
    } catch (_: Throwable) {
        null
    }

    // ---------- 哔哩哔哩 ----------
    private fun resolveBili(url: String, quality: Int): Result {
        val bv = Regex("BV[0-9A-Za-z]{10}").find(url)?.value
        val av = Regex("(?i)av(\\d+)").find(url)?.value
        val idParam = if (bv != null) "bvid=$bv"
        else "aid=" + (av?.removePrefix("av") ?: "0")
        val info = httpGet(
            "https://api.bilibili.com/x/web-interface/view?$idParam",
            "https://www.bilibili.com/"
        )
        val data = runCatching { JSONObject(info ?: "").optJSONObject("data") }.getOrNull()
        val cid = data?.optLong("cid") ?: 0L
        val title = data?.optString("title")?.takeIf { it.isNotEmpty() } ?: "哔哩哔哩视频"
        if (cid <= 0L) {
            throw IllegalStateException("读取视频信息失败：链接可能失效或需要登录")
        }
        val tried = LinkedHashSet<Int>()
        listOf(quality, 80, 64, 32, 16).forEach { q ->
            if (!tried.add(q)) return@forEach
            val api = "https://api.bilibili.com/x/player/playurl" +
                "?$idParam&cid=$cid&qn=$q&fnval=0&fnver=0&fourk=0"
            val body = httpGet(api, "https://www.bilibili.com/") ?: return@forEach
            val d = runCatching { JSONObject(body).optJSONObject("data") }.getOrNull()
                ?: return@forEach
            val u = d.optJSONArray("durl")?.optJSONObject(0)?.optString("url")
            if (!u.isNullOrEmpty()) {
                return Result(
                    title = title, playUrl = u, site = "哔哩哔哩",
                    referer = "https://www.bilibili.com/", userAgent = UA,
                    format = "MP4", quality = qualityLabel(d.optInt("quality", q))
                )
            }
        }
        throw IllegalStateException("该视频需要登录或大会员权限，暂无法在线播放")
    }

    // ---------- 通用网页 / 分享页 ----------
    private val URL_IN_TEXT = Regex("""https?://[^\s"'<>\)\]\},]+""")

    private val KEYWORDS = listOf(
        "contentUrl", "play_addr", "playAddr", "url_list", "masterUrl",
        "download_addr", "video_url", "videoUrl", "stream", "og:video",
        "video_src", "src_url", "m3u8", "manifest", "videoUrlList"
    )

    private fun extractPlayUrl(html: String): String? {
        val scored = LinkedHashMap<String, Int>()
        fun collect(text: String, bonus: Int) {
            URL_IN_TEXT.findAll(text).forEach { m ->
                val u = m.value.replace("\\", "")
                if (u.length < 20 || u.length > 1800) return@forEach
                val low = u.lowercase()
                val score = when {
                    low.contains(".jpg") || low.contains(".jpeg") || low.contains(".png") ||
                        low.contains(".webp") || low.contains(".css") || low.contains(".js") ||
                        low.contains(".svg") || low.contains(".gif") -> -1000
                    low.contains(".m3u8") -> 100 + bonus
                    low.contains(".mp4") -> 90 + bonus
                    low.contains("m3u8") -> 80 + bonus
                    low.contains("video") || low.contains("/play/") ||
                        low.contains("vod") || low.contains("aweme") -> 60 + bonus
                    else -> 8 + bonus
                }
                if (score > 0 && (scored[u] ?: Int.MIN_VALUE) < score) scored[u] = score
            }
        }
        KEYWORDS.forEach { key ->
            var from = 0
            var guard = 0
            while (guard < 12) {
                val i = html.indexOf(key, from, ignoreCase = true)
                if (i < 0) break
                collect(html.substring(i, (i + 900).coerceAtMost(html.length)), 40)
                from = i + key.length
                guard++
            }
        }
        collect(html, 0)
        return scored.maxByOrNull { it.value }?.key
            ?.replace("&amp;", "&")
            ?.replace("\\u0026", "&")
    }

    private fun extractTitle(html: String): String {
        val og = Regex(
            """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)""",
            RegexOption.IGNORE_CASE
        ).find(html)?.groupValues?.getOrNull(1)
        if (!og.isNullOrBlank()) return unescape(og)
        val t = Regex(
            """<title[^>]*>(.*?)</title>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(html)?.groupValues?.getOrNull(1)
        return if (t.isNullOrBlank()) "" else unescape(t.trim())
    }

    private fun unescape(s: String): String = s
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("\\u0026", "&")
        .replace("\\/", "/")
        .trim()
}
