package com.duplayer.app.data.manifest

/**
 * 代理三态与 yt-dlp 端到端选路。
 *
 * 明确区分：TUN（系统 VPN 默认路由，不给 --proxy）、本地 HTTP、本地 SOCKS5h（DNS 走代理）。
 * 自动模式用「yt-dlp 本身」按 detected proxy → direct 顺序做端到端探测，
 * 谁在时限内返回合法 JSON 就把谁记为本次运行的生效路径；自定义模式失败绝不静默切换。
 */
enum class ProxyMode { TUN, LOCAL_HTTP, LOCAL_SOCKS5H, DIRECT }

data class ProxyPath(
    val mode: ProxyMode,
    /** 传给 yt-dlp --proxy 的完整地址；TUN/DIRECT 时为 null。 */
    val arg: String?,
    val masked: String,
    val detectedBy: String = ""
) {
    val isSocks: Boolean get() = mode == ProxyMode.LOCAL_SOCKS5H
    val isActive: Boolean get() = arg != null
}

data class YtDlpProbeResult(
    val validJson: Boolean,
    val stages: List<DiagnosticStage> = emptyList(),
    val error: String? = null,
    val elapsedMs: Long = 0,
    val rawBytes: Int = 0
)

/** 与生产解析完全相同的 yt-dlp 运行时；不允许用 Java HEAD 冒充。 */
interface YtDlpRunner {
    /** 用给定 --proxy 跑一次 --dump-single-json --skip-download，并返回 DNS/TLS/HTTP/extractor 阶段结果。 */
    fun probe(url: String, proxyArg: String?, timeoutMs: Long): YtDlpProbeResult
    /** 当前 yt-dlp 实际支持的 youtube:player_client 名称集合。 */
    fun supportedYoutubeClients(): Set<String>
    fun version(): String
}

interface LocalPortScanner { fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean }
interface TunDetector { fun vpnActive(): Boolean }

object ProxyPathResolver {
    /** 常见本地代理端口（Clash / V2Ray / Surge / Shadowsocks / mitmproxy / privoxy …）。 */
    val COMMON_PORTS = intArrayOf(7890, 7891, 7897, 1080, 10808, 10809, 8080, 8888, 8889, 3128, 2080, 20171, 33210)
    val HTTP_FIRST = intArrayOf(7890, 7897, 8080, 8888, 3128, 2080, 20171, 33210)
    val SOCKS_FIRST = intArrayOf(10808, 10809, 1080, 7891, 7890, 7897)

    fun detectLocal(
        scanner: LocalPortScanner?,
        systemProxy: String? = null,
        tun: TunDetector? = null
    ): List<ProxyPath> {
        val out = ArrayList<ProxyPath>()
        systemProxy?.takeIf { it.isNotBlank() }?.let { raw ->
            val s = raw.lowercase()
            val mode = when {
                s.startsWith("socks5") -> ProxyMode.LOCAL_SOCKS5H
                s.startsWith("http") -> ProxyMode.LOCAL_HTTP
                else -> ProxyMode.LOCAL_HTTP
            }
            val arg = if (mode == ProxyMode.LOCAL_SOCKS5H) forceSocks5h(raw) else raw
            out += ProxyPath(mode, arg, mask(arg), "system")
        }
        if (scanner != null) {
            for (p in HTTP_FIRST) {
                if (out.size >= 6) break
                if (scanner.isOpen("127.0.0.1", p, 220)) {
                    val arg = "http://127.0.0.1:$p"
                    if (out.none { it.arg == arg }) out += ProxyPath(ProxyMode.LOCAL_HTTP, arg, arg, "port-scan")
                }
            }
            for (p in SOCKS_FIRST) {
                if (out.size >= 8) break
                if (scanner.isOpen("127.0.0.1", p, 220)) {
                    val arg = "socks5h://127.0.0.1:$p"
                    if (out.none { it.arg == arg }) out += ProxyPath(ProxyMode.LOCAL_SOCKS5H, arg, arg, "port-scan")
                }
            }
        }
        if (out.isEmpty() && tun?.vpnActive() == true) {
            out += ProxyPath(ProxyMode.TUN, null, "TUN/VPN 默认路由", "vpn")
        }
        return out
    }

    /**
     * v3.37 自动模式候选路径排序（纯函数，便于单测）：
     * 系统代理优先；VPN/TUN 活跃时立刻把「默认路由（arg=null）」排在本地扫描端口之前，
     * 且无论候选多少，直连/TUN 兜底路径都必须保留在最多 4 条候选内。
     */
    fun autoCandidates(detected: List<ProxyPath>, tunActive: Boolean): List<ProxyPath> {
        val direct = ProxyPath(
            ProxyMode.DIRECT, null,
            if (tunActive) "TUN/VPN 默认路由" else "直连",
            if (tunActive) "vpn" else "fallback"
        )
        val system = detected.filter { it.detectedBy == "system" }.take(1)
        val locals = detected.filter { it.detectedBy != "system" }
        val out = ArrayList<ProxyPath>()
        out += system
        if (tunActive) out += direct
        val reserve = if (tunActive) 0 else 1
        val localCap = (4 - out.size - reserve).coerceAtLeast(0)
        out += locals.take(localCap)
        if (out.none { it.mode == ProxyMode.DIRECT }) out += direct
        return out.distinctBy { it.mode to it.arg }.take(4)
    }

