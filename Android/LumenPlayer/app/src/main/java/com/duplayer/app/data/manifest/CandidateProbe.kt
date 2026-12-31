package com.duplayer.app.data.manifest

import java.net.URI

/**
 * 稳定媒体身份：合并来自 yt-dlp 与平台补全解析器的结果时，按「媒体本身」去重，
 * 而不是按 URL 字符串去重（同一 CDN 资源常带不同签名 / 过期参数 / 镜像域名）。
 */
object MediaIdentity {
    private val VOLATILE_QUERY = setOf(
        "sig", "signature", "s", "se", "sp", "expire", "expires", "exp", "token", "tokens",
        "n", "pot", "ip", "cms_cdn", "cdn", "nonce", "timestamp", "ts", "_", "r", "rand",
        "session", "sessionid", "ss", "auth", "key", "hash", "verify", "st", "et", "t",
        "x-amz-signature", "x-amz-date", "x-amz-credential", "x-goog-signature",
        "awsaccesskeyid", "policy", "oe", "idp", "ctier", "lsig", "mh", "mm", "mn", "ms", "mv", "mvi", "pl", "aitags"
    )
    private val MIRROR_SUFFIX = Regex("""^(?:.*\.)?(googlevideo|twimg|scontent|tiktokcdn|byteimg|douyinvod|ixigua|snssdk|akamaihd|cloudfront|cdn)\.""", RegexOption.IGNORE_CASE)

    fun canonical(url: String): String = runCatching {
        val u = URI(url.trim().replace("\\u0026", "&").replace("&amp;", "&"))
        val host = (u.host ?: "").lowercase().removePrefix("www.")
        val path = (u.path ?: "/").trimEnd('/')
        val stableQuery = (u.rawQuery ?: "")
            .split('&')
            .filter { it.isNotBlank() }
            .mapNotNull { p ->
                val k = p.substringBefore('=').lowercase()
                val v = p.substringAfter('=', "")
                if (k in VOLATILE_QUERY || k.startsWith("x-amz") || k.startsWith("utm_")) null
                // yt-dlp / 各站的媒体 id 是稳定身份的一部分
                else if (k in setOf("id", "vid", "itag", "format", "quality", "aweme_id", "item_id", "video_id", "cid", "bv")) "$k=$v"
                else null
            }
            .sorted()
            .joinToString("&")
        val mirror = MIRROR_SUFFIX.find(host)?.groupValues?.getOrNull(1)?.lowercase() ?: host
        "$mirror$path" + if (stableQuery.isEmpty()) "" else "?$stableQuery"
    }.getOrDefault(url.lowercase().substringBefore('#'))

    /** 去重键 = 媒体本身，不含易变的 format_id：同一 URL 在不同提取器里 id 常不同。 */
    fun of(c: VideoCandidate): String = canonical(c.url)
    fun of(g: GalleryItem): String = "g|${canonical(g.stillUrl ?: g.motionUrl ?: "")}"
}

/** 可注入的探测传输层：Android 侧用 NetworkProxy.openConnection 实现，测试用本地 HTTP 服务实现。 */
interface ProbeTransport {
    /** 带 Range 的 GET；返回头、状态码、最终地址、重定向次数与最前若干字节。 */
    fun rangeGet(url: String, headers: Map<String, String>, offset: Int = 0, length: Int = 256): ProbeResponse
}

data class ProbeResponse(
    val status: Int,
    val finalUrl: String = "",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
    val redirectCount: Int = 0,
    val elapsedMs: Long = 0,
    val error: String? = null
)

