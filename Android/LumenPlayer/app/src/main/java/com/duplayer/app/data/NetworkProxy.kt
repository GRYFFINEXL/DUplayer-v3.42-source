package com.duplayer.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import com.duplayer.app.data.manifest.ProxyMode
import com.duplayer.app.data.manifest.ProxyPath
import com.duplayer.app.data.manifest.ProxyPathResolver
import com.duplayer.app.data.manifest.DiagnosticStage

/**
 * v3.30：统一网络代理管理器（yt-dlp 子进程 + 本地媒体代理 + GitHub 更新器 + 网页提取器共用）。
 *
 * 解决真机「开了代理仍然无法解析 / 无法播放 YouTube、X、Instagram、TikTok」的核心根因：
 *  1. youtubedl-android 启动的原生 Python 子进程不会读取 Android 的 ConnectivityManager
 *     系统代理，也不继承 Java ProxySelector；必须显式探测系统代理或用户自定义代理，
 *     并以 `--proxy` 传给 yt-dlp。
 *  2. SOCKS5 代理若以 `socks5://` 传给 yt-dlp，DNS 仍在本地解析，被污染域名会直接失败；
 *     自动转为 `socks5h://` 让 DNS 通过代理解析。
 *  3. 解析出的 CDN 媒体流（googlevideo / twimg / scontent / tiktokcdn）同样走同一代理，
 *     并支持 HTTP/SOCKS 鉴权与一键连通性测试。
 */
object NetworkProxy {

    const val MODE_AUTO = "auto"
    const val MODE_CUSTOM = "custom"
    const val MODE_DIRECT = "direct"

    data class Config(
        val mode: String = MODE_AUTO,
        val customUrl: String = "",
        val forceIpv4: Boolean = false,   // v3.34：默认不强制 IPv4
        val autoUpdate: Boolean = true
    )

    data class ParsedProxy(
        val rawUrl: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val user: String? = null,
        val pass: String? = null
    ) {
        val isSocks: Boolean
            get() = scheme == "socks5" || scheme == "socks5h" || scheme == "socks4" || scheme == "socks4a"

        /** 给 yt-dlp 使用的代理地址：SOCKS5 升级为 socks5h 以避免本地 DNS 污染。 */
        fun forYtDlp(): String {
            val ytScheme = when (scheme) {
                "socks5" -> "socks5h"
                "socks4" -> "socks4a"
                else -> scheme
            }
            val auth = if (!user.isNullOrEmpty()) {
                val p = pass.orEmpty()
                // user/pass 在 ParsedProxy 里是解码后的明文，拼回 URL 必须重新 percent-encode，
                // 否则密码含 @ : # 时会把 host 切断（旧实现原样拼，鉴权代理直接连不上）。
                "${encodeUserInfo(user)}:${encodeUserInfo(p)}@"
            } else ""
            return "$ytScheme://$auth${formatHost(host)}:$port"
        }

        /** 脱敏显示（隐藏密码）。 */
        fun maskedUrl(): String {
            val auth = if (!user.isNullOrEmpty()) "$user:***@" else ""
            return "$scheme://$auth${formatHost(host)}:$port"
        }

        fun toJavaProxy(): Proxy {
            val type = if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
            return Proxy(type, InetSocketAddress.createUnresolved(host.removePrefix("[").removeSuffix("]"), port))
        }
    }

    internal fun formatHost(host: String): String {
        val clean = host.trim().removePrefix("[").removeSuffix("]")
        return if (clean.contains(':')) "[$clean]" else clean
    }

    @Volatile private var cachedConfig: Config? = null

    private fun configFile(ctx: Context): File =
        File(File(ctx.applicationContext.filesDir, "ytdlp").apply { mkdirs() }, "proxy.json")

    fun loadConfig(ctx: Context?): Config {
        cachedConfig?.let { return it }
        if (ctx == null) return Config()
        val cfg = runCatching {
            val f = configFile(ctx)
            if (!f.isFile) return@runCatching Config()
            val j = JSONObject(f.readText())
            val mode = when (j.optString("mode").lowercase()) {
                MODE_CUSTOM -> MODE_CUSTOM
                MODE_DIRECT -> MODE_DIRECT
                else -> MODE_AUTO
            }
            Config(
                mode = mode,
                customUrl = j.optString("custom_url").trim(),
                forceIpv4 = j.optBoolean("force_ipv4", false),
                autoUpdate = j.optBoolean("auto_update", true)
            )
        }.getOrDefault(Config())
        cachedConfig = cfg
        return cfg
    }