    /** 本地 SOCKS 一律 socks5h://，DNS 解析走代理。 */
    fun forceSocks5h(raw: String): String = when {
        raw.startsWith("socks5://", true) -> "socks5h://" + raw.removePrefix("socks5://")
        raw.startsWith("socks4://", true) -> "socks4a://" + raw.removePrefix("socks4://")
        raw.startsWith("socks5h://", true) || raw.startsWith("socks4a://", true) -> raw
        else -> raw
    }

    fun mask(arg: String): String = arg.replace(Regex("""://([^/@]+)@"""), "://***@")

    data class Selection(
        val path: ProxyPath,
        val stages: List<DiagnosticStage>,
        val ok: Boolean,
        val note: String = ""
    )

    /**
     * 自动模式：detected proxy → direct，按序用真实 yt-dlp 探测，第一个返回合法 JSON 的即生效路径。
     * 自定义模式：只测给定路径，失败原样返回，不切到别的路径。
     * 直连模式：不测代理，直接返回 DIRECT（显式 --proxy "" 禁止读环境变量）。
     */
    fun select(
        runner: YtDlpRunner,
        probeUrl: String,
        candidates: List<ProxyPath>,
        mode: String,           // auto | custom | direct
        customPath: ProxyPath? = null,
        timeoutMs: Long = 12_000
    ): Selection {
        val stages = ArrayList<DiagnosticStage>()
        if (mode == "direct") {
            stages += DiagnosticStage("proxy-path", true, "direct (explicit --proxy \"\")")
            return Selection(ProxyPath(ProxyMode.DIRECT, null, "直连"), stages, true)
        }
        if (mode == "custom") {
            val p = customPath ?: return Selection(ProxyPath(ProxyMode.DIRECT, null, "直连"), stages, false, "自定义代理地址无效")
            val r = runner.probe(probeUrl, p.arg, timeoutMs)
            stages += r.stages
            stages += DiagnosticStage("proxy-path", r.validJson,
                "custom ${p.masked} validJson=${r.validJson} ${r.error.orEmpty()}", r.elapsedMs, "yt-dlp")
            return Selection(p, stages, r.validJson,
                if (r.validJson) "" else "自定义代理未返回合法 JSON（${r.error ?: "yt-dlp 探测失败"}）；未切换到其他路径")
        }
        val ordered = candidates + ProxyPath(ProxyMode.DIRECT, null, "直连", "fallback")
        for ((idx, p) in ordered.withIndex()) {
            val r = runner.probe(probeUrl, p.arg, timeoutMs)
            stages += r.stages
            stages += DiagnosticStage("proxy-path", r.validJson,
                "#${idx + 1} ${p.masked} (${p.mode}) validJson=${r.validJson} bytes=${r.rawBytes} ${r.error.orEmpty()}",
                r.elapsedMs, "yt-dlp")
            if (r.validJson) return Selection(p, stages, true, "自动选路命中 ${p.masked}")
        }
        return Selection(ProxyPath(ProxyMode.DIRECT, null, "直连"), stages, false,
            "所有候选路径均未返回合法 JSON")
    }

    /** 自检：复用生产 yt-dlp 运行时，逐阶段返回 DNS / TLS / HTTP / extractor，不再用 Java HEAD 代替。 */
    fun selfCheck(runner: YtDlpRunner, url: String, path: ProxyPath, timeoutMs: Long = 15_000): List<DiagnosticStage> {
        val r = runner.probe(url, path.arg, timeoutMs)
        val names = setOf("dns", "tls", "http", "extractor")
        val found = r.stages.map { it.name.lowercase() }.toSet()
        return r.stages.map { it.copy(resolver = it.resolver.ifBlank { "yt-dlp" }) } +
            names.filterNot { it in found }.map {
                DiagnosticStage(it, false, "yt-dlp 未提供该阶段独立结果", 0, "yt-dlp")
            }
    }
}

/** 动态构建 YouTube fallback 客户端：只用当前 yt-dlp 版本实际支持的名称，优先默认客户端。 */
object YouTubeClients {
    private val PREFERENCE = listOf(
        "tv_samsung", "tv_downgraded", "tv", "web_safari", "android_vr", "web",
        "ios", "visionos", "mweb", "tv_simply", "web_embedded", "android", "mweb_safari"
    )
    private val REMOVED = setOf("tv_embedded", "android_sdkless")

    fun supported(available: Set<String>): List<String> =
        PREFERENCE.filter { it in available && it !in REMOVED }

    /** 不传 --extractor-args 时为 yt-dlp 当前默认客户端；仅在失败后按支持集合动态组合。 */
    fun fallbackChains(available: Set<String>): List<List<String>> {
        val s = supported(available)
        if (s.isEmpty()) return emptyList()
        return listOf(s.take(2), s.drop(2).take(2), s.takeLast(2))
            .filter { it.isNotEmpty() }.distinct()
    }

    fun extractorArgs(clients: List<String>): String =
        "youtube:player_client=" + clients.joinToString(",")
}