/** 文件头/正文类型判定：HTML、JSON、403 页、空响应一律不是视频候选。 */
object HeaderClassifier {
    fun classify(status: Int, contentType: String?, body: ByteArray): HeaderKind {
        if (status == 401 || status == 403 || status == 429) return HeaderKind.FORBIDDEN
        if (status in 400..599 || status == 0) return HeaderKind.INVALID
        if (body.isEmpty()) return HeaderKind.EMPTY
        val ct = contentType.orEmpty().lowercase().substringBefore(';').trim()
        if (ct == "text/html" || ct == "application/xhtml+xml") return HeaderKind.HTML
        if (ct.startsWith("application/json") || ct == "text/json" || ct.contains("+json")) return HeaderKind.JSON
        val head = body.take(512).toByteArray()
        val text = String(head, Charsets.ISO_8859_1).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (text.startsWith("<!doctype", true) || text.startsWith("<html", true) ||
            text.startsWith("<error", true) || text.startsWith("<script", true)) return HeaderKind.HTML
        if (text.startsWith("{") || text.startsWith("[")) return HeaderKind.JSON
        if (text.startsWith("#EXTM3U")) return HeaderKind.HLS
        if (text.startsWith("<?xml") && text.contains("<MPD", true)) return HeaderKind.MPD
        // ISO-BMFF: 4..8 == 'ftyp'
        if (body.size >= 12 && body[4] == 'f'.code.toByte() && body[5] == 't'.code.toByte() &&
            body[6] == 'y'.code.toByte() && body[7] == 'p'.code.toByte()) {
            return if (ct.startsWith("audio/")) HeaderKind.AUDIO else HeaderKind.MP4
        }
        // WebM / Matroska EBML
        if (body.size >= 4 && body[0] == 0x1A.toByte() && body[1] == 0x45.toByte() &&
            body[2] == 0xDF.toByte() && body[3] == 0xA3.toByte()) return HeaderKind.WEBM
        // MPEG-TS sync byte 0x47, 188-byte packet cadence (needs index 188 -> size >= 189)
        if (body.size >= 189 && body[0] == 0x47.toByte() && body[188] == 0x47.toByte()) return HeaderKind.MPEG_TS
        // Check image magic BEFORE 0xFF audio sync word so JPEG (FF D8 FF) is never misclassified
        if (body.size >= 3 && body[0] == 0xFF.toByte() && body[1] == 0xD8.toByte() && body[2] == 0xFF.toByte()) return HeaderKind.IMAGE
        if (body.size >= 8 && body[0] == 0x89.toByte() && String(body.copyOfRange(1, 4), Charsets.ISO_8859_1) == "PNG") return HeaderKind.IMAGE
        if (body.size >= 12 && String(body.copyOfRange(0, 4), Charsets.ISO_8859_1) == "RIFF" &&
            String(body.copyOfRange(8, 12), Charsets.ISO_8859_1) == "WEBP") return HeaderKind.IMAGE
        if (body.size >= 6 && (String(body.copyOfRange(0, 6), Charsets.ISO_8859_1) == "GIF87a" ||
                String(body.copyOfRange(0, 6), Charsets.ISO_8859_1) == "GIF89a")) return HeaderKind.IMAGE
        // MP3 / ADTS AAC audio frame sync (FF E0..FF, excluding JPEG FF D8 above) or ID3 tag
        if (body.size >= 3 && ((body[0] == 0xFF.toByte() && (body[1].toInt() and 0xE0) == 0xE0) ||
                (body[0] == 'I'.code.toByte() && body[1] == 'D'.code.toByte() && body[2] == '3'.code.toByte()))) {
            return HeaderKind.AUDIO
        }
        return when {
            ct.startsWith("video/mp4") || ct == "application/mp4" -> HeaderKind.MP4
            ct.contains("mpegurl") -> HeaderKind.HLS
            ct.startsWith("video/webm") -> HeaderKind.WEBM
            ct == "application/dash+xml" -> HeaderKind.MPD
            ct.startsWith("image/") -> HeaderKind.IMAGE
            ct.startsWith("audio/") -> HeaderKind.AUDIO
            ct.startsWith("video/") -> HeaderKind.UNKNOWN
            else -> HeaderKind.UNKNOWN
        }
    }

    fun isPlayable(k: HeaderKind): Boolean = when (k) {
        HeaderKind.MP4, HeaderKind.HLS, HeaderKind.WEBM, HeaderKind.MPEG_TS, HeaderKind.MPD -> true
        else -> false
    }
}

/**
 * 每个视频候选在展示前都必须做一次 Range 探测：检查 HTTP 状态、重定向、Content-Type
 * 与 MP4/HLS/WebM 文件头，并据此给出真实 mime 与兼容层级。
 */
object CandidateProbe {
    private fun header(headers: Map<String, String>, name: String): String =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value ?: ""

