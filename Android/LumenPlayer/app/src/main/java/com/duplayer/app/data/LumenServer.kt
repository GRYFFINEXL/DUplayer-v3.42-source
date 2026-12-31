package com.duplayer.app.data

import android.content.Context
import com.duplayer.app.data.manifest.ManifestJson
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Duplayer 在线视频解析播放器 —— 本地服务层（v3.30）。
 *
 * 把 lumen-player 的 FastAPI（/api/parse、/api/stream/{token}、/api/sessions、/api/proxy、静态页面）
 * 完整搬进 APK：纯 Java Socket 实现，监听 127.0.0.1 随机端口，WebView 同源加载。
 *
 * v3.30 关键修复：
 *  - 所有上游流代理请求统一经由 NetworkProxy，彻底修复开代理后 YouTube / X / Instagram / TikTok
 *    能解析却无法播放、或流请求绕过代理超时的问题；
 *  - 修复 apiStream 中上游连接异常直接静默 return 导致无重试、无错误回包、播放器黑屏的缺陷；
 *  - 保留 TikTok/Instagram 所需的 Cookie 请求头，不再对 googlevideo 等海外 CDN 注入伪造 Referer；
 *  - 新增 /api/proxy 与 /api/proxy/test 接口，支持系统代理自动识别、自定义代理与连通性自检；
 *  - 启动后触发 YtDlpUpdater.autoUpdateAsync 后台静默自动更新。
 */
object LumenServer {

    private const val TAG = "DULUMEN"
    private const val SESSION_TTL_MS = 30 * 60 * 1000L
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    private class MediaRef(
        val sessionId: String,
        val url: String,
        val headers: Map<String, String>,
        val kind: String,            // binary | hls | image
        val mime: String? = null,
        val backups: List<String> = emptyList()
    )

    private data class GalleryToken(
        val item: LumenExtractors.GalleryItem,
        val urlToken: String,
        val motionToken: String? = null
    )

    private class Session(
        val id: String,
        val result: LumenExtractors.Result,
        val url: String,
        val createdAt: Long = System.currentTimeMillis(),
        val variantTokens: MutableList<String> = ArrayList(),
        val audioTokens: MutableList<String?> = ArrayList(),
        val galleryTokens: MutableList<GalleryToken> = ArrayList(),
        var bgmToken: String? = null,
        var coverToken: String? = null,
        @Volatile var playbackResolution: String = "",
        val evidence: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    ) {
        private val bytes = java.util.concurrent.atomic.AtomicLong(0L)
        private val chunks = java.util.ArrayDeque<Pair<Long, Long>>()
        @Volatile private var lastAt = 0L
        fun expiresIn(): Int = ((createdAt + SESSION_TTL_MS - System.currentTimeMillis()) / 1000)
            .coerceAtLeast(0).toInt()
        fun record(n: Long) {
            if (n <= 0) return
            bytes.addAndGet(n)
            val now = System.currentTimeMillis()
            lastAt = now
            synchronized(chunks) {
                chunks.addLast(now to n)
                while (chunks.size > 96 ||
                    (chunks.isNotEmpty() && now - chunks.first().first > 4000L)) chunks.removeFirst()
            }
        }
        fun stats(): JSONObject {
            val now = System.currentTimeMillis()
            val recent: Long
            val oldest: Long
            synchronized(chunks) {
                var sum = 0L
                var first = now
                for (p in chunks) if (p.first >= now - 2200L) {
                    sum += p.second
                    if (p.first < first) first = p.first
                }
                recent = sum; oldest = first
            }
            val active = recent > 0 && now - lastAt < 1100L
            val span = (now - oldest).coerceIn(450L, 2200L) / 1000.0
            return JSONObject()
                .put("bytes_total", bytes.get())
                .put("speed_bps", if (active) (recent / span).toLong() else 0L)
                .put("active", active)
                .put("expires_in", expiresIn())
        }
    }

    private val sessions = ConcurrentHashMap<String, Session>()
    private val media = ConcurrentHashMap<String, MediaRef>()
    private val cache = ConcurrentHashMap<String, Pair<Long, LumenExtractors.Result>>()
    private val assetEtags = ConcurrentHashMap<String, String>()
    @Volatile private var lastEvictAt = 0L
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var pool: java.util.concurrent.ExecutorService? = null
    @Volatile private var appContext: Context? = null
    @Volatile var port: Int = 0; private set

