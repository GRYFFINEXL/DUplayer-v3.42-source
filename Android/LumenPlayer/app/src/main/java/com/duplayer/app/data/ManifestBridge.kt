@file:Suppress("DEPRECATION")
package com.duplayer.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.duplayer.app.data.manifest.*
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * v3.34 Android 运行时适配层：把纯 JVM 的统一清单核心接到
 * NetworkProxy（探测传输）、真实 yt-dlp 运行时（代理选路 / 自检 / 客户端清单）、
 * 以及旧的 LumenExtractors.Result（渐进替换 LumenServer 与 UI 的契约）。
 */
object ManifestBridge {

    private const val TAG = "DuManifest"

    /** 用生产解析同一套 NetworkProxy 做 Range 探测；绝不硬编码 Content-Type。 */
    class AndroidProbeTransport(private val ctx: Context) : ProbeTransport {
        override fun rangeGet(url: String, headers: Map<String, String>, offset: Int, length: Int): ProbeResponse {
            val t0 = System.currentTimeMillis()
            return try {
                val c = NetworkProxy.openConnection(ctx, url) as HttpURLConnection
                c.connectTimeout = 4_000
                c.readTimeout = 6_000
                c.instanceFollowRedirects = true
                c.requestMethod = "GET"
                headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
                c.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
                c.setRequestProperty("Accept-Encoding", "identity")
                val status = c.responseCode
                val hd = LinkedHashMap<String, String>()
                c.headerFields.forEach { (k, v) -> if (!k.isNullOrBlank() && !v.isNullOrEmpty()) hd[k] = v.last() }
                val stream = if (status in 200..299) c.inputStream else c.errorStream
                val body = try {
                    if (stream == null) ByteArray(0) else stream.use { s ->
                        val buf = ByteArray(256)
                        var n = 0
                        while (n < buf.size) {
                            val r = s.read(buf, n, buf.size - n)
                            if (r < 0) break
                            n += r
                        }
                        buf.copyOf(n)
                    }
                } catch (_: Throwable) { ByteArray(0) }
                val finalUrl = c.url.toString()
                c.disconnect()
                ProbeResponse(status, finalUrl, hd, body,
                    countRedirects(hd), System.currentTimeMillis() - t0)
            } catch (t: Throwable) {
                ProbeResponse(0, url, emptyMap(), ByteArray(0), 0,
                    System.currentTimeMillis() - t0, t.message ?: "probe failed")
            }
        }
        private fun countRedirects(h: Map<String, String>): Int =
            h.entries.count { it.key.equals("Location", true) }
    }

    /** 与生产解析完全相同的 yt-dlp 可执行体（youtubedl-android 的 Python 子进程）。 */
    class AndroidYtDlpRunner(private val ctx: Context) : YtDlpRunner {
        override fun version(): String = YtDlpEngine.installedVersion(ctx)

        override fun probe(url: String, proxyArg: String?, timeoutMs: Long): YtDlpProbeResult {
            val t0 = System.currentTimeMillis()
            // 自检与正式解析共用同一个运行时：先确保引擎已初始化
            if (!YtDlpEngine.ensureReady(ctx)) {
                val ms = System.currentTimeMillis() - t0
                val msg = "yt-dlp 引擎初始化失败：${YtDlpEngine.lastError().orEmpty()}"
                return YtDlpProbeResult(false,
                    listOf(DiagnosticStage("engine", false, msg, ms, "yt-dlp")), msg, ms, 0)
            }
            val id = "du-probe-${UUID.randomUUID()}"
            val raw: String
            val errText: String
            val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
            val killer = YtDlpEngine.scheduleKill(id, timeoutMs.coerceAtLeast(3_000L)) {
                timedOut.set(true)
            }
            try {
                val req = YoutubeDLRequest(url).apply {
                    addOption("--dump-single-json")
                    addOption("--skip-download")
                    addOption("--no-playlist")
                    addOption("--socket-timeout", "8")
                    addOption("--retries", "1")
                    addOption("--extractor-retries", "1")
                    // Direct/TUN explicitly passes empty --proxy "" so stale env proxies never leak in
                    addOption("--proxy", proxyArg ?: "")
                }
                val r = YtDlpEngine.withReadLock { YoutubeDL.getInstance().execute(req, id) }
                raw = r.out.trim()
                errText = r.err.trim()
            } catch (t: Throwable) {
                val msg = if (timedOut.get()) "yt-dlp probe timed out after ${timeoutMs}ms"
                else (t.message ?: t.javaClass.simpleName)
                val ms = System.currentTimeMillis() - t0
                return YtDlpProbeResult(false, classifyProbeStages(msg, false, ms), msg, ms, 0)
            } finally {
                killer.cancel(false)
            }
            val json = extractProbeJson(raw)
            val valid = !timedOut.get() && json != null && (json.has("formats") || json.has("entries") || json.has("url"))
            val ms = System.currentTimeMillis() - t0
            val combined = listOf(errText, if (valid) "" else raw.take(500)).filter { it.isNotBlank() }.joinToString("\n")
            val stages = classifyProbeStages(combined, valid, ms)
            return YtDlpProbeResult(valid, stages, if (valid) null else combined.take(400).ifBlank { "yt-dlp 未返回合法 JSON" }, ms, raw.length)
        }

