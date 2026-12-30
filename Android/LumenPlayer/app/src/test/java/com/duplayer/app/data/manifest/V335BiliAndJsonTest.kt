package com.duplayer.app.data.manifest

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.35：B 站 DASH 视频+分离音轨候选进入统一清单后的排序/序列化回归。
 * 重点验证：1080P 多编码共存、H.264 优先、audio_url/格式字段透传、
 * 「自动（最高：实际最高档位）」与所有真实档位均展示。
 */
class V335BiliAndJsonTest {

    private fun bili(url: String, w: Int, h: Int, vcodec: String, acodec: String,
                     fps: Double = 30.0, br: Int = 2500, formatId: String = "dash"): VideoCandidate =
        VideoCandidate(
            url = url,
            width = w, height = h, fps = fps,
            vcodec = vcodec, acodec = acodec, bitrateKbps = br,
            container = "mp4", formatId = formatId, mime = "video/mp4",
            requiresSeparateAudio = true, audioUrl = "https://cdn.bili.test/audio-$h.m4s",
            audioHeaders = mapOf("Referer" to "https://www.bilibili.com/video/BV1test"),
            compatibility = CompatibilityTier.SEPARATE_AUDIO,
            sourceExtractors = setOf("bilibili")
        )

    private fun manifest(vararg items: CollectedItem): MediaManifest = ManifestCompiler.compile(
        listOf(CollectedSources("bilibili", items.toList())),
        transport = null,
        resolverUsed = "bilibili-web+dash",
        proxyPath = "直连",
        ytDlpVersion = "2026.12.12"
    )

    @Test fun bilibili_dash_1080p_hevc_and_h264_are_both_kept_with_h264_first() {
        val c264 = bili("https://cdn.bili.test/1080-avc.m4s", 1920, 1080, "avc1", "mp4a", 30.0, 3000, "dash80-avc")
        val c265 = bili("https://cdn.bili.test/1080-hevc.m4s", 1920, 1080, "hvc1", "mp4a", 60.0, 2800, "dash80-hevc")
        val c720 = bili("https://cdn.bili.test/720-avc.m4s", 1280, 720, "avc1", "mp4a", 30.0, 1500, "dash64-avc")
        val m = manifest(
            CollectedItem(1, "bilibili", videos = listOf(c264)),
            CollectedItem(2, "bilibili", videos = listOf(c265)),
            CollectedItem(3, "bilibili", videos = listOf(c720))
        )
        assertEquals(3, m.videoCandidates.size)
        assertEquals("同分辨率优先 H.264/AAC MP4", "avc1", m.videoCandidates.first().vcodec)
        assertTrue("H.265 候选不得丢弃", m.videoCandidates.any { it.vcodec == "hvc1" && it.height == 1080 })
        assertEquals(setOf("1080P", "720P"), m.videoCandidates.map { it.tierLabel }.toSet())
        assertTrue(m.videoCandidates.all { it.requiresSeparateAudio })
        assertTrue(m.videoCandidates.all { it.audioUrl!!.startsWith("https://cdn.bili.test/audio-") })
        assertEquals(1080, m.videoCandidates.maxOf { it.height ?: 0 })
    }