    fun saveConfig(ctx: Context, cfg: Config): Config {
        val normalizedMode = when (cfg.mode.lowercase()) {
            MODE_CUSTOM -> MODE_CUSTOM
            MODE_DIRECT -> MODE_DIRECT
            else -> MODE_AUTO
        }
        val normalizedCustom = if (cfg.customUrl.isBlank()) "" else {
            normalizeProxyUrl(cfg.customUrl)
                ?: throw IllegalArgumentException("代理地址格式无效，示例：http://127.0.0.1:7890 或 socks5://127.0.0.1:10808")
        }
        val clean = Config(
            mode = normalizedMode,
            customUrl = normalizedCustom,
            forceIpv4 = cfg.forceIpv4,
            autoUpdate = cfg.autoUpdate
        )
        val j = JSONObject()
            .put("mode", clean.mode)
            .put("custom_url", clean.customUrl)
            .put("force_ipv4", clean.forceIpv4)
            .put("auto_update", clean.autoUpdate)
        runCatching { configFile(ctx).writeText(j.toString()) }
        cachedConfig = clean
        // 配置变化后旧选路/旧端口探测结果全部作废，下一次解析重新按新配置验证
        clearSelectedPath()
        // v3.32：只有自定义模式才安装代理认证；切到直连/自动时必须清掉之前进程级
        // Authenticator，否则残留凭据会被发给新代理或普通目标。
        applyAuthenticator(if (clean.mode == MODE_CUSTOM) parseProxyUrl(clean.customUrl) else null)
        return clean
    }

    fun isForceIpv4(ctx: Context?): Boolean = loadConfig(ctx).forceIpv4
    fun isAutoUpdateEnabled(ctx: Context?): Boolean = loadConfig(ctx).autoUpdate