        private fun extractProbeJson(raw: String): JSONObject? {
            if (raw.isBlank()) return null
            runCatching { return JSONObject(raw) }.getOrNull()
            val start = raw.indexOf('{')
            val end = raw.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull()
        }

        /** 根据 yt-dlp 自身 stderr 归类阶段；只有 yt-dlp 返回合法 JSON 才算四阶段全通。 */
        private fun classifyProbeStages(text: String, valid: Boolean, ms: Long): List<DiagnosticStage> {
            val low = text.lowercase()
            val dnsFail = low.contains("failed to resolve") || low.contains("name or service not known") ||
                low.contains("getaddrinfo") || low.contains("nodename") || low.contains("temporary failure in name resolution") ||
                low.contains("no address associated")
            val tlsFail = low.contains("ssl") || low.contains("certificate") || low.contains("tls") ||
                low.contains("handshake")
            val httpFail = low.contains("timed out") || low.contains("timeout") ||
                low.contains("connection refused") || low.contains("unable to connect") ||
                low.contains("proxy") || low.contains("tunnel") || low.contains("network is unreachable") ||
                low.contains("connection reset") || low.contains("remote end closed")
            val httpErr = Regex("""(?i)http error (\d{3})""").find(text)?.value
            val dnsOk = valid || !dnsFail
            val tlsOk = valid || !tlsFail
            val httpOk = valid || (!dnsFail && !tlsFail && !httpFail) || httpErr != null
            val detail = text.lineSequence().firstOrNull { it.contains("ERROR", true) || it.contains("error", true) }
                ?.trim()?.take(180) ?: ""
            return listOf(
                DiagnosticStage("dns", dnsOk, if (dnsOk) "yt-dlp 域名解析完成" else detail, ms, "yt-dlp"),
                DiagnosticStage("tls", tlsOk, if (tlsOk) "yt-dlp TLS 握手完成" else detail, ms, "yt-dlp"),
                DiagnosticStage("http", httpOk, httpErr ?: if (httpOk) "yt-dlp HTTP 请求完成" else detail, ms, "yt-dlp"),
                DiagnosticStage("extractor", valid, if (valid) "yt-dlp 提取器返回合法 JSON" else detail.ifBlank { "未返回合法 JSON" }, ms, "yt-dlp")
            )
        }

        override fun supportedYoutubeClients(): Set<String> = YouTubeClients.currentClients(ctx)
    }

    class AndroidPortScanner : LocalPortScanner {
        override fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean = try {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Throwable) { false }
    }

