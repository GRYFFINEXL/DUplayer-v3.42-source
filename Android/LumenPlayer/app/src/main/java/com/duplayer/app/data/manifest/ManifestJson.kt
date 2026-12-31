package com.duplayer.app.data.manifest

import org.json.JSONArray
import org.json.JSONObject

/**
 * 统一清单 → 前端会话 JSON。所有媒体地址只以 /api/stream 不透明 token 形式出现，
 * 不暴露上游地址、不落盘；质量选项、诊断与代理路径同样在这里统一输出。
 */
object ManifestJson {

    fun toSession(
        m: MediaManifest,
        sessionId: String,
        url: String,
        videoUrls: List<String>,
        audioUrls: List<String?> = emptyList(),
        galleryUrls: List<String> = emptyList(),
        motionUrls: List<String?> = emptyList(),
        coverUrl: String? = null,
        bgmUrl: String? = null,
        parseMs: Int = 0,
        cacheHit: Boolean = false,
        expiresIn: Int = 1800,
        backupUrls: List<List<String>> = emptyList(),
        sourceLabel: String? = null
    ): JSONObject {
        val variants = JSONArray()
        m.videoCandidates.forEachIndexed { i, c ->
            val a = audioUrls.getOrNull(i)
            val proxiedBackups = backupUrls.getOrNull(i).orEmpty()
                .filter { it.startsWith("/api/stream/") }
            variants.put(JSONObject()
                .put("id", "v${i + 1}")
                .put("label", "${c.tierLabel} · ${c.describe()}")
                .put("short_label", c.tierLabel)
                .put("quality", c.tierLabel)
                .put("description", c.describe())
                .put("width", c.width ?: JSONObject.NULL)
                .put("height", c.height ?: JSONObject.NULL)
                .put("fps", c.fps ?: JSONObject.NULL)
                .put("vcodec", c.vcodec ?: JSONObject.NULL)
                .put("acodec", c.acodec ?: JSONObject.NULL)
                .put("container", c.container ?: JSONObject.NULL)
                .put("mime", c.mime ?: JSONObject.NULL)
                .put("kind", if (c.isHls || c.container == "hls") "hls" else if (c.container == "mpd") "dash" else "binary")
                .put("compatibility", c.compatibility.name)
                .put("requires_audio", c.requiresSeparateAudio)
                .put("size", c.sizeBytes ?: JSONObject.NULL)
                .put("estimated_size", c.estimatedSizeBytes(m.durationSec) ?: JSONObject.NULL)
                .put("bitrate", c.bitrateKbps ?: JSONObject.NULL)
                .put("extractors", JSONArray().apply { c.sourceExtractors.forEach { put(it) } })
                .put("url", videoUrls.getOrNull(i) ?: JSONObject.NULL)
                .put("audio_url", a ?: JSONObject.NULL)
                .put("audio_mime", c.audioMime ?: JSONObject.NULL)
                .put("backups", JSONArray().apply { proxiedBackups.forEach { put(it) } })
                .put("probe", c.probe?.let {
                    JSONObject().put("status", it.status).put("header_kind", it.headerKind.name)
                        .put("content_type", it.contentType ?: JSONObject.NULL)
                        .put("redirects", it.redirectCount).put("ms", it.elapsedMs)
                } ?: JSONObject.NULL)
            )
        }
        val gallery = JSONArray()
        m.galleryItems.forEachIndexed { i, g ->
            gallery.put(JSONObject()
                .put("index", i + 1)
                .put("type", g.type.name.lowercase())
                .put("url", galleryUrls.getOrNull(i) ?: JSONObject.NULL)
                .put("motion_url", motionUrls.getOrNull(i) ?: JSONObject.NULL)
                .put("width", g.width ?: JSONObject.NULL)
                .put("height", g.height ?: JSONObject.NULL)
                .put("description", g.description ?: JSONObject.NULL)
                .put("mime", g.mime ?: JSONObject.NULL)
                .put("extractors", JSONArray().apply { g.sourceExtractors.forEach { put(it) } })
            )
        }
        val options = ManifestCompiler.qualityOptions(m)
        val qopts = JSONArray()
        options.forEach { o ->
            qopts.put(JSONObject().put("id", o.id).put("label", o.label)
                .put("resolution", o.resolution).put("detail", o.detail)
                .put("estimated_size", o.estimatedBytes ?: JSONObject.NULL).put("auto", o.isAuto))
        }
        val stages = JSONArray()
        m.diagnostics.stages.forEach { s ->
            stages.put(JSONObject().put("name", s.name).put("ok", s.ok)
                .put("detail", s.detail).put("ms", s.elapsedMs).put("resolver", s.resolver))
        }
        val d = m.diagnostics
        val kind = when (m.kind) {
            ManifestKind.VIDEO -> "video"; ManifestKind.GALLERY -> "gallery"; ManifestKind.MIXED -> "mixed"
        }
        val first = m.videoCandidates.firstOrNull()
        return JSONObject()
            .put("ok", true)
            .put("session_id", sessionId)
            .put("url", url)
            .put("kind", kind)
            .put("engine", when {
                gallery.length() > 0 && variants.length() > 0 -> "mixed"
                gallery.length() > 0 -> "gallery"
                first?.requiresSeparateAudio == true || first?.container == "mpd" -> "media3"
                first?.isHls == true -> "hls.js"
                else -> "native"
            })
            .put("source", m.sourceExtractor)
            .put("source_label", sourceLabel?.takeIf { it.isNotBlank() } ?: m.sourceExtractor)
            .put("title", m.title)
            .put("author", m.author)
            .put("cover", coverUrl ?: JSONObject.NULL)
            .put("duration", m.durationSec ?: JSONObject.NULL)
            .put("width", first?.width ?: JSONObject.NULL)
            .put("height", first?.height ?: JSONObject.NULL)
            .put("variants", variants)
            .put("quality_options", qopts)
            .put("auto_quality", JSONObject().put("label", options.firstOrNull()?.label ?: "自动")
                .put("top_tier", first?.tierLabel ?: "未知"))
            .put("gallery", gallery)
            .put("bgm_url", bgmUrl ?: JSONObject.NULL)
            .put("diagnostics", JSONObject()
                .put("resolver_used", d.resolverUsed)
                .put("proxy_path", d.proxyPath)
                .put("yt_dlp_version", d.ytDlpVersion)
                .put("max_resolution", d.maxResolution)
                .put("playback_resolution", d.playbackResolution)
                .put("stages", stages)
                .put("notes", JSONArray().apply { d.notes.forEach { put(it) } }))
            .put("parse_ms", parseMs)
            .put("cache_hit", cacheHit)
            .put("expires_in", expiresIn)
            .put("hud", true)
    }
}