    /** 规范化用户输入的代理字符串；允许省略协议（默认补 http://）。 */
    fun normalizeProxyUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        val parsed = parseProxyUrl(withScheme) ?: return null
        val auth = if (!parsed.user.isNullOrEmpty()) {
            "${encodeUserInfo(parsed.user)}:${encodeUserInfo(parsed.pass.orEmpty())}@"
        } else ""
        return "${parsed.scheme}://$auth${formatHost(parsed.host)}:${parsed.port}"
    }

    fun parseProxyUrl(raw: String?): ParsedProxy? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        return runCatching {
            val uri = URI(withScheme)
            val scheme = (uri.scheme ?: return null).lowercase()
            if (scheme !in setOf("http", "https", "socks5", "socks5h", "socks4", "socks4a")) return null
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.takeIf { it.isNotBlank() } ?: return null
            val port = uri.port
            if (port !in 1..65535) return null
            val userInfo = uri.rawUserInfo
            val user: String?
            val pass: String?
            if (!userInfo.isNullOrEmpty()) {
                // v3.32：URI.rawUserInfo 是 percent-encoded；Proxy-Authorization 用的是真实凭据，
                // 直接拿去鉴权会让 p%40ss 这样的密码永远 407。这里解码一次保存明文（只在内存）。
                val decoded = runCatching { decodeUserInfo(userInfo) }.getOrDefault(userInfo)
                val idx = decoded.indexOf(':')
                if (idx >= 0) {
                    user = decoded.substring(0, idx)
                    pass = decoded.substring(idx + 1)
                } else {
                    user = decoded
                    pass = ""
                }
            } else {
                user = null
                pass = null
            }
            ParsedProxy(withScheme, scheme, host, port, user, pass)
        }.getOrNull()
    }

    /** 探测 Android 系统代理（ConnectivityManager → JVM 属性 → 环境变量）。 */
    fun detectSystemProxy(ctx: Context?): ParsedProxy? {
        // 1) Android ConnectivityManager：v3.37 优先读取 per-network LinkProperties.httpProxy，
        //    再退回 defaultProxy（Android 10+ 上 defaultProxy 可能为 null 或滞后于当前网络）。
        if (ctx != null) {
            runCatching {
                val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val nets = ArrayList<android.net.Network>()
                    cm.activeNetwork?.let { nets.add(it) }
                    cm.allNetworks?.let { nets.addAll(it) }
                    for (n in nets) {
                        val hp = runCatching { cm.getLinkProperties(n)?.httpProxy }.getOrNull() ?: continue
                        val host = hp.host?.trim().orEmpty().removePrefix("[").removeSuffix("]")
                        val port = hp.port
                        if (host.isNotEmpty() && port in 1..65535) {
                            return ParsedProxy("http://${formatHost(host)}:$port", "http", host, port)
                        }
                    }
                    val info = cm.defaultProxy
                    val host = info?.host?.trim()?.removePrefix("[")?.removeSuffix("]")
                    val port = info?.port ?: -1
                    if (!host.isNullOrEmpty() && port in 1..65535) {
                        return ParsedProxy("http://${formatHost(host)}:$port", "http", host, port)
                    }
                }
            }
        }
        // 2) JVM system properties
        val sysCandidates = listOf(
            Triple("https.proxyHost", "https.proxyPort", "http"),
            Triple("http.proxyHost", "http.proxyPort", "http"),
            Triple("socksProxyHost", "socksProxyPort", "socks5")
        )
        for ((hk, pk, scheme) in sysCandidates) {
            val h = System.getProperty(hk)?.trim()?.removePrefix("[")?.removeSuffix("]")
            val p = System.getProperty(pk)?.trim()?.toIntOrNull()
            if (!h.isNullOrEmpty() && p != null && p in 1..65535) {
                return ParsedProxy("$scheme://${formatHost(h)}:$p", scheme, h, p)
            }
        }
        // 3) Environment variables
        for (envKey in listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy")) {
            val v = System.getenv(envKey)?.trim()
            if (!v.isNullOrEmpty()) {
                parseProxyUrl(v)?.let { return it }
            }
        }
        return null
    }

    /** 当前实际生效的（系统/自定义）代理；null 表示直连或走系统 TUN VPN 默认路由。 */
    fun effectiveProxy(ctx: Context?): ParsedProxy? {
        val cfg = loadConfig(ctx)
        return when (cfg.mode) {
            MODE_DIRECT -> null
            // 自定义地址无效就是失败，绝不静默回落到系统代理
            MODE_CUSTOM -> parseProxyUrl(cfg.customUrl)
            else -> detectSystemProxy(ctx)
        }
    }

    /** 明确的三态：TUN（系统 VPN 路由）/ 本地 HTTP / 本地 SOCKS5h。 */
    fun proxyMode(ctx: Context?): ProxyMode {
        ctx?.let { c -> validSelectedPath(c)?.let { return it.mode } }
        val cfg = loadConfig(ctx)
        if (cfg.mode == MODE_DIRECT) return ProxyMode.DIRECT
        val eff = effectiveProxy(ctx)
        return when {
            eff?.isSocks == true -> ProxyMode.LOCAL_SOCKS5H
            eff != null -> ProxyMode.LOCAL_HTTP
            ctx != null && activeProxyArg(ctx) != null -> ProxyMode.LOCAL_HTTP
            ctx != null && ManifestBridge.AndroidTunDetector(ctx).vpnActive() -> ProxyMode.TUN
            else -> ProxyMode.DIRECT
        }
    }

    @Volatile private var detectedCacheAt = 0L
    @Volatile private var detectedCache: List<ProxyPath> = emptyList()
    @Volatile private var detectedCacheVpn = false
    private val detectLock = Any()

    /** 常见本地端口扫描 + 系统代理，30 秒内复用结果；VPN 连接状态变化时立即重扫。 */
    fun detectLocalProxies(ctx: Context?): List<ProxyPath> {
        val now = System.currentTimeMillis()
        val vpnNow = ctx?.let {
            runCatching { ManifestBridge.AndroidTunDetector(it).vpnActive() }.getOrDefault(false)
        } ?: false
        if (now - detectedCacheAt < 30_000L && detectedCacheVpn == vpnNow && detectedCache.isNotEmpty()) {
            return detectedCache
        }
        synchronized(detectLock) {
            if (System.currentTimeMillis() - detectedCacheAt < 30_000L &&
                detectedCacheVpn == vpnNow && detectedCache.isNotEmpty()) {
                return detectedCache
            }
            val detected = ProxyPathResolver.detectLocal(
                scanner = if (ctx != null) ManifestBridge.AndroidPortScanner() else null,
                systemProxy = detectSystemProxy(ctx)?.forYtDlp(),
                tun = ctx?.let { ManifestBridge.AndroidTunDetector(it) }
            )
            detectedCache = detected
            detectedCacheVpn = vpnNow
            detectedCacheAt = System.currentTimeMillis()
            return detected
        }
    }

    // ------------------------------------------------------------------ 代理选路
    @Volatile private var selectedPath: ProxyPath? = null
    @Volatile private var selectedStages: List<DiagnosticStage> = emptyList()
    @Volatile private var selectedConfigKey: String? = null

    /** VPN 开关或系统代理变化后，旧的生效路径自动失效。 */
    private fun configKey(ctx: Context, cfg: Config): String {
        val vpn = runCatching { ManifestBridge.AndroidTunDetector(ctx).vpnActive() }.getOrDefault(false)
        val sys = runCatching { detectSystemProxy(ctx)?.forYtDlp() }.getOrNull().orEmpty()
        return "${cfg.mode}|${cfg.customUrl}|${cfg.forceIpv4}|$vpn|$sys"
    }

    private fun validSelectedPath(ctx: Context, cfg: Config = loadConfig(ctx)): ProxyPath? =
        selectedPath?.takeIf { selectedConfigKey == configKey(ctx, cfg) }

    fun effectivePathStages(): List<DiagnosticStage> = selectedStages
    fun currentSelectedPath(): ProxyPath? = selectedPath
    fun clearSelectedPath() {
        selectedPath = null
        selectedStages = emptyList()
        selectedConfigKey = null
        detectedCache = emptyList()
        detectedCacheVpn = false
        detectedCacheAt = 0L
    }

    /** 由真实 yt-dlp 解析成功后写回「本次生效路径」；失败不写。 */
    fun markSelectedPath(ctx: Context, path: ProxyPath, stages: List<DiagnosticStage> = emptyList()) {
        selectedPath = path
        selectedStages = stages
        selectedConfigKey = configKey(ctx, loadConfig(ctx))
    }

    /** 解析开始前按模式给出实际可尝试的代理路径（按优先级），不发起额外网络请求。 */
    fun candidatePaths(ctx: Context): List<ProxyPath> {
        val cfg = loadConfig(ctx)
        return when (cfg.mode) {
            MODE_DIRECT -> listOf(ProxyPath(ProxyMode.DIRECT, null, "直连", "direct"))
            MODE_CUSTOM -> {
                val raw = parseProxyUrl(cfg.customUrl)?.forYtDlp()
                if (raw.isNullOrBlank()) listOf(ProxyPath(ProxyMode.LOCAL_HTTP, null, "自定义代理地址无效", "custom"))
                else {
                    val mode = if (raw.startsWith("socks", true)) ProxyMode.LOCAL_SOCKS5H else ProxyMode.LOCAL_HTTP
                    listOf(ProxyPath(mode, raw, ProxyPathResolver.mask(raw), "custom"))
                }
            }
            else -> {
                val tunActive = runCatching {
                    ManifestBridge.AndroidTunDetector(ctx).vpnActive()
                }.getOrDefault(false)
                val detected = detectLocalProxies(ctx)
                    .filter { !it.arg.isNullOrBlank() }
                    .distinctBy { it.arg }
                ProxyPathResolver.autoCandidates(detected, tunActive)
            }
        }
    }

    /** 本次 parse/播放共用的实际代理参数：null 表示直连/TUN（不向 yt-dlp 传 --proxy）。 */
    fun activeProxyArg(ctx: Context?): String? {
        val cfg = loadConfig(ctx)
        if (cfg.mode == MODE_DIRECT) return null
        if (cfg.mode == MODE_CUSTOM) return parseProxyUrl(cfg.customUrl)?.forYtDlp()
        ctx?.let { c -> validSelectedPath(c, cfg)?.let { return it.arg } }
        val system = detectSystemProxy(ctx)?.forYtDlp()
        if (!system.isNullOrBlank()) return system
        // v3.37：系统 VPN/TUN 已连接时走默认路由（NO_PROXY），不再被未验证的本地扫描端口劫持；
        // 未开启 VPN 时才使用扫描到的本地 HTTP/SOCKS 代理。
        if (ctx != null && runCatching { ManifestBridge.AndroidTunDetector(ctx).vpnActive() }.getOrDefault(false)) {
            return null
        }
        return detectLocalProxies(ctx).firstOrNull { !it.arg.isNullOrBlank() }?.arg
    }

    /**
     * 测试/诊断用的路径选择：不发起探测、不阻塞，只反映当前已选路径或首个候选。
     * 真正是否可用由 testConnectivity 里与生产相同的 yt-dlp 探测决定。
     */
    fun selectEffectivePath(ctx: Context, probeUrl: String = "https://www.youtube.com/watch?v=BaW_jenozKc"): ProxyPath {
        val cfg = loadConfig(ctx)
        if (cfg.mode == MODE_DIRECT) return ProxyPath(ProxyMode.DIRECT, null, "直连", "direct")
        if (cfg.mode == MODE_CUSTOM) {
            return candidatePaths(ctx).firstOrNull()
                ?: ProxyPath(ProxyMode.LOCAL_HTTP, null, "自定义代理地址无效", "custom")
        }
        validSelectedPath(ctx, cfg)?.let { return it }
        return candidatePaths(ctx).firstOrNull() ?: ProxyPath(ProxyMode.DIRECT, null, "直连", "direct")
    }

    /** 兼容旧调用：给 yt-dlp / 诊断用的当前生效代理参数；null 表示直连或 TUN。 */
    fun effectiveYtDlpProxy(ctx: Context?): String? = activeProxyArg(ctx)

    private fun applyAuthenticator(proxy: ParsedProxy?) {
        if (proxy == null || proxy.user.isNullOrEmpty()) {
            runCatching { Authenticator.setDefault(null) }
            return
        }
        val u = proxy.user
        val p = proxy.pass.orEmpty().toCharArray()
        val expectedHost = proxy.host.removePrefix("[").removeSuffix("]")
        val expectedPort = proxy.port
        runCatching {
            Authenticator.setDefault(object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    if (requestorType != RequestorType.PROXY) return null
                    if (requestingPort > 0 && requestingPort != expectedPort) return null
                    val reqHost = requestingHost?.removePrefix("[")?.removeSuffix("]")
                    if (!reqHost.isNullOrBlank() && !reqHost.equals(expectedHost, ignoreCase = true)) {
                        return null
                    }
                    return PasswordAuthentication(u, p)
                }
            })
        }
    }

    /** 统一打开 HttpURLConnection：解析选路优先，其次自定义/系统/本地代理；没有代理时强制直连。 */
    fun openConnection(ctx: Context?, urlString: String): HttpURLConnection {
        val url = URL(urlString)
        val arg = try { activeProxyArg(ctx) } catch (_: Throwable) { null }
        val eff = arg?.let { parseProxyUrl(it) }
        if (eff == null) {
            return url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        }
        applyAuthenticator(eff)
        val conn = url.openConnection(eff.toJavaProxy()) as HttpURLConnection
        if (!eff.isSocks && !eff.user.isNullOrEmpty()) {
            val token = "${eff.user}:${eff.pass.orEmpty()}"
            val encoded = runCatching {
                Base64.encodeToString(token.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }.getOrElse {
                java.util.Base64.getEncoder().encodeToString(token.toByteArray(Charsets.UTF_8))
            }
            conn.setRequestProperty("Proxy-Authorization", "Basic $encoded")
        }
        return conn
    }

    fun statusJson(ctx: Context): JSONObject {
        val cfg = loadConfig(ctx)
        val parsedCustom = parseProxyUrl(cfg.customUrl)
        val sys = detectSystemProxy(ctx)
        val effectiveArg = try { activeProxyArg(ctx) } catch (_: Throwable) { null }
        val eff = effectiveArg?.let { parseProxyUrl(it) }
        val selected = validSelectedPath(ctx, cfg)
        val cookieSites = org.json.JSONArray().apply {
            CookieVault.configuredSites(ctx).forEach { put(it) }
        }
        return JSONObject()
            .put("ok", true)
            .put("mode", cfg.mode)
            .put("custom_url", parsedCustom?.maskedUrl() ?: cfg.customUrl)
            .put("custom_has_auth", !parsedCustom?.user.isNullOrEmpty())
            .put("force_ipv4", cfg.forceIpv4)
            .put("auto_update", cfg.autoUpdate)
            .put("system_proxy", sys?.maskedUrl() ?: "")
            .put("effective_proxy", eff?.maskedUrl() ?: "")
            .put("ytdlp_proxy", eff?.maskedUrl() ?: "")
            .put("path_mode", (selected?.mode ?: proxyMode(ctx)).name)
            .put("vpn_active", runCatching { ManifestBridge.AndroidTunDetector(ctx).vpnActive() }.getOrDefault(false))
            .put("selected_path", selected?.masked ?: "")
            .put("yt_dlp_version", YtDlpEngine.installedVersion(ctx))
            .put("cookies_disclosure", CookieVault.DISCLOSURE)
            .put("cookies_sites", cookieSites)
            .put("bilibili", BiliAuth.statusJson(ctx))
    }

    /**
     * 代理自检：复用生产解析同一个 yt-dlp 运行时，对给定真实测试视频做端到端解析，
     * 按「检测到的代理 → 直连」顺序尝试；只有返回合法 JSON 才视为可用并记录为本次路径。
     * 自定义模式只测自定义地址，失败不会自动切换。
     */
    fun testConnectivity(ctx: Context): JSONObject {
        val runner = ManifestBridge.AndroidYtDlpRunner(ctx)
        val cfg = loadConfig(ctx)
        val probeUrl = "https://www.youtube.com/watch?v=BaW_jenozKc"
        val candidates: List<ProxyPath> = when (cfg.mode) {
            MODE_DIRECT -> listOf(ProxyPath(ProxyMode.DIRECT, null, "直连", "direct"))
            MODE_CUSTOM -> {
                val raw = parseProxyUrl(cfg.customUrl)?.forYtDlp()
                if (raw.isNullOrBlank()) listOf(ProxyPath(ProxyMode.LOCAL_HTTP, null, "自定义代理地址无效", "custom"))
                else {
                    val mode = if (raw.startsWith("socks", true)) ProxyMode.LOCAL_SOCKS5H else ProxyMode.LOCAL_HTTP
                    listOf(ProxyPath(mode, raw, ProxyPathResolver.mask(raw), "custom"))
                }
            }
            else -> candidatePaths(ctx)
        }
        // 引擎起不来时代理根本没被测试，不能报成代理路径失败
        if (!YtDlpEngine.ensureReady(ctx)) {
            val why = YtDlpEngine.lastError().orEmpty()
            return org.json.JSONObject()
                .put("ok", false).put("all_ok", false)
                .put("effective_proxy", "").put("path_mode", "")
                .put("yt_dlp_version", runner.version())
                .put("stages", org.json.JSONArray().put(org.json.JSONObject()
                    .put("name", "engine").put("ok", false).put("detail", why)
                    .put("ms", 0).put("resolver", "yt-dlp")))
                .put("message", "yt-dlp 引擎未能启动，尚未测试代理：$why")
        }
        val allStages = ArrayList<DiagnosticStage>()
        var chosen: ProxyPath? = null
        var lastErr = ""
        for (p in candidates.take(4)) {
            val r = runner.probe(probeUrl, p.arg, 15_000)
            lastErr = r.error.orEmpty()
            allStages += DiagnosticStage(
                "route", r.validJson,
                "${p.masked} (${p.mode}) validJson=${r.validJson} ${r.error.orEmpty().take(120)}",
                r.elapsedMs, "yt-dlp"
            )
            allStages += r.stages.map { it.copy(detail = "${p.masked}: ${it.detail}".take(220)) }
            if (r.validJson) { chosen = p; break }
        }
        val arr = org.json.JSONArray()
        allStages.forEach { s ->
            arr.put(org.json.JSONObject()
                .put("name", s.name).put("ok", s.ok).put("detail", s.detail)
                .put("ms", s.elapsedMs).put("resolver", s.resolver))
        }
        val ok = chosen != null
        if (chosen != null) markSelectedPath(ctx, chosen, allStages)
        return org.json.JSONObject()
            .put("ok", ok)
            .put("all_ok", ok)
            .put("effective_proxy", chosen?.masked ?: "")
            .put("path_mode", chosen?.mode?.name.orEmpty())
            .put("yt_dlp_version", runner.version())
            .put("stages", arr)
            .put("message", if (ok) "yt-dlp 运行时自检通过（${chosen?.masked}）"
                else "yt-dlp 自检未通过：${lastErr.take(160).ifBlank { "所有候选路径均未返回合法 JSON" }}")
    }

}

private fun encodeUserInfo(s: String): String =
    URLEncoder.encode(s, "UTF-8").replace("+", "%20")

// URLDecoder 会把 '+' 当空格；userinfo 里 '+' 是字面量，先转义再解
private fun decodeUserInfo(s: String): String =
    URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