    private fun evictExpired(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastEvictAt < 60_000L) return
        lastEvictAt = now
        val expiredSids = HashSet<String>()
        sessions.entries.forEach { (id, s) ->
            if (now - s.createdAt > SESSION_TTL_MS) expiredSids.add(id)
        }
        expiredSids.forEach { sessions.remove(it) }
        if (expiredSids.isNotEmpty() || media.size > 4096) {
            media.entries.removeIf { !sessions.containsKey(it.value.sessionId) }
        }
        cache.entries.removeIf { now - it.value.first > CACHE_TTL_MS }
    }

    /** 检查签名 CDN URL（如 YouTube expire= / Instagram oe=）是否已临近或超过过期时间。 */
    internal fun isUrlExpired(url: String, nowEpochSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return false
        for (part in query.split('&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq).lowercase()
            val v = part.substring(eq + 1).substringBefore('#')
            val expSec = when (k) {
                "expire", "expires", "deadline" -> v.toLongOrNull()
                "oe" -> v.toLongOrNull(16)
                else -> null
            } ?: continue
            if (expSec in 1_500_000_000L..4_000_000_000L && expSec <= nowEpochSec + 60L) {
                return true
            }
        }
        return false
    }

    private fun hasExpiredSignedUrl(result: LumenExtractors.Result): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        return result.candidates.any { c ->
            isUrlExpired(c.url, nowSec) || (c.audioUrl != null && isUrlExpired(c.audioUrl, nowSec))
        }
    }

    /** 启动（幂等）；返回监听端口。失败返回 0，UI 会显示明确错误态而不是黑屏。 */
    fun start(ctx: Context): Int {
        val app = ctx.applicationContext
        appContext = app
        LumenExtractors.appContext = app
        LumenExtractors.siteProvider = { host -> YtDlpUpdater.isKnownSite(app, host) }
        YtDlpEngine.warmUp(app)
        YtDlpUpdater.autoUpdateAsync(app)
        if (running.get() && port > 0) return port
        return try {
            val s = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
            s.soTimeout = 0
            serverSocket = s
            port = s.localPort
            running.set(true)
            pool = Executors.newFixedThreadPool(24)
            Thread({ acceptLoop(s) }, "duplayer-lumen-accept").apply { isDaemon = true }.start()
            android.util.Log.i(TAG, "local resolver ready on 127.0.0.1:$port")
            port
        } catch (e: Throwable) {
            android.util.Log.e(TAG, "start failed: ${e.message}")
            running.set(false); 0
        }
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { pool?.shutdownNow() }
        pool = null
        port = 0
        sessions.clear(); media.clear(); cache.clear()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running.get()) {
            val client = try { s.accept() } catch (_: Throwable) { break }
            try {
                client.soTimeout = 45_000
                client.tcpNoDelay = true
                client.sendBufferSize = 64 * 1024
                client.receiveBufferSize = 64 * 1024
                pool?.execute { handle(client) }
            } catch (_: Throwable) { runCatching { client.close() } }
        }
    }

    // ------------------------------------------------------------------ 路由
    private class Req(
        val method: String, val path: String, val query: String, val headers: Map<String, String>, val body: ByteArray
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun queryParam(name: String): String? = query.split('&')
            .firstOrNull { it.substringBefore('=').equals(name, ignoreCase = true) }
            ?.substringAfter('=', "")
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
    }

    private fun handle(socket: Socket) {
        val out = socket.getOutputStream()
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val line = readLine(input) ?: return
            val parts = line.split(' ')
            if (parts.size < 2) return
            val hs = HashMap<String, String>()
            while (true) {
                val h = readLine(input) ?: break
                if (h.isEmpty()) break
                val i = h.indexOf(':')
                if (i > 0) hs[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
            }
            val len = hs["content-length"]?.toIntOrNull()?.coerceIn(0, 2 * 1024 * 1024) ?: 0
            val body = ByteArray(len)
            if (len > 0) {
                var off = 0
                while (off < len) {
                    val n = input.read(body, off, len - off)
                    if (n <= 0) break
                    off += n
                }
            }
            val rawTarget = parts[1]
            val req = Req(
                parts[0].uppercase(),
                rawTarget.substringBefore('?'),
                rawTarget.substringAfter('?', ""),
                hs,
                body
            )
            route(req, out)
        } catch (_: Throwable) {
            runCatching {
                json(out, 500, errorBody("INTERNAL", "解析服务内部出了点问题", "请稍后重试，或重新解析一次。"))
            }
        } finally {
            runCatching { out.flush() }
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) {
                val s = buf.toString("ISO-8859-1")
                return if (s.endsWith("\r")) s.dropLast(1) else s
            }
            buf.write(c)
            if (buf.size() > 16 * 1024) return null
        }
    }

    private fun route(req: Req, out: OutputStream) = when {
        req.path == "/api/health" -> {
            evictExpired()
            json(out, 200, JSONObject()
                .put("ok", true).put("version", "3.43-duplayer")
                .put("yt_dlp", appContext?.let { YtDlpUpdater.installedVersion(it) } ?: YtDlpUpdater.BASELINE_VERSION)
                .put("engine_ready", YtDlpEngine.isReady())
                .put("engine_error", YtDlpEngine.lastError().orEmpty())
                .put("proxy", appContext?.let { NetworkProxy.effectiveProxy(it)?.maskedUrl() ?: "" } ?: "")
                .put("sites", appContext?.let { YtDlpUpdater.siteKeys(it).size } ?: 0)
                .put("sessions", sessions.size)
                .put("cache_entries", cache.size).put("time", System.currentTimeMillis() / 1000))
        }

        req.path == "/api/proxy" && req.method == "GET" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, NetworkProxy.statusJson(ctx))
        }
        req.path == "/api/proxy" && req.method == "POST" -> apiProxySave(req, out)
        req.path == "/api/proxy/test" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, NetworkProxy.testConnectivity(ctx))
        }

        req.path == "/api/yt-dlp/status" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, YtDlpUpdater.status(ctx).put("ok", true))
        }
        req.path == "/api/yt-dlp/check" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, YtDlpUpdater.check(ctx))
        }
        req.path == "/api/yt-dlp/update" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, YtDlpUpdater.update(ctx))
        }
        req.path == "/api/yt-dlp/sites" -> {
            val ctx = appContext
            val keys = if (ctx != null) YtDlpUpdater.siteKeys(ctx) else emptySet()
            val arr = JSONArray(); keys.forEach { arr.put(it) }
            json(out, 200, JSONObject().put("ok", true).put("count", keys.size).put("sites", arr))
        }

        req.path == "/api/playback/report" && req.method == "POST" -> apiPlaybackReport(req, out)
        req.path == "/api/cookies" -> apiCookies(req, out)
        req.path == "/api/bilibili/status" && req.method == "GET" -> {
            val ctx = appContext
            if (ctx == null) json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
            else json(out, 200, BiliAuth.statusJson(ctx))
        }
        req.path == "/api/bilibili/cookies" -> apiBilibiliCookies(req, out)
        req.path == "/api/parse" && req.method == "POST" -> apiParse(req, out)

        req.path.startsWith("/api/sessions/") && req.path.endsWith("/stats") -> {
            val id = req.path.removePrefix("/api/sessions/").removeSuffix("/stats")
            val s = sessions[id]
            if (s == null) json(out, 404, errorBody("SESSION_EXPIRED", "播放会话已过期", "重新解析即可继续观看。"))
            else json(out, 200, s.stats())
        }

        req.path.startsWith("/api/sessions/") && req.method == "DELETE" -> {
            deleteSession(req.path.removePrefix("/api/sessions/"))
            head(out, 204, "application/json", 0)
        }

        req.path.startsWith("/api/stream/") -> apiStream(req, out)

        else -> static(req, out)
    }

    private fun apiProxySave(req: Req, out: OutputStream) {
        val ctx = appContext
            ?: return json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
        val payload = runCatching { JSONObject(String(req.body, Charsets.UTF_8)) }.getOrNull()
            ?: return json(out, 400, errorBody("BAD_INPUT", "代理配置格式不对", "请检查输入后重试。"))
        try {
            val current = NetworkProxy.loadConfig(ctx)
            val mode = payload.optString("mode", current.mode).trim().lowercase()
            val incomingUrl = if (payload.has("custom_url")) payload.optString("custom_url").trim() else current.customUrl
            // 若前端原样回传了脱敏后的 custom_url（含 ***），保留既有真实凭据，不覆写成明文 ***
            val currentMasked = NetworkProxy.parseProxyUrl(current.customUrl)?.maskedUrl()
            val customUrl = if (!currentMasked.isNullOrBlank() && incomingUrl == currentMasked) {
                current.customUrl
            } else {
                incomingUrl
            }
            val forceIpv4 = if (payload.has("force_ipv4")) payload.optBoolean("force_ipv4", false) else current.forceIpv4
            val autoUpdate = if (payload.has("auto_update")) payload.optBoolean("auto_update", true) else current.autoUpdate
            NetworkProxy.saveConfig(ctx, NetworkProxy.Config(mode, customUrl, forceIpv4, autoUpdate))
            cache.clear()
            json(out, 200, NetworkProxy.statusJson(ctx).put("message", "代理与更新配置已保存并立即生效"))
        } catch (e: IllegalArgumentException) {
            json(out, 400, errorBody("BAD_PROXY", e.message ?: "代理地址格式无效", "示例：http://127.0.0.1:7890 或 socks5://127.0.0.1:10808"))
        } catch (e: Throwable) {
            json(out, 500, errorBody("INTERNAL", "保存代理配置失败：${e.message ?: "未知错误"}", "请稍后重试。"))
        }
    }

    /** 前端把播放器真实回调的宽高、实际档位与故障切换证据回写，作为可追溯日志证据。 */
    private fun apiPlaybackReport(req: Req, out: OutputStream) {
        val p = runCatching { JSONObject(String(req.body, Charsets.UTF_8)) }.getOrNull()
            ?: return json(out, 400, errorBody("BAD_INPUT", "上报格式不对", "检查请求后重试。"))
        val s = sessions[p.optString("session_id")]
            ?: return json(out, 404, errorBody("SESSION_EXPIRED", "播放会话已过期", "重新解析即可继续观看。"))
        val w = p.optInt("width", 0); val h = p.optInt("height", 0)
        if (w > 0 && h > 0) s.playbackResolution = "${w}×${h}"
        p.optString("evidence").takeIf { it.isNotBlank() }?.let { s.evidence += it }
        p.optJSONArray("evidence")?.let { a ->
            for (i in 0 until a.length()) a.optString(i).takeIf(String::isNotBlank)?.let { s.evidence += it }
        }
        android.util.Log.i("DULUMEN", "playback sid=${s.id} real=${s.playbackResolution} " +
            "evidence=${s.evidence.takeLast(3).joinToString(" | ")}")
        json(out, 200, JSONObject().put("ok", true)
            .put("playback_resolution", s.playbackResolution)
            .put("evidence_count", s.evidence.size))
    }

    /** Cookies 是用户显式提供的可选身份验证输入，支持多站点分别加密存储、明确披露、按站点或全部随时清除。 */
    private fun apiCookies(req: Req, out: OutputStream) {
        val ctx = appContext ?: return json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
        fun cookiesStatusJson(): JSONObject {
            val sites = CookieVault.configuredSites(ctx)
            return JSONObject().put("ok", true)
                .put("configured", sites.isNotEmpty())
                .put("sites", JSONArray(sites))
                .put("disclosure", CookieVault.DISCLOSURE)
        }
        when (req.method) {
            "GET" -> json(out, 200, cookiesStatusJson())
            "DELETE" -> {
                val bodySite = runCatching { JSONObject(String(req.body, Charsets.UTF_8)).optString("site") }.getOrNull()
                val targetSite = req.queryParam("site") ?: bodySite?.takeIf { it.isNotBlank() }
                if (!targetSite.isNullOrBlank()) CookieVault.clearSite(ctx, targetSite)
                else CookieVault.clear(ctx)
                cache.clear()
                json(out, 200, cookiesStatusJson().put("message",
                    if (!targetSite.isNullOrBlank()) "已清除 $targetSite 的本机 Cookies" else "已清除全部站点 Cookies"))
            }
            "POST" -> {
                val p = runCatching { JSONObject(String(req.body, Charsets.UTF_8)) }.getOrNull()
                    ?: return json(out, 400, errorBody("BAD_INPUT", "格式不对", "检查输入后重试。"))
                val cookies = p.optString("cookies").trim()
                val rawSite = p.optString("site").trim()
                if (cookies.isBlank()) {
                    if (rawSite.isNotBlank()) CookieVault.clearSite(ctx, rawSite)
                    else CookieVault.clear(ctx)
                    cache.clear()
                    return json(out, 200, cookiesStatusJson().put("message",
                        if (rawSite.isNotBlank()) "已清除 $rawSite 的 Cookies" else "已清除全部 Cookies"))
                }
                val site = CookieScope.site(rawSite)
                    ?: return json(out, 400, errorBody("BAD_INPUT", "缺少 Cookie 所属站点", "请提供 site，例如 youtube.com、x.com 或 instagram.com。"))
                val ok = CookieVault.save(ctx, site, cookies)
                if (!ok) return json(out, 500, errorBody("INTERNAL", "加密存储失败", "请稍后重试。"))
                cache.clear()
                json(out, 200, cookiesStatusJson().put("message", "已加密保存 $site 的本机 Cookies"))
            }
            else -> json(out, 405, errorBody("BAD_INPUT", "不支持的方法", "使用 GET / POST / DELETE。"))
        }
    }

    /** B 站官方登录页完成后的会话 Cookie 落库/查询/退出；加密存储，仅本机使用。 */
    private fun apiBilibiliCookies(req: Req, out: OutputStream) {
        val ctx = appContext ?: return json(out, 500, errorBody("INTERNAL", "服务尚未就绪", "重新进入功能页。"))
        when (req.method) {
            "GET" -> json(out, 200, BiliAuth.statusJson(ctx))
            "DELETE" -> {
                BiliAuth.clear(ctx)
                clearBilibiliWebViewCookies()
                cache.clear()
                json(out, 200, BiliAuth.statusJson(ctx).put("message", "已退出哔哩哔哩登录并清除本机会话"))
            }
            "POST" -> {
                val p = runCatching { JSONObject(String(req.body, Charsets.UTF_8)) }.getOrNull()
                    ?: return json(out, 400, errorBody("BAD_INPUT", "登录态格式不对", "重新打开登录页再试一次。"))
                val cookie = p.optString("cookies").trim()
                if (cookie.isBlank()) {
                    BiliAuth.clear(ctx); clearBilibiliWebViewCookies(); cache.clear()
                    return json(out, 200, BiliAuth.statusJson(ctx).put("message", "已清除本机会话"))
                }
                if (!BiliCookies.isLoggedIn(BiliCookies.sanitize(cookie))) {
                    return json(out, 400, errorBody("BILI_LOGIN_INCOMPLETE",
                        "登录尚未完成（没有检测到完整会话）", "请等待网页登录成功后再关闭登录页。"))
                }
                if (!BiliAuth.save(ctx, cookie)) {
                    return json(out, 500, errorBody("INTERNAL", "登录态加密保存失败", "请重试或检查设备存储空间。"))
                }
                cache.clear()
                json(out, 200, BiliAuth.statusJson(ctx).put("message", "哔哩哔哩登录成功，后续解析将自动复用"))
            }
            else -> json(out, 405, errorBody("BAD_INPUT", "不支持的方法", "使用 GET / POST / DELETE。"))
        }
    }

    /** 退出 B 站时同步过期 WebView CookieManager 里的 bilibili 会话 Cookie，避免下次打开登录页自动复用旧号。 */
    private fun clearBilibiliWebViewCookies() {
        runCatching {
            val cm = android.webkit.CookieManager.getInstance()
            val domains = listOf("https://www.bilibili.com", "https://passport.bilibili.com", "https://api.bilibili.com")
            val keys = listOf("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5", "sid")
            for (d in domains) {
                for (k in keys) {
                    cm.setCookie(d, "$k=; Max-Age=0; Path=/; Domain=.bilibili.com")
                    cm.setCookie(d, "$k=; Max-Age=0; Path=/")
                }
            }
            cm.flush()
        }
    }

    // ------------------------------------------------------------------ 解析
    private fun apiParse(req: Req, out: OutputStream) {
        evictExpired()
        val started = System.currentTimeMillis()
        val payload = runCatching { JSONObject(String(req.body, Charsets.UTF_8)) }.getOrNull()
            ?: return json(out, 400, errorBody("BAD_INPUT", "请求格式不对", "重新粘贴链接再试一次。"))
        val text = payload.optString("url").trim()
        val part = payload.optInt("part", 0).takeIf { it > 0 }
        val force = payload.optBoolean("force", false)
        try {
            val rawUrl = LumenExtractors.extractUrl(text)
                ?: throw LumenExtractors.badInput("没有识别到有效链接，请粘贴完整的 http/https 视频链接")
            val normalized = LumenExtractors.normalizeUrl(rawUrl)
            val key = "$normalized|p=${part ?: ""}"
            val now = System.currentTimeMillis()
            val cached = if (force) null else cache[key]?.takeIf {
                now - it.first < CACHE_TTL_MS && !hasExpiredSignedUrl(it.second)
            }
            val result: LumenExtractors.Result
            val hit: Boolean
            if (cached != null) {
                result = cached.second; hit = true
            } else {
                result = LumenExtractors.extractBlocking(text, part).first
                hit = false
                // v3.37：空结果（无候选、无图文、非嵌入）不写入缓存，避免「缓存命中却没有视频流」
                val playable = result.kind == "embed" || result.candidates.isNotEmpty() ||
                    result.gallery.isNotEmpty() ||
                    result.manifest?.let { it.videoCandidates.isNotEmpty() || it.galleryItems.isNotEmpty() } == true
                if (playable) cache[key] = System.currentTimeMillis() to result
            }
            val session = createSession(result, normalized)
            json(out, 200, publicSession(session, (System.currentTimeMillis() - started).toInt(), hit))
        } catch (e: LumenExtractors.ExtractException) {
            json(out, e.status.coerceIn(400, 599), errorBody(e.code, e.message ?: "解析失败", e.hint))
        } catch (e: Throwable) {
            json(out, 502, errorBody("UPSTREAM_ERROR", "解析失败：${e.message ?: "网络异常"}", "检查网络或代理后重试，或换一个片源。"))
        }
    }

    private fun createSession(result: LumenExtractors.Result, normalized: String): Session {
        val sid = token(14)
        val s = Session(sid, result, normalized)
        sessions[sid] = s
        if (result.kind == "embed") return s
        result.coverUrl?.takeIf { it.startsWith("http") }?.let {
            runCatching {
                val t = registerMedia(sid, it, result.coverHeaders, "image", "image/jpeg")
                s.coverToken = t
            }
        }
        result.candidates.forEach { c ->
            runCatching {
                val t = registerMedia(sid, c.url, c.headers,
                    if (c.kind == "hls") "hls" else "binary", c.mime, c.backups)
                val at = c.audioUrl?.takeIf { it.startsWith("http") }?.let { au ->
                    runCatching {
                        registerMedia(
                            sid, au,
                            c.audioHeaders.ifEmpty { c.headers },
                            "binary",
                            c.audioMime ?: "audio/mp4"
                        )
                    }.getOrNull()
                }
                s.variantTokens.add(t)
                s.audioTokens.add(at)
            }
        }
        result.gallery.forEach { g ->
            runCatching {
                val kind = if (g.type == "video") "binary" else "image"
                val mime = g.mime ?: if (g.type == "video") "video/mp4" else "image/jpeg"
                val ut = registerMedia(sid, g.url, g.headers, kind, mime)
                val mt = g.motionUrl?.takeIf { it.startsWith("http") }?.let { mu ->
                    runCatching {
                        registerMedia(
                            sid, mu,
                            g.motionHeaders.ifEmpty { g.headers },
                            "binary",
                            "video/mp4"
                        )
                    }.getOrNull()
                }
                s.galleryTokens.add(GalleryToken(g, ut, mt))
            }
        }
        result.bgmUrl?.takeIf { it.startsWith("http") }?.let { bgm ->
            runCatching {
                s.bgmToken = registerMedia(sid, bgm, result.bgmHeaders, "binary", "audio/mpeg")
            }
        }
        return s
    }

    private fun registerMedia(sid: String, url: String, headers: Map<String, String>,
                              kind: String, mime: String?,
                              backups: List<String> = emptyList()): String {
        val t = token(18)
        media[t] = MediaRef(sid, url, headers, kind, mime, backups)
        return t
    }

    private fun publicSession(s: Session, parseMs: Int, hit: Boolean): JSONObject {
        val m = s.result.manifest
        if (m != null) {
            val parts = JSONArray()
            s.result.parts.forEach { p -> parts.put(JSONObject().put("index", p.index).put("title", p.title)) }
            return ManifestJson.toSession(
                m,
                sessionId = s.id,
                url = s.url,
                videoUrls = s.variantTokens.map { "/api/stream/$it" },
                audioUrls = s.audioTokens.map { it?.let { t -> "/api/stream/$t" } },
                galleryUrls = s.galleryTokens.map { "/api/stream/${it.urlToken}" },
                motionUrls = s.galleryTokens.map { it.motionToken?.let { t -> "/api/stream/$t" } },
                coverUrl = s.coverToken?.let { "/api/stream/$it" },
                bgmUrl = s.bgmToken?.let { "/api/stream/$it" },
                parseMs = parseMs, cacheHit = hit, expiresIn = s.expiresIn(),
                sourceLabel = s.result.sourceLabel
            )
                .put("parts", parts)
                .put("selected_part", s.result.selectedPart ?: JSONObject.NULL)
                .put("embed_url", s.result.embedUrl ?: JSONObject.NULL)
                .put("playback_resolution", s.playbackResolution)
                .put("evidence", JSONArray().apply { s.evidence.forEach { put(it) } })
        }
        val variants = JSONArray()
        s.variantTokens.forEachIndexed { idx, t ->
            val ref = media[t] ?: return@forEachIndexed
            val c = s.result.candidates.getOrNull(idx)
            val at = s.audioTokens.getOrNull(idx)
            variants.put(JSONObject()
                .put("id", "v${variants.length() + 1}")
                .put("label", c?.label ?: "自动")
                .put("quality", c?.quality ?: "自动")
                .put("width", c?.width ?: JSONObject.NULL)
                .put("height", c?.height ?: JSONObject.NULL)
                .put("mime", ref.mime ?: if (ref.kind == "hls") "application/vnd.apple.mpegurl" else "video/mp4")
                .put("kind", if (ref.kind == "hls") "hls" else "binary")
                .put("size", c?.size ?: JSONObject.NULL)
                .put("bitrate", c?.bitrate ?: JSONObject.NULL)
                .put("url", "/api/stream/$t")
                .put("audio_url", at?.let { "/api/stream/$it" } ?: JSONObject.NULL)
                .put("audio_mime", c?.audioMime ?: JSONObject.NULL))
        }
        val gallery = JSONArray()
        s.galleryTokens.forEachIndexed { idx, gt ->
            gallery.put(JSONObject()
                .put("index", idx + 1)
                .put("type", gt.item.type)
                .put("url", "/api/stream/${gt.urlToken}")
                .put("motion_url", gt.motionToken?.let { "/api/stream/$it" } ?: JSONObject.NULL)
                .put("width", gt.item.width ?: JSONObject.NULL)
                .put("height", gt.item.height ?: JSONObject.NULL)
                .put("label", gt.item.label ?: JSONObject.NULL))
        }
        val parts = JSONArray()
        s.result.parts.forEach { p -> parts.put(JSONObject().put("index", p.index).put("title", p.title)) }
        val w = s.result.width; val h = s.result.height
        val orientation = if (w != null && h != null && h > w * 1.15) "portrait"
        else if (w != null && h != null && w > h * 1.15) "landscape"
        else if (w != null && h != null) "square" else "landscape"
        val r = s.result
        return JSONObject()
            .put("ok", true)
            .put("session_id", s.id)
            .put("url", s.url)
            .put("source", r.source)
            .put("source_label", r.sourceLabel)
            .put("title", r.title)
            .put("author", r.author)
            .put("cover", s.coverToken?.let { "/api/stream/$it" } ?: JSONObject.NULL)
            .put("duration", r.duration ?: JSONObject.NULL)
            .put("width", w ?: JSONObject.NULL)
            .put("height", h ?: JSONObject.NULL)
            .put("orientation", orientation)
            .put("kind", r.kind)
            .put("engine", r.engine)
            .put("variants", variants)
            .put("gallery", gallery)
            .put("bgm_url", s.bgmToken?.let { "/api/stream/$it" } ?: JSONObject.NULL)
            .put("embed_url", r.embedUrl ?: JSONObject.NULL)
            .put("parts", parts)
            .put("selected_part", r.selectedPart ?: JSONObject.NULL)
            .put("expires_in", s.expiresIn())
            .put("parse_ms", parseMs)
            .put("cache_hit", hit)
            .put("hud", r.kind != "embed")
    }

    private fun deleteSession(id: String) {
        sessions.remove(id)
        media.entries.removeIf { it.value.sessionId == id }
    }

    // ------------------------------------------------------------------ 媒体代理
    private fun apiStream(req: Req, out: OutputStream) {
        evictExpired()
        val t = req.path.removePrefix("/api/stream/")
        val ref = media[t]
        if (ref == null) return json(out, 410, errorBody("LINK_EXPIRED", "播放链接已过期", "重新解析即可继续观看。"))
        val session = sessions[ref.sessionId]
        if (session == null) return json(out, 410, errorBody("LINK_EXPIRED", "播放链接已过期", "重新解析即可继续观看。"))
        val headOnly = req.method == "HEAD"
        val base = LinkedHashMap(ref.headers)
        req.header("range")?.let { base["Range"] = it }
        req.header("if-range")?.let { base["If-Range"] = it }
        req.header("if-none-match")?.let { base["If-None-Match"] = it }
        base["Accept-Encoding"] = "identity"

        fun headerIgnoreCase(map: Map<String, String>, name: String): String? =
            map.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        // v3.43：大小写不敏感地移除敏感/冲突请求头，防止 lowercase "origin"/"cookie" 绕过降级策略
        val noOrigin = base.filterKeys { !it.equals("Origin", ignoreCase = true) }
        val stripped = base.filterKeys {
            !it.equals("Origin", ignoreCase = true) && !it.equals("Cookie", ignoreCase = true)
        }
        val minimal = LinkedHashMap<String, String>().apply {
            put("User-Agent", headerIgnoreCase(base, "User-Agent") ?: LumenExtractors.MOBILE_UA)
            headerIgnoreCase(base, "Referer")?.let { put("Referer", it) }
            put("Accept", "*/*")
            put("Accept-Encoding", "identity")
            headerIgnoreCase(base, "Range")?.let { put("Range", it) }
            headerIgnoreCase(base, "If-Range")?.let { put("If-Range", it) }
        }
        val strategies = listOf(base, noOrigin, stripped, minimal)
            .distinctBy { it.entries.sortedBy { e -> e.key.lowercase() }.toString() }
        val urls = (listOf(ref.url) + ref.backups).distinct().take(5)

        fun openConn(u: String, hd: Map<String, String>): HttpURLConnection =
            NetworkProxy.openConnection(appContext, u).apply {
                connectTimeout = 15_000
                readTimeout = 35_000
                instanceFollowRedirects = false
                requestMethod = if (headOnly) "HEAD" else "GET"
                setRequestProperty("Connection", "keep-alive")
                setRequestProperty("Accept", "*/*")
                hd.forEach { (k, v) -> setRequestProperty(k, v) }
            }

        // 跨站跳转时严禁携带 Cookie 与 Authorization（大小写不敏感）
        fun headersFor(start: String, next: String, hd: Map<String, String>): Map<String, String> =
            if (CookieScope.sameSite(java.net.URL(start).host, java.net.URL(next).host)) hd
            else hd.filterKeys {
                !it.equals("Cookie", ignoreCase = true) && !it.equals("Authorization", ignoreCase = true)
            }

        var lastCode = 0
        var lastErr = ""
        for (startUrl in urls) {
            for (hd in strategies) {
                var conn: HttpURLConnection? = null
                val connected: Pair<HttpURLConnection, Pair<Int, String>>? = try {
                    var current = startUrl
                    var c = openConn(current, hd)
                    conn = c
                    var code = c.responseCode
                    var hops = 0
                    while (code in 301..308 && hops < 5) {
                        val loc = c.getHeaderField("Location")
                        if (loc.isNullOrBlank()) break
                        c.disconnect()
                        current = LumenExtractors.absolutize(current, loc)
                        c = openConn(current, headersFor(startUrl, current, hd))
                        conn = c
                        code = c.responseCode
                        hops++
                    }
                    c to (code to current)
                } catch (e: Throwable) {
                    // 上游连接失败/超时/代理抖动：断开并继续尝试下一组策略或备用节点
                    lastErr = e.message ?: e.javaClass.simpleName
                    android.util.Log.d(TAG, "stream upstream error (${e.javaClass.simpleName}): $startUrl")
                    runCatching { conn?.disconnect() }
                    null
                }
                if (connected == null) continue

                val (c, pair) = connected
                val (code, current) = pair
                val failed = (code in 400..499 && code != 416) || code >= 500
                if (failed) {
                    lastCode = code
                    android.util.Log.d(TAG, "stream retry $code: $current")
                    runCatching { c.disconnect() }
                    // 404 / 410 资源不存在，换请求头无意义，直接切下一条备用地址
                    if (code == 404 || code == 410) break
                    continue
                }
                try {
                    proxyResponse(c, code, ref, session, req, out, current)
                } catch (e: Throwable) {
                    // 仅写回客户端失败（拖动进度/切档断开）时静默结束
                    android.util.Log.d(TAG, "stream client closed: ${e.javaClass.simpleName}")
                } finally {
                    runCatching { c.disconnect() }
                }
                return
            }
        }
        android.util.Log.d(TAG, "stream exhausted, last=$lastCode, err=$lastErr, urls=${urls.size}")
        val msg = if (lastCode > 0) "视频源拒绝访问（HTTP $lastCode）"
        else "无法连接视频源（${lastErr.take(80).ifBlank { "网络或代理超时" }}）"
        json(out, 502, errorBody("UPSTREAM_$lastCode", msg,
            "请检查「代理设置」并点击「重新解析」刷新播放地址。"))
    }

    private fun proxyResponse(conn: HttpURLConnection, code: Int, ref: MediaRef, session: Session,
                              req: Req, out: OutputStream, realUrl: String) {
        val ct = (conn.contentType ?: ref.mime ?: "application/octet-stream").substringBefore(';').trim()
        val urlLooksHls = ct.contains("mpegurl", true) || ct.contains("m3u8", true) ||
            realUrl.contains(".m3u8", true)
        val maybePlaylist = (ref.kind == "hls" || urlLooksHls) && code in 200..299 && req.method != "HEAD"
        if (code in 400..499 && code != 416) {
            val body = errorBody("UPSTREAM_${code}", "视频源拒绝访问（HTTP ${code}）", "链接可能已过期，重新解析即可继续观看。")
            return json(out, 502, body)
        }
        if (code >= 500) {
            return json(out, 502, errorBody("UPSTREAM_ERROR", "视频源暂时没有响应", "稍等几秒后重试，或重新解析。"))
        }
        if (maybePlaylist) {
            // 探测正文前 7 字节是否以 #EXTM3U 开头（支持无 .m3u8 后缀的 HLS 子清单，如 YouTube/X）
            val rawStream = BufferedInputStream(conn.inputStream, 64 * 1024)
            rawStream.mark(64)
            val peek = ByteArray(16)
            val peekLen = runCatching { rawStream.read(peek) }.getOrDefault(0)
            rawStream.reset()
            val headText = if (peekLen > 0) String(peek, 0, peekLen, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\t', '\r', '\n') else ""
            val isRealPlaylist = headText.startsWith("#EXTM3U") || urlLooksHls
            if (isRealPlaylist) {
                val bytes = runCatching {
                    val buf = ByteArrayOutputStream()
                    val tmp = ByteArray(16 * 1024)
                    var total = 0
                    while (total < 2_000_000) {
                        val n = rawStream.read(tmp, 0, minOf(tmp.size, 2_000_000 - total))
                        if (n <= 0) break
                        buf.write(tmp, 0, n); total += n
                    }
                    rawStream.close()
                    buf.toByteArray()
                }.getOrDefault(ByteArray(0))
                session.record(bytes.size.toLong())
                val rewritten = rewritePlaylist(String(bytes, Charsets.UTF_8), ref, session, realUrl)
                val outBytes = rewritten.toByteArray(Charsets.UTF_8)
                val extra = LinkedHashMap<String, String>()
                extra["Cache-Control"] = "no-store"
                extra["Access-Control-Allow-Origin"] = "*"
                writeHead(out, 200, "application/vnd.apple.mpegurl; charset=utf-8", outBytes.size.toLong(), extra)
                out.write(outBytes)
                return
            }
            // 非清单（例如分片），从已 reset 的流继续透传
            val extra = LinkedHashMap<String, String>()
            listOf("content-range", "accept-ranges", "etag", "last-modified").forEach { k ->
                conn.getHeaderField(k)?.let { extra[headerName(k)] = it }
            }
            if (!extra.containsKey("Accept-Ranges")) extra["Accept-Ranges"] = "bytes"
            extra["Cache-Control"] = "no-store"
            extra["Access-Control-Allow-Origin"] = "*"
            val len = conn.getHeaderFieldLong("Content-Length", -1L)
            writeHead(out, code, ct, len, extra)
            val buf = ByteArray(64 * 1024)
            rawStream.use { input ->
                while (true) {
                    val n = try { input.read(buf) } catch (_: Throwable) { -1 }
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    session.record(n.toLong())
                }
            }
            out.flush()
            return
        }
        val extra = LinkedHashMap<String, String>()
        listOf("content-range", "accept-ranges", "etag", "last-modified").forEach { k ->
            conn.getHeaderField(k)?.let { extra[headerName(k)] = it }
        }
        if (!extra.containsKey("Accept-Ranges")) extra["Accept-Ranges"] = "bytes"
        extra["Cache-Control"] = if (ref.kind == "image") "public, max-age=3600" else "no-store"
        extra["Access-Control-Allow-Origin"] = "*"
        val len = conn.getHeaderFieldLong("Content-Length", -1L)
        writeHead(out, code, ct, len, extra)
        if (req.method == "HEAD") return
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        if (stream == null) return
        val buf = ByteArray(64 * 1024)
        stream.use { input ->
            while (true) {
                val n = try { input.read(buf) } catch (_: Throwable) { -1 }
                if (n <= 0) break
                out.write(buf, 0, n)
                session.record(n.toLong())
            }
        }
        out.flush()
    }

    private val HLS_URI_RE = Regex("""URI="([^"]+)"""", RegexOption.IGNORE_CASE)

    /** 把清单里的每个 URL 换成同源 /api/stream 地址（分片/子清单/EXT-X-MAP/KEY 全覆盖）。 */
    private fun rewritePlaylist(text: String, ref: MediaRef, session: Session, base: String): String {
        val sb = StringBuilder()
        var nextLineIsVariantPlaylist = false
        text.lineSequence().forEach { raw ->
            val line = raw.trimEnd('\r')
            when {
                line.isBlank() -> sb.append(line).append('\n')
                line.startsWith("#") && line.contains("URI=\"", true) -> {
                    val isSubPlaylistTag = line.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                        line.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
                    val replaced = HLS_URI_RE.replace(line) { m ->
                        val abs = LumenExtractors.absolutize(base, m.groupValues[1])
                        val kind = if (isSubPlaylistTag || abs.contains(".m3u8", true)) "hls" else "binary"
                        val t = registerMedia(session.id, abs, ref.headers, kind, null)
                        "URI=\"/api/stream/$t\""
                    }
                    sb.append(replaced).append('\n')
                }
                line.startsWith("#") -> {
                    if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                        nextLineIsVariantPlaylist = true
                    }
                    sb.append(line).append('\n')
                }
                else -> {
                    val abs = LumenExtractors.absolutize(base, line.trim())
                    val isSub = nextLineIsVariantPlaylist || abs.contains(".m3u8", true)
                    nextLineIsVariantPlaylist = false
                    if (!abs.startsWith("http")) { sb.append(line).append('\n'); return@forEach }
                    val t = registerMedia(session.id, abs, ref.headers,
                        if (isSub) "hls" else "binary", null)
                    sb.append("/api/stream/$t").append('\n')
                }
            }
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 静态页面
    private fun static(req: Req, out: OutputStream) {
        val path = when (req.path) {
            "/" -> "index.html"
            "/sw.js" -> "sw.js"
            "/manifest.webmanifest" -> "manifest.webmanifest"
            "/favicon.ico" -> "static/icons/favicon.svg"
            else -> req.path.removePrefix("/")
        }
        if (path.contains("..") || path.startsWith("api/")) return json(out, 404, errorBody("NOT_FOUND", "页面不存在", "返回首页重试。"))
        val ctx = appContext
        val bytes = try {
            ctx?.assets?.open("lumen/$path")?.use { it.readBytes() }
        } catch (_: Throwable) { null }
        if (bytes == null) return json(out, 404, errorBody("NOT_FOUND", "页面不存在", "返回首页重试。"))
        val mime = when {
            path.endsWith(".html") -> "text/html; charset=utf-8"
            path.endsWith(".css") -> "text/css; charset=utf-8"
            path.endsWith(".js") -> "text/javascript; charset=utf-8"
            path.endsWith(".webmanifest") -> "application/manifest+json; charset=utf-8"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".png") -> "image/png"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".json") -> "application/json; charset=utf-8"
            else -> "application/octet-stream"
        }
        val extra = LinkedHashMap<String, String>()
        val longLived = path.startsWith("static/") && (
            path.contains("/vendor/") || path.endsWith(".woff2") ||
                path.endsWith(".png") || path.endsWith(".svg")
        )
        val revalidate = path.startsWith("static/") && (
            path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".txt")
        ) && !longLived
        extra["Cache-Control"] = if (longLived) "public, max-age=604800, immutable" else "no-cache"
        if (longLived || revalidate) {
            val tag = assetEtags.getOrPut(path) {
                "\"du333-${bytes.size}-${bytes.contentHashCode()}\""
            }
            extra["ETag"] = tag
        }
        if (path == "sw.js") extra["Service-Worker-Allowed"] = "/"
        val tag = extra["ETag"]
        if (tag != null && req.header("if-none-match") == tag) {
            return writeHead(out, 304, mime, 0, extra)
        }
        writeHead(out, 200, mime, bytes.size.toLong(), extra)
        if (req.method != "HEAD") out.write(bytes)
    }

    // ------------------------------------------------------------------ HTTP 基础
    private fun headerName(k: String): String = k.split('-').joinToString("-") { w ->
        w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    private fun writeHead(out: OutputStream, code: Int, mime: String, len: Long,
                          extra: Map<String, String> = emptyMap()) {
        val reason = when (code) {
            200 -> "OK"; 204 -> "No Content"; 206 -> "Partial Content"
            304 -> "Not Modified"; 404 -> "Not Found"
            410 -> "Gone"; 416 -> "Range Not Satisfiable"; 502 -> "Bad Gateway"
            400 -> "Bad Request"; 403 -> "Forbidden"; else -> "OK"
        }
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: ").append(mime).append("\r\n")
        if (len >= 0 && code != 304) sb.append("Content-Length: ").append(len).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        extra.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun head(out: OutputStream, code: Int, mime: String, len: Long) =
        writeHead(out, code, mime, len)

    private fun json(out: OutputStream, code: Int, obj: JSONObject) {
        val b = obj.toString().toByteArray(Charsets.UTF_8)
        writeHead(out, code, "application/json; charset=utf-8", b.size.toLong(),
            mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"))
        out.write(b)
    }

    private fun errorBody(code: String, message: String, hint: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message).put("hint", hint))

    private fun token(n: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val rnd = java.security.SecureRandom()
        val sb = StringBuilder()
        repeat(n) { sb.append(chars[rnd.nextInt(chars.length)]) }
        return sb.toString()
    }
}
