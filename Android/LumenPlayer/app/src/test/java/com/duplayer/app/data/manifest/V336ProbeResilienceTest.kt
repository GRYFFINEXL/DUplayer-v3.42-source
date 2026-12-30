package com.duplayer.app.data.manifest

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.36：探测不可达时不得剔除已解析出的候选（否则慢代理/站点风控会直接导致整条解析失败），
 * 但明确返回 HTML/JSON/空响应/404 的错误地址仍必须剔除。
 */
class V336ProbeResilienceTest {

    private fun candidate(url: String) = VideoCandidate(
        url = url, width = 1920, height = 1080, fps = 30.0,
        vcodec = "avc1.640028", acodec = "mp4a.40.2", container = "mp4", mime = "video/mp4",
        bitrateKbps = 4500, formatId = "f1", sourceExtractors = setOf("yt-dlp"),
        compatibility = CompatibilityTier.UNPROBED
    )

    private class MapTransport(private val responses: Map<String, ProbeResponse>) : ProbeTransport {
        override fun rangeGet(url: String, headers: Map<String, String>, offset: Int, length: Int): ProbeResponse =
            responses[url] ?: ProbeResponse(0, error = "timeout")
    }

    private fun compile(urls: List<String>, responses: Map<String, ProbeResponse>): MediaManifest {
        val source = CollectedSources("yt-dlp", urls.mapIndexed { i, u ->
            CollectedItem(i + 1, "yt-dlp", videos = listOf(candidate(u)))
        })
        return ManifestCompiler.compile(listOf(source), MapTransport(responses), resolverUsed = "yt-dlp")
    }

    @Test fun network_failure_keeps_candidates_instead_of_dropping_all() {
        val m = compile(listOf("https://cdn.test/a.mp4", "https://cdn.test/b.mp4"),
            mapOf(
                "https://cdn.test/a.mp4" to ProbeResponse(0, error = "connect timed out"),
                "https://cdn.test/b.mp4" to ProbeResponse(0, error = "connection reset")
            ))
        assertEquals("探测不可达不能把候选清空", 2, m.videoCandidates.size)
        assertTrue(m.videoCandidates.none { it.compatibility == CompatibilityTier.INVALID })
        assertTrue(m.videoCandidates.all { it.compatibility == CompatibilityTier.UNPROBED })
        assertTrue(m.videoCandidates.all { it.probe?.status == 0 })
    }

    @Test fun forbidden_403_is_kept_as_unverified_but_ranked_below_verified() {
        val m = compile(listOf("https://cdn.test/forbidden.mp4", "https://cdn.test/verified.mp4"),
            mapOf(
                "https://cdn.test/forbidden.mp4" to ProbeResponse(403, "https://cdn.test/forbidden.mp4",
                    mapOf("Content-Type" to "text/html"), "<html>403</html>".toByteArray()),
                "https://cdn.test/verified.mp4" to ProbeResponse(206, "https://cdn.test/verified.mp4",
                    mapOf("Content-Type" to "video/mp4"), "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1))
            ))
        assertEquals(2, m.videoCandidates.size)
        assertEquals("https://cdn.test/verified.mp4", m.videoCandidates[0].url)
        assertEquals(CompatibilityTier.NATIVE_MP4_H264_AAC, m.videoCandidates[0].compatibility)
        assertEquals("https://cdn.test/forbidden.mp4", m.videoCandidates[1].url)
        assertNotEquals(CompatibilityTier.INVALID, m.videoCandidates[1].compatibility)
    }

    @Test fun html_error_page_is_still_removed() {
        val m = compile(listOf("https://cdn.test/html.mp4", "https://cdn.test/ok.mp4"),
            mapOf(
                "https://cdn.test/html.mp4" to ProbeResponse(200, "https://cdn.test/html.mp4",
                    mapOf("Content-Type" to "text/html"), "<!doctype html><html>login</html>".toByteArray()),
                "https://cdn.test/ok.mp4" to ProbeResponse(206, "https://cdn.test/ok.mp4",
                    mapOf("Content-Type" to "video/mp4"), "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1))
            ))
        assertEquals(1, m.videoCandidates.size)
        assertEquals("https://cdn.test/ok.mp4", m.videoCandidates[0].url)
    }

    @Test fun server_5xx_is_kept_as_unverified() {
        val m = compile(listOf("https://cdn.test/503.mp4"),
            mapOf("https://cdn.test/503.mp4" to ProbeResponse(503, "https://cdn.test/503.mp4",
                mapOf("Content-Type" to "text/plain"), "Service Unavailable".toByteArray())))
        assertEquals(1, m.videoCandidates.size)
        assertEquals(CompatibilityTier.UNPROBED, m.videoCandidates[0].compatibility)
    }

    @Test fun separate_audio_candidate_survives_network_failure() {
        val source = CollectedSources("yt-dlp", listOf(CollectedItem(1, "yt-dlp", videos = listOf(
            VideoCandidate(url = "https://cdn.test/1080-video.mp4", audioUrl = "https://cdn.test/audio.m4a",
                width = 1920, height = 1080, vcodec = "avc1", acodec = "mp4a", container = "mp4",
                mime = "video/mp4", requiresSeparateAudio = true,
                compatibility = CompatibilityTier.SEPARATE_AUDIO)
        ))))
        val m = ManifestCompiler.compile(listOf(source), MapTransport(emptyMap()))
        assertEquals(1, m.videoCandidates.size)
        assertEquals(CompatibilityTier.SEPARATE_AUDIO, m.videoCandidates[0].compatibility)
    }
}