    class AndroidTunDetector(private val ctx: Context) : TunDetector {
        override fun vpnActive(): Boolean {
            return try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return false
            fun isVpnNetwork(n: android.net.Network?): Boolean {
                if (n == null) return false
                val caps = cm.getNetworkCapabilities(n) ?: return false
                return caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            }
            // v3.37：部分 ROM 的 allNetworks 不含 VPN 网络，优先看 activeNetwork；
            // 再退回旧 API activeNetworkInfo.type 与 tun/ppp/wg 网卡，避免「已连 VPN 却识别不到」。
            if (isVpnNetwork(cm.activeNetwork)) return true
            if (cm.allNetworks?.any { isVpnNetwork(it) } == true) return true
            if (cm.activeNetworkInfo?.type == ConnectivityManager.TYPE_VPN) return true
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                for (nif in java.util.Collections.list(ifaces)) {
                    val name = nif.name?.lowercase() ?: continue
                    if (!nif.isUp) continue
                    if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("wg") ||
                        name.startsWith("utun") || name.startsWith("ipsec")) return true
                }
            }
                false
            } catch (_: Throwable) { false }
        }
    }

    // ------------------------------------------------------------ Result 适配

    /** 旧 Result → 采集来源，用于把平台补全解析器并入统一清单（而非二选一）。 */
    fun asCollectedSources(r: LumenExtractors.Result, tag: String): CollectedSources {
        val items = ArrayList<CollectedItem>()
        var order = 1
        r.candidates.forEach { c ->
            val compat = when (c.compatibility) {
                "NATIVE_MP4_H264_AAC" -> CompatibilityTier.NATIVE_MP4_H264_AAC
                "SINGLE_PLAYER_STREAM" -> CompatibilityTier.SINGLE_PLAYER_STREAM
                "SEPARATE_AUDIO" -> CompatibilityTier.SEPARATE_AUDIO
                "INVALID" -> CompatibilityTier.INVALID
                else -> if (c.audioUrl != null) CompatibilityTier.SEPARATE_AUDIO else CompatibilityTier.UNPROBED
            }
            items += CollectedItem(order++, tag, videos = listOf(
                VideoCandidate(
                    url = c.url, headers = c.headers,
                    width = c.width, height = c.height, fps = c.fps, bitrateKbps = c.bitrate,
                    vcodec = c.vcodec, acodec = c.acodec,
                    container = c.container ?: inferContainer(c.mime, c.kind), mime = c.mime,
                    requiresSeparateAudio = c.audioUrl != null,
                    audioUrl = c.audioUrl, audioHeaders = c.audioHeaders,
                    audioMime = c.audioMime,
                    sizeBytes = c.size, formatId = c.formatId,
                    backups = c.backups, isHls = c.kind == "hls",
                    compatibility = compat,
                    sourceExtractors = setOf(tag)
                )
            ))
        }
        r.gallery.forEach { g ->
            val type = when (g.type) {
                "live_photo" -> GalleryItemType.LIVE_PHOTO
                "video" -> GalleryItemType.VIDEO
                "animated_image" -> GalleryItemType.ANIMATED_IMAGE
                else -> GalleryItemType.IMAGE
            }
            items += CollectedItem(order++, tag, gallery = GalleryItem(
                order = items.size + 1, type = type, stillUrl = g.url, motionUrl = g.motionUrl,
                headers = g.headers, motionHeaders = g.motionHeaders,
                width = g.width, height = g.height, mime = g.mime, description = g.label,
                sourceExtractors = setOf(tag)
            ).normalized())
        }
        return CollectedSources(tag, items, r.title, r.author, r.coverUrl, r.duration)
    }

    private fun LumenExtractors.Candidate.requiresSeparateAudioCompat(): Boolean = !audioUrl.isNullOrBlank()

    private fun inferContainer(mime: String?, kind: String): String = when {
        kind == "hls" -> "hls"
        mime == "application/dash+xml" -> "mpd"
        mime == "video/webm" -> "webm"
        mime == "video/x-matroska" -> "mkv"
        mime == "video/quicktime" -> "mov"
        else -> "mp4"
    }

    private fun inferAudioMime(acodec: String?): String {
        val a = acodec.orEmpty().lowercase()
        return when {
            a.contains("opus") || a.contains("vorbis") || a.contains("webm") -> "audio/webm"
            a.contains("mp3") -> "audio/mpeg"
            a.contains("flac") -> "audio/flac"
            else -> "audio/mp4"
        }
    }

    /** 统一清单 → 旧 Result（渐进兼容 LumenServer / UI 的既有字段）。 */
    fun applyManifest(r: LumenExtractors.Result, m: MediaManifest): LumenExtractors.Result {
        val candidates = m.videoCandidates.map { c ->
            LumenExtractors.Candidate(
                url = c.url, headers = c.headers,
                kind = if (c.isHls || c.container == "hls") "hls" else "binary",
                label = "${c.tierLabel} · ${c.describe()}", quality = c.tierLabel,
                width = c.width, height = c.height, size = c.sizeBytes,
                mime = c.mime, bitrate = c.bitrateKbps, backups = c.backups,
                audioUrl = if (c.requiresSeparateAudio) c.audioUrl else null,
                audioHeaders = c.audioHeaders,
                audioMime = if (c.requiresSeparateAudio) (c.audioMime ?: inferAudioMime(c.acodec)) else null,
                vcodec = c.vcodec, acodec = c.acodec,
                container = c.container, fps = c.fps, formatId = c.formatId,
                compatibility = c.compatibility.name
            )
        }
        val gallery = m.galleryItems.map { g ->
            LumenExtractors.GalleryItem(
                url = g.stillUrl ?: g.motionUrl ?: "", headers = g.headers,
                type = when (g.type) {
                    GalleryItemType.LIVE_PHOTO -> "live_photo"
                    GalleryItemType.VIDEO -> "video"
                    GalleryItemType.ANIMATED_IMAGE -> "animated_image"
                    else -> "image"
                },
                motionUrl = g.motionUrl, motionHeaders = g.motionHeaders,
                width = g.width, height = g.height, mime = g.mime, label = g.description
            )
        }
        // Preserve official embed fallback (e.g., Douyin embed) when no direct video/gallery candidates exist
        if (candidates.isEmpty() && gallery.isEmpty() && r.kind == "embed" && !r.embedUrl.isNullOrBlank()) {
            return r
        }
        val first = m.videoCandidates.firstOrNull()
        val kind = when {
            gallery.isNotEmpty() && candidates.isNotEmpty() -> "mixed"
            gallery.isNotEmpty() -> "gallery"
            first?.isHls == true -> "hls"
            else -> "video"
        }
        return r.copy(
            title = m.title.ifBlank { r.title }, author = m.author.ifBlank { r.author },
            coverUrl = m.coverUrl ?: r.coverUrl, duration = m.durationSec ?: r.duration,
            width = first?.width ?: r.width, height = first?.height ?: r.height,
            kind = kind, engine = when {
                gallery.isNotEmpty() && candidates.isNotEmpty() -> "mixed"
                gallery.isNotEmpty() -> "gallery"
                first?.requiresSeparateAudio == true || first?.container == "mpd" -> "media3"
                first?.isHls == true -> "hls.js"
                else -> "native"
            },
            candidates = candidates, gallery = gallery,
            manifest = m
        )
    }

    /** 平台补全解析器与 yt-dlp 主结果合并：两边都跑，按稳定媒体身份去重，绝不二选一。 */
    fun merge(
        base: LumenExtractors.Result,
        extras: List<Pair<String, LumenExtractors.Result?>>,
        ctx: Context,
        resolverUsed: String,
        proxyPath: String,
        ytDlpVersion: String
    ): LumenExtractors.Result {
        val collected = ArrayList<CollectedSources>()
        // 主结果本身也作为一路来源
        collected += asCollectedSources(base, base.source.ifBlank { "yt-dlp" })
        val used = ArrayList<String>()
        for ((tag, r) in extras) {
            if (r == null) continue
            used += tag
            collected += asCollectedSources(r, tag)
        }
        val transport = AndroidProbeTransport(ctx)
        val m = ManifestCompiler.compile(collected, transport,
            resolverUsed = (listOf(resolverUsed, base.source) + used).filter { it.isNotBlank() }.distinct().joinToString("+"),
            proxyPath = proxyPath, ytDlpVersion = ytDlpVersion,
            durationSec = base.duration)
        return applyManifest(base, m)
    }
}

/** 从当前安装的 yt-dlp zipapp 里读出真实支持的 player_client 名称（动态，不硬编码）。 */
fun YouTubeClients.currentClients(ctx: Context): Set<String> = try {
    val file: File = YtDlpEngine.binaryFile(ctx)
    if (!file.isFile) emptySet()
    else java.util.zip.ZipFile(file).use { z ->
        val e = z.getEntry("yt_dlp/extractor/youtube/_base.py") ?: return emptySet()
        val s = z.getInputStream(e).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val i = s.indexOf("INNERTUBE_CLIENTS =")
        if (i < 0) emptySet()
        else Regex("""^\s{4}'([a-z0-9_]+)':""", RegexOption.MULTILINE)
            .findAll(s.substring(i, min(i + 80000, s.length)))
            .map { it.groupValues[1] }.toSet()
    }
} catch (_: Throwable) { emptySet() }

/** 探测超时守护：与生产解析使用同一个 YoutubeDL 进程销毁接口。 */
fun YoutubeDL.destroyOnTimeout(processId: String, afterMs: Long) {
    YtDlpEngine.scheduleKill(processId, afterMs)
}