    @Test fun session_json_exposes_bilibili_audio_format_fields_and_all_real_tiers() {
        val c264 = bili("https://cdn.bili.test/1080-avc.m4s", 1920, 1080, "avc1", "mp4a.40.2", 60.0, 3200, "dash80-avc")
        val c720 = bili("https://cdn.bili.test/720-avc.m4s", 1280, 720, "avc1", "mp4a.40.2", 30.0, 1400, "dash64-avc")
        val m = manifest(
            CollectedItem(1, "bilibili", videos = listOf(c264)),
            CollectedItem(2, "bilibili", videos = listOf(c720))
        )
        val session = ManifestJson.toSession(
            m, sessionId = "sid", url = "https://www.bilibili.com/video/BV1test",
            videoUrls = listOf("/api/stream/v1", "/api/stream/v2"),
            audioUrls = listOf("/api/stream/a1", "/api/stream/a2"),
            parseMs = 12
        )
        assertEquals("video", session.getString("kind"))
        assertEquals("media3", session.getString("engine"))
        val variants = session.getJSONArray("variants")
        assertEquals(2, variants.length())
        val v1 = variants.getJSONObject(0)
        assertEquals("1080P", v1.getString("short_label"))
        assertEquals(1080, v1.getInt("height"))
        assertEquals(60.0, v1.getDouble("fps"), 0.001)
        assertEquals("avc1", v1.getString("vcodec"))
        assertEquals("mp4", v1.getString("container"))
        assertEquals("SEPARATE_AUDIO", v1.getString("compatibility"))
        assertTrue(v1.getBoolean("requires_audio"))
        assertEquals("/api/stream/a1", v1.getString("audio_url"))
        assertTrue(v1.getString("label").contains("1920×1080"))
        assertTrue(v1.getString("label").contains("H.264"))
        assertFalse(v1.getString("label").contains("无水印"))
        assertTrue(v1.isNull("probe") || v1.optJSONObject("probe") == null || v1.getJSONObject("probe").has("status"))

        val qopts = session.getJSONArray("quality_options")
        assertEquals(3, qopts.length())
        assertTrue(qopts.getJSONObject(0).getBoolean("auto"))
        assertEquals("自动（最高：1080P）", qopts.getJSONObject(0).getString("label"))
        assertTrue(qopts.getJSONObject(1).getString("label").contains("1080P"))
        assertTrue(qopts.getJSONObject(2).getString("label").contains("720P"))

        val diag = session.getJSONObject("diagnostics")
        assertEquals("bilibili-web+dash", diag.getString("resolver_used"))
        assertEquals("直连", diag.getString("proxy_path"))
        assertEquals("2026.12.12", diag.getString("yt_dlp_version"))
        assertTrue(diag.optString("max_resolution").contains("1080"))
    }

    @Test fun youtube_1080p_dash_candidate_survives_merge_with_only_top_of_each_encoding() {
        val collected = YtDlpJson.collect(JSONObject("""
            {
              "extractor_key": "Youtube",
              "webpage_url": "https://www.youtube.com/watch?v=test1234567",
              "title": "Demo",
              "duration": 100,
              "formats": [
                {"format_id":"137","url":"https://rr1.googlevideo.test/v137","width":1920,"height":1080,"fps":30,"vcodec":"avc1.640028","acodec":"none","tbr":4500,"ext":"mp4","protocol":"https"},
                {"format_id":"299","url":"https://rr1.googlevideo.test/v299","width":1920,"height":1080,"fps":60,"vcodec":"avc1.64002a","acodec":"none","tbr":6000,"ext":"mp4","protocol":"https"},
                {"format_id":"248","url":"https://rr1.googlevideo.test/v248","width":1920,"height":1080,"fps":30,"vcodec":"vp9","acodec":"none","tbr":3000,"ext":"webm","protocol":"https"},
                {"format_id":"140","url":"https://rr1.googlevideo.test/a140","vcodec":"none","acodec":"mp4a.40.2","abr":128,"ext":"m4a","protocol":"https"},
                {"format_id":"251","url":"https://rr1.googlevideo.test/a251","vcodec":"none","acodec":"opus","abr":160,"ext":"webm","protocol":"https"},
                {"format_id":"18","url":"https://rr1.googlevideo.test/18","width":640,"height":360,"vcodec":"avc1","acodec":"mp4a","ext":"mp4","protocol":"https"}
              ]
            }
        """.trimIndent()), "https://www.youtube.com/watch?v=test1234567")
        assertNull(collected.refused)
        val m = ManifestCompiler.compile(listOf(collected), null, "yt-dlp", "", "2026.12.12")
        val top = m.videoCandidates.first()
        assertEquals(1080, top.height)
        // 1080P 下保留 H.264 与 VP9 两种编码，且 H.264 排前
        val top1080 = m.videoCandidates.filter { it.height == 1080 }
        assertTrue(top1080.any { it.vcodec?.contains("avc1") == true })
        assertTrue(top1080.any { it.vcodec?.contains("vp9") == true })
        assertEquals(true, top.vcodec?.contains("avc1"))
        // 同编码族只保留最高码率 1080p60（299）
        assertEquals(1, top1080.count { it.vcodec?.contains("avc1") == true })
        assertEquals(6000, top1080.first { it.vcodec?.contains("avc1") == true }.bitrateKbps)
        assertTrue("1080P 必须带音频才能由 Media3 合并播放",
            top1080.all { it.requiresSeparateAudio && !it.audioUrl.isNullOrBlank() })
        assertTrue("低分渐进流仍保留作为兼容档位", m.videoCandidates.any { it.height == 360 })
        assertEquals("1080P", m.videoCandidates.first().tierLabel)
    }
}