    fun probe(c: VideoCandidate, transport: ProbeTransport?): VideoCandidate {
        if (transport == null) return c // 离线编译：保留 UNPROBED，交给运行期再校验
        val req = LinkedHashMap(c.headers).apply {
            if (keys.none { it.equals("Range", true) }) put("Range", "bytes=0-255")
            if (keys.none { it.equals("Accept", true) }) put("Accept", "*/*")
        }
        val r = runCatching { transport.rangeGet(c.url, req) }
            .getOrElse { ProbeResponse(0, error = it.message ?: "probe failed") }
        val ct = header(r.headers, "Content-Type").ifBlank { null }
        val len = header(r.headers, "Content-Range").substringAfterLast('/', "").toLongOrNull()
            ?: header(r.headers, "Content-Length").toLongOrNull()
        val kind = HeaderClassifier.classify(r.status, ct, r.body)
        // v3.36：区分「探测明确拿到错误页面」与「探测本身不可达（超时/被拒/5xx）」。
        // 后者绝不能再把已经解析出的候选全部剔除，否则慢代理/站点风控会让整个解析直接失败。
        val networkUnreachable = r.status == 0 || r.status >= 500 || r.status == 408 || r.status == 429
        val forbidden = r.status == 401 || r.status == 403
        val hardInvalid = !networkUnreachable && !forbidden && when (kind) {
            HeaderKind.HTML, HeaderKind.JSON, HeaderKind.EMPTY, HeaderKind.INVALID -> true
            else -> false
        }
        val result = ProbeResult(
            status = r.status,
            finalUrl = r.finalUrl.ifBlank { c.url },
            contentType = ct,
            contentLength = len,
            acceptRanges = header(r.headers, "Accept-Ranges").contains("bytes", true) ||
                header(r.headers, "Content-Range").isNotBlank(),
            headerKind = kind,
            redirectCount = r.redirectCount,
            elapsedMs = r.elapsedMs,
            reason = r.error ?: if (!HeaderClassifier.isPlayable(kind)) "unverified: $kind" else ""
        )
        val tier = when {
            hardInvalid -> CompatibilityTier.INVALID
            !result.valid ->
                // 探测不可达/被拒：保留候选并降序，由实际播放器再验证
                if (c.requiresSeparateAudio) CompatibilityTier.SEPARATE_AUDIO else CompatibilityTier.UNPROBED
            kind == HeaderKind.MP4 && isAvc(c) && isAac(c) && !c.requiresSeparateAudio -> CompatibilityTier.NATIVE_MP4_H264_AAC
            c.requiresSeparateAudio -> CompatibilityTier.SEPARATE_AUDIO
            kind in setOf(HeaderKind.HLS, HeaderKind.WEBM, HeaderKind.MPD, HeaderKind.MPEG_TS) -> CompatibilityTier.SINGLE_PLAYER_STREAM
            else -> CompatibilityTier.PROBED_UNKNOWN
        }
        val realMime = when (kind) {
            HeaderKind.MP4 -> "video/mp4"
            HeaderKind.HLS -> "application/vnd.apple.mpegurl"
            HeaderKind.WEBM -> "video/webm"
            HeaderKind.MPD -> "application/dash+xml"
            HeaderKind.MPEG_TS -> "video/mp2t"
            else -> c.mime
        }
        return c.copy(
            compatibility = tier,
            probe = result,
            mime = if (result.valid) realMime else c.mime,
            isHls = kind == HeaderKind.HLS || c.isHls,
            container = if (result.valid) (when (kind) {
                HeaderKind.MP4 -> "mp4"; HeaderKind.WEBM -> "webm"; HeaderKind.HLS -> "hls"
                HeaderKind.MPD -> "mpd"; HeaderKind.MPEG_TS -> "ts"; else -> c.container
            }) else c.container
        )
    }

    fun isAvc(c: VideoCandidate): Boolean {
        val v = c.vcodec.orEmpty().lowercase()
        return v.contains("avc") || v.contains("h264") || v.contains("264")
    }
    fun isAac(c: VideoCandidate): Boolean {
        val a = c.acodec.orEmpty().lowercase()
        return a.contains("mp4a") || a.contains("aac")
    }
}
