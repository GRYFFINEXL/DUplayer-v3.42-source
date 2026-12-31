package com.duplayer.app

import android.content.ComponentCallbacks2
import com.duplayer.app.data.CookieScope
import com.duplayer.app.data.FallbackExtractors
import com.duplayer.app.data.LumenExtractors
import com.duplayer.app.data.LumenServer
import com.duplayer.app.data.ManifestBridge
import com.duplayer.app.data.MediaCarouselExtractor
import com.duplayer.app.data.MediaItem
import com.duplayer.app.data.MediaType
import com.duplayer.app.data.NetworkProxy
import com.duplayer.app.data.YtDlpEngine
import com.duplayer.app.data.YtDlpPackaging
import com.duplayer.app.data.manifest.CollectedItem
import com.duplayer.app.data.manifest.CollectedSources
import com.duplayer.app.data.manifest.CompatibilityTier
import com.duplayer.app.data.manifest.HeaderClassifier
import com.duplayer.app.data.manifest.HeaderKind
import com.duplayer.app.data.manifest.ManifestCompiler
import com.duplayer.app.data.manifest.ManifestJson
import com.duplayer.app.data.manifest.ProbeResponse
import com.duplayer.app.data.manifest.ProbeTransport
import com.duplayer.app.data.manifest.ProxyPathResolver
import com.duplayer.app.data.manifest.VideoCandidate
import com.duplayer.app.data.manifest.YouTubeClients
import com.duplayer.app.data.manifest.YtDlpJson
import com.duplayer.app.player.PiPStateMachine
import com.duplayer.app.player.PlaybackPhase
import com.duplayer.app.ui.BrowsingPositionRegistry
import com.duplayer.app.ui.ResumePromptState
import com.duplayer.app.ui.ScrollCollapseTracker
import com.duplayer.app.ui.glass.GlassMode
import com.duplayer.app.ui.glass.GlassStateHolder
import com.duplayer.app.ui.glass.GlassTier
import com.duplayer.app.ui.glass.GlassTierPolicy
import com.duplayer.app.ui.mediaStableKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * DuPlayer v3.43 automated regression test suite covering Tasks 1 through 8.
 */
class V343RegressionTest {

    // =========================================================================
    // Task 1: Liquid Glass lifecycle, trim memory policy, and state authority
    // =========================================================================
    @Test
    fun task1_glass_trim_memory_never_degrades_on_background_ui_hidden() {
        assertFalse(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND))
        assertFalse(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_MODERATE))
        assertFalse(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))
        assertFalse(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(GlassTierPolicy.shouldDegradeOnTrim(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test
    fun task1_glass_tier_evaluation_respects_api_ram_power_and_trim() {
        assertEquals(GlassTier.FULL, GlassTierPolicy.evaluate(api = 34, lowRam = false, powerSave = false, trimmed = false))
        assertEquals(GlassTier.BLUR, GlassTierPolicy.evaluate(api = 31, lowRam = false, powerSave = false, trimmed = false))
        assertEquals(GlassTier.TINT, GlassTierPolicy.evaluate(api = 30, lowRam = false, powerSave = false, trimmed = false))
        assertEquals(GlassTier.TINT, GlassTierPolicy.evaluate(api = 34, lowRam = true, powerSave = false, trimmed = false))
        assertEquals(GlassTier.TINT, GlassTierPolicy.evaluate(api = 34, lowRam = false, powerSave = true, trimmed = false))
        assertEquals(GlassTier.TINT, GlassTierPolicy.evaluate(api = 34, lowRam = false, powerSave = false, trimmed = true))
        assertTrue(GlassTierPolicy.canRefract(GlassTier.FULL, api = 34))
        assertFalse(GlassTierPolicy.canRefract(GlassTier.BLUR, api = 34))
        assertTrue(GlassTierPolicy.canBlur(GlassTier.BLUR, api = 31))
        assertFalse(GlassTierPolicy.canBlur(GlassTier.TINT, api = 34))
    }

    @Test
    fun task1_glass_state_holder_handles_rapid_toggles_and_clamping() {
        GlassStateHolder.setMode(GlassMode.SYSTEM)
        GlassStateHolder.setMode(GlassMode.LIQUID)
        GlassStateHolder.setMode(GlassMode.SYSTEM)
        assertEquals(GlassMode.SYSTEM, GlassStateHolder.config.value.mode)

        GlassStateHolder.setMode(GlassMode.LIQUID)
        GlassStateHolder.setTint(1.5f)
        GlassStateHolder.setIntensity(-0.2f)
        assertEquals(GlassMode.LIQUID, GlassStateHolder.config.value.mode)
        assertEquals(1.0f, GlassStateHolder.config.value.tint, 0.0001f)
        assertEquals(0.0f, GlassStateHolder.config.value.intensity, 0.0001f)
    }

    // =========================================================================
    // Task 2: Home auto-collapse tracker & browsing position preservation
    // =========================================================================
    @Test
    fun task2_scroll_collapse_tracker_direction_and_jitter_filtering() {
        val tracker = ScrollCollapseTracker(
            collapseThresholdPx = 28,
            expandThresholdPx = 20,
            topAlwaysExpandPx = 24,
            minOffsetToCollapsePx = 40
        )
        assertFalse(tracker.onScroll(0, 0))
        // Still near top -> remains expanded
        assertFalse(tracker.onScroll(0, 30))
        // Scroll down past threshold -> collapses
        assertTrue(tracker.onScroll(0, 90))
        // Small upward jitter (< expandThresholdPx) -> stays collapsed
        assertTrue(tracker.onScroll(0, 80))
        // Continued upward scroll anywhere in list -> immediately expands
        assertFalse(tracker.onScroll(0, 50))
        // Deep in list, scroll down -> collapses immediately
        assertTrue(tracker.onScroll(5, 10))
        val tracker2 = ScrollCollapseTracker()
        tracker2.onScroll(5, 0)
        assertTrue(tracker2.onScroll(6, 0))
        assertFalse(tracker2.onScroll(5, 100))
        tracker2.forceExpanded()
        assertFalse(tracker2.collapsed)
    }

    @Test
    fun task2_browsing_position_registry_isolates_slots_and_guards_stale_restore() {
        val reg = BrowsingPositionRegistry()
        val k1 = reg.slotKey(layoutOrdinal = 0, tab = 1, folder = "Movies", sortMode = 0, query = "")
        val k2 = reg.slotKey(layoutOrdinal = 1, tab = 1, folder = "Movies", sortMode = 0, query = "")
        val a1 = reg.save(k1, index = 12, offset = 240, mediaKey = "m12")
        reg.save(k2, index = 3, offset = 40, mediaKey = "m3")

        assertEquals(12, reg.get(k1)?.index)
        assertEquals(3, reg.get(k2)?.index)
        assertFalse(reg.isRestoreStale(k1, a1.generation))

        // User scrolls again -> older restore generation becomes stale
        reg.save(k1, index = 20, offset = 10, mediaKey = "m20")
        assertTrue(reg.isRestoreStale(k1, a1.generation))

        // Item reordered in list -> resolveRestorePosition locates it by mediaKey
        val keys = listOf("m0", "m1", "m12", "m3")
        val resolved = reg.resolveRestorePosition(a1, keys)
        assertEquals(2 to 240, resolved)

        val itemA = sampleItem(id = 42L, uri = "content://media/external/video/media/42")
        val itemB = sampleItem(id = 42L, uri = "content://media/sdcard/video/media/42")
        assertNotEquals(mediaStableKey(itemA), mediaStableKey(itemB))
    }

    // =========================================================================
    // Task 3 & 4/5: Resume prompt eligibility & zero-duration safety
    // =========================================================================
    @Test
    fun task3_resume_prompt_uses_engine_duration_not_unreliable_mediastore_duration() {
        // MediaStore reports bogus 0ms duration for VBR MP3, real engine reports 240s
        val mp3 = sampleItem(id = 7L, uri = "content://audio/7", type = MediaType.AUDIO, duration = 0L)
        val prompt = ResumePromptState.createIfEligible(
            item = mp3,
            positionMs = 45_000L,
            engineDurationMs = 240_000L,
            queue = listOf(mp3),
            resumeEnabled = true
        )
        assertNotNull(prompt)
        assertEquals(45_000L, prompt!!.positionMs)
        assertEquals(45_000f / 240_000f, prompt.progress, 0.001f)

        // Too close to start (< 3s) -> not shown
        assertNull(ResumePromptState.createIfEligible(mp3, 2_500L, 240_000L, listOf(mp3), true))
        // Too close to real engine end (within 3s) -> not shown
        assertNull(ResumePromptState.createIfEligible(mp3, 238_000L, 240_000L, listOf(mp3), true))
        // Disabled -> not shown
        assertNull(ResumePromptState.createIfEligible(mp3, 45_000L, 240_000L, listOf(mp3), false))
        // Unknown engine duration (0ms) -> still eligible and progress is finite 0f (no NaN)
        val unknownDur = ResumePromptState.createIfEligible(mp3, 15_000L, 0L, emptyList(), true)
        assertNotNull(unknownDur)
        assertEquals(0f, unknownDur!!.progress, 0.0001f)
        assertEquals(1, unknownDur.queue.size)
    }

    // =========================================================================
    // Task 6: PiP exit state machine recovery without EXITING_PIP deadlock
    // =========================================================================
    @Test
    fun task6_pip_exit_settles_cleanly_even_after_surface_generation_changes() {
        val sm = PiPStateMachine()
        val sid = sm.newPlaybackSession()
        assertTrue(sm.onPipEntered())
        assertEquals(PlaybackPhase.PIP_ACTIVE, sm.currentPhase())

        val exitGuard = sm.onPipExiting()
        assertNotNull(exitGuard)
        assertEquals(PlaybackPhase.EXITING_PIP, sm.currentPhase())

        // Fullscreen resize recreates/changes surface -> invalidates old RecoveryGuard
        assertTrue(sm.onSurfaceChanged(1L))
        assertFalse(sm.isGuardCurrent(exitGuard!!))

        // Session-based settlement still exits EXITING_PIP cleanly to NORMAL_PLAYBACK
        assertTrue(sm.onPipExitSettled(sid))
        assertEquals(PlaybackPhase.NORMAL_PLAYBACK, sm.currentPhase())
        assertFalse(sm.isInPipFlow())
    }

    // =========================================================================
    // Task 8: Online extraction, Proxy, Auth, Streaming, Domestic Preservation
    // =========================================================================
    @Test
    fun task8_cookie_scope_handles_two_level_public_suffixes_and_mobile_hosts() {
        assertFalse(CookieScope.sameSite("attacker.co.uk", "victim.co.uk"))
        assertFalse(CookieScope.sameSite("sitea.com.cn", "siteb.com.cn"))
        assertTrue(CookieScope.sameSite("cdn.example.co.uk", "www.example.co.uk"))
        assertTrue(CookieScope.sameSite("v1.bilibili.com.cn", "api.bilibili.com.cn"))
        assertEquals("x.com", CookieScope.site("https://mobile.twitter.com/user/status/123"))
        assertTrue(CookieScope.applies("x.com", "mobile.twitter.com"))
    }

    @Test
    fun task8_network_proxy_masks_passwords_and_formats_ipv6_brackets() {
        val parsed = NetworkProxy.parseProxyUrl("socks5://alice:p%40ss%3A123@[2001:db8::1]:10808")
        assertNotNull(parsed)
        assertEquals("2001:db8::1", parsed!!.host)
        assertEquals(10808, parsed.port)
        assertEquals("alice", parsed.user)
        assertEquals("p@ss:123", parsed.pass)
        assertEquals("socks5h://alice:p%40ss%3A123@[2001:db8::1]:10808", parsed.forYtDlp())
        val masked = parsed.maskedUrl()
        assertEquals("socks5://alice:***@[2001:db8::1]:10808", masked)
        assertFalse(masked.contains("p@ss"))
        assertFalse(masked.contains("123"))

        assertEquals(
            "http://[2001:db8::1]:7890",
            NetworkProxy.normalizeProxyUrl("http://[2001:db8::1]:7890")
        )
    }

    @Test
    fun task8_proxy_ports_and_youtube_clients_preference() {
        assertFalse("Clash 7891 is SOCKS5, not HTTP-first", 7891 in ProxyPathResolver.HTTP_FIRST)
        assertTrue(7891 in ProxyPathResolver.SOCKS_FIRST)

        val bundledClients = setOf(
            "web", "web_safari", "web_embedded", "android", "android_vr",
            "ios", "visionos", "mweb", "tv", "tv_downgraded", "tv_samsung", "tv_simply"
        )
        val chains = YouTubeClients.fallbackChains(bundledClients)
        assertEquals(listOf("tv_samsung", "tv_downgraded"), chains.first())
    }

    @Test
    fun task8_header_classifier_no_oob_on_188_bytes_and_distinguishes_jpeg_mp3_ts() {
        // Exact 188-byte buffer starting with 0x47 must NOT throw ArrayIndexOutOfBoundsException
        val exact188 = ByteArray(188).apply { this[0] = 0x47.toByte() }
        assertNotEquals(HeaderKind.MPEG_TS, HeaderClassifier.classify(206, "application/octet-stream", exact188))

        // Valid 189-byte MPEG-TS with sync bytes at 0 and 188
        val validTs = ByteArray(189).apply {
            this[0] = 0x47.toByte()
            this[188] = 0x47.toByte()
        }
        assertEquals(HeaderKind.MPEG_TS, HeaderClassifier.classify(206, "video/mp2t", validTs))

        // JPEG magic FF D8 FF must classify as IMAGE, never MPEG_TS
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        assertEquals(HeaderKind.IMAGE, HeaderClassifier.classify(200, "application/octet-stream", jpeg))

        // MP3 / ADTS sync word FF FB 90 and ID3 must classify as AUDIO, never MPEG_TS
        val mp3 = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
        assertEquals(HeaderKind.AUDIO, HeaderClassifier.classify(200, "application/octet-stream", mp3))
        assertEquals(HeaderKind.AUDIO, HeaderClassifier.classify(200, "application/octet-stream", "ID3\u0003\u0000".toByteArray()))
    }

    @Test
    fun task8_ytdlp_json_filters_drm_and_pairs_container_matched_audio_with_acodec() {
        val root = JSONObject()
            .put("extractor_key", "Youtube")
            .put("title", "Test 4K")
            .put("formats", JSONArray()
                .put(JSONObject().put("format_id", "drm1").put("url", "https://rr1.googlevideo.com/drm.mp4")
                    .put("ext", "mp4").put("width", 3840).put("height", 2160).put("has_drm", true)
                    .put("vcodec", "avc1.640028").put("acodec", "none"))
                .put(JSONObject().put("format_id", "137").put("url", "https://rr1.googlevideo.com/1080.mp4")
                    .put("ext", "mp4").put("width", 1920).put("height", 1080).put("tbr", 4200)
                    .put("vcodec", "avc1.640028").put("acodec", "none"))
                .put(JSONObject().put("format_id", "248").put("url", "https://rr1.googlevideo.com/1080.webm")
                    .put("ext", "webm").put("width", 1920).put("height", 1080).put("tbr", 3100)
                    .put("vcodec", "vp9").put("acodec", "none"))
                .put(JSONObject().put("format_id", "140").put("url", "https://rr1.googlevideo.com/audio.m4a")
                    .put("ext", "m4a").put("tbr", 128).put("vcodec", "none").put("acodec", "mp4a.40.2"))
                .put(JSONObject().put("format_id", "251").put("url", "https://rr1.googlevideo.com/audio.webm")
                    .put("ext", "webm").put("tbr", 160).put("vcodec", "none").put("acodec", "opus"))
            )
        val collected = YtDlpJson.collect(root, "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        val videos = collected.items.flatMap { it.videos }
        assertTrue("DRM format must be filtered out", videos.none { it.formatId == "drm1" })

        val mp4 = videos.first { it.formatId == "137" }
        assertEquals("https://rr1.googlevideo.com/audio.m4a", mp4.audioUrl)
        assertEquals("audio/mp4", mp4.audioMime)
        assertEquals("mp4a.40.2", mp4.acodec)

        val webm = videos.first { it.formatId == "248" }
        assertEquals("https://rr1.googlevideo.com/audio.webm", webm.audioUrl)
        assertEquals("audio/webm", webm.audioMime)
        assertEquals("opus", webm.acodec)
    }

    @Test
    fun task8_manifest_compiler_preserves_audio_headers_and_demotes_403_below_200() {
        val c4kForbidden = VideoCandidate(
            url = "https://cdn.test/4k.mp4", width = 3840, height = 2160,
            vcodec = "avc1", acodec = "mp4a", container = "mp4", mime = "video/mp4"
        )
        val c1080Ok = VideoCandidate(
            url = "https://cdn.test/1080.mp4", width = 1920, height = 1080,
            vcodec = "avc1", acodec = "mp4a", container = "mp4", mime = "video/mp4"
        )
        val dupWithAudioHeaders = VideoCandidate(
            url = "https://cdn.test/1080.mp4?sig=2", width = 1920, height = 1080,
            audioUrl = "https://cdn.test/audio.m4a",
            audioHeaders = mapOf("Referer" to "https://www.bilibili.com/"),
            audioMime = "audio/mp4",
            requiresSeparateAudio = true,
            vcodec = "avc1", acodec = "mp4a", container = "mp4", mime = "video/mp4"
        )
        val transport = object : ProbeTransport {
            override fun rangeGet(url: String, headers: Map<String, String>, offset: Int, length: Int): ProbeResponse {
                return if (url.contains("4k")) {
                    ProbeResponse(403, url, mapOf("Content-Type" to "text/plain"), "denied".toByteArray())
                } else {
                    ProbeResponse(206, url, mapOf("Content-Type" to "video/mp4"),
                        "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1))
                }
            }
        }
        val m = ManifestCompiler.compile(
            listOf(
                CollectedSources("pass1", listOf(
                    CollectedItem(1, "pass1", videos = listOf(c4kForbidden)),
                    CollectedItem(2, "pass1", videos = listOf(c1080Ok))
                )),
                CollectedSources("pass2", listOf(
                    CollectedItem(1, "pass2", videos = listOf(dupWithAudioHeaders))
                ))
            ),
            transport = transport
        )
        assertEquals(2, m.videoCandidates.size)
        // Verified 206 1080p must rank ABOVE failed 403 4K
        assertEquals("https://cdn.test/1080.mp4", m.videoCandidates[0].url)
        assertEquals("https://www.bilibili.com/", m.videoCandidates[0].audioHeaders["Referer"])
        assertEquals("audio/mp4", m.videoCandidates[0].audioMime)
        assertEquals("https://cdn.test/4k.mp4", m.videoCandidates[1].url)
    }

    @Test
    fun task8_manifest_json_never_leaks_raw_upstream_cdn_backups() {
        val c = VideoCandidate(
            url = "https://secret-upstream.example/main.mp4",
            backups = listOf("https://secret-upstream.example/backup1.mp4"),
            width = 1920, height = 1080, vcodec = "avc1", acodec = "mp4a",
            container = "mp4", mime = "video/mp4", audioMime = "audio/mp4"
        )
        val m = ManifestCompiler.compile(listOf(
            CollectedSources("yt-dlp", listOf(CollectedItem(1, "yt-dlp", videos = listOf(c))))
        ))
        val session = ManifestJson.toSession(
            m, "sid", "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            videoUrls = listOf("/api/stream/tok1"),
            sourceLabel = "YouTube"
        )
        assertEquals("YouTube", session.getString("source_label"))
        val backups = session.getJSONArray("variants").getJSONObject(0).getJSONArray("backups")
        assertEquals(0, backups.length())
        assertFalse(session.toString().contains("secret-upstream.example"))
    }

    @Test
    fun task8_ytdlp_engine_redacts_socks_and_preserves_raw_ssl_detail_and_fast_fails_no_video() {
        val cleaned = YtDlpEngine.cleanError("ERROR: Unable to connect to socks5h://alice:supersecret@10.0.0.1:10808")
        assertFalse(cleaned.contains("supersecret"))
        assertFalse(cleaned.contains("alice"))

        val sslErr = YtDlpEngine.mapFailure("ERROR: [generic] SSL: CERTIFICATE_VERIFY_FAILED handshake")
        val chain = YtDlpEngine.buildFallbackOptionChain("example.com", sslErr, proxyActive = true)
        assertTrue(chain.any { opts -> opts.any { it.first == "--no-check-certificates" } })

        val photoOnly = YtDlpEngine.mapFailure("ERROR: [Instagram] abc: There is no video in this post")
        assertEquals("NO_VIDEO_IN_POST", photoOnly.code)

        assertTrue(YtDlpEngine.isYoutubeSingleVideoUrl(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123456",
            "www.youtube.com"
        ))
        assertFalse(YtDlpEngine.isYoutubeSingleVideoUrl(
            "https://www.youtube.com/playlist?list=PL123456",
            "www.youtube.com"
        ))
    }

    @Test
    fun task8_ytdlp_packaging_supports_pep508_ejs_specifiers() {
        assertEquals("0.3.1", YtDlpPackaging.requiredEjs(listOf("yt-dlp-ejs>=0.3.1")))
        assertEquals("0.3.2", YtDlpPackaging.requiredEjs(listOf("yt-dlp-ejs~=0.3.2")))
        assertEquals("0.3.3", YtDlpPackaging.requiredEjs(listOf("yt-dlp-ejs == 0.3.3")))
    }

    @Test
    fun task8_x_single_video_ig_shortcodes_wall_guard_and_youtube_hls() {
        // 1) X single-video syndication returns native video (not gallery)
        val xSingle = JSONObject()
            .put("text", "Single clip")
            .put("user", JSONObject().put("name", "Bob"))
            .put("mediaDetails", JSONArray().put(
                JSONObject().put("type", "video")
                    .put("media_url_https", "https://pbs.twimg.com/thumb.jpg")
                    .put("original_info", JSONObject().put("width", 1280).put("height", 720))
                    .put("video_info", JSONObject().put("variants", JSONArray()
                        .put(JSONObject().put("content_type", "video/mp4").put("bitrate", 2176000)
                            .put("url", "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/hi.mp4"))
                        .put(JSONObject().put("content_type", "video/mp4").put("bitrate", 832000)
                            .put("url", "https://video.twimg.com/ext_tw_video/1/pu/vid/640x360/lo.mp4"))
                    ))
            ))
        val xRes = FallbackExtractors.parseSyndicationTweet(xSingle.toString(), emptyMap())
        assertNotNull(xRes)
        assertEquals("video", xRes!!.kind)
        assertEquals(2, xRes.candidates.size)
        assertEquals("720P", xRes.candidates[0].quality)

        // 2) Instagram shortcode supports username prefix and instagr.am/reel
        assertEquals("CxAbC123", FallbackExtractors.instagramShortcode("https://www.instagram.com/alice/reel/CxAbC123/"))
        assertEquals("DyEfG456", FallbackExtractors.instagramShortcode("https://instagr.am/reel/DyEfG456"))

        // 3) Instagram login wall HTML must NOT return a bogus photo gallery
        val igLoginHtml = """<html><head><meta property="og:image" content="https://static.cdninstagram.com/rsrc.php/y4/r/abc.jpg"></head><body><a href="/accounts/login/">Login</a></body></html>"""
        assertNull(MediaCarouselExtractor.parseInstagramPayload(igLoginHtml, "https://www.instagram.com/p/CxAbC123/"))

        // 4) YouTube Innertube hlsManifestUrl livestream support
        val ytLive = JSONObject()
            .put("playabilityStatus", JSONObject().put("status", "OK"))
            .put("videoDetails", JSONObject().put("title", "Live Stream").put("author", "LiveCh"))
            .put("streamingData", JSONObject()
                .put("hlsManifestUrl", "https://manifest.googlevideo.com/api/manifest/hls_variant/test.m3u8"))
        val ytLiveRes = FallbackExtractors.parseInnertubePlayer(ytLive.toString(), "dQw4w9WgXcQ", "UA")
        assertNotNull(ytLiveRes)
        assertEquals("hls", ytLiveRes!!.kind)
        assertEquals("hls.js", ytLiveRes.engine)
        assertEquals("hls", ytLiveRes.candidates.first().kind)
    }

    @Test
    fun task8_xiaohongshu_motion_only_item_and_douyin_embed_and_url_expiry() {
        // Motion-only XHS item is video/mp4, not live_photo with image/jpeg
        val xhsHtml = """{"imageList":[{"width":1080,"height":1920,"livePhoto":true,"stream":{"h264":[{"masterUrl":"https://sns-video.xhscdn.com/clip.mp4"}]}}]}"""
        val xhsRes = MediaCarouselExtractor.extractXiaohongshuGallery(xhsHtml, emptyMap(), "XHS")
        assertNotNull(xhsRes)
        assertEquals("video", xhsRes!!.gallery[0].type)
        assertEquals("video/mp4", xhsRes.gallery[0].mime)

        // Douyin official embed preserved by ManifestBridge.applyManifest
        val embed = LumenExtractors.Result(
            source = "douyin", sourceLabel = "抖音", title = "抖音视频",
            kind = "embed", engine = "embed",
            embedUrl = "https://open.douyin.com/player/video?vid=7123456789&autoplay=0"
        )
        val emptyManifest = ManifestCompiler.compile(emptyList())
        val applied = ManifestBridge.applyManifest(embed, emptyManifest)
        assertEquals("embed", applied.kind)
        assertEquals(embed.embedUrl, applied.embedUrl)

        // Signed CDN URL expiry check (YouTube decimal expire= and Instagram hex oe=)
        val now = 1_750_000_000L
        assertTrue(LumenServer.isUrlExpired("https://rr1.googlevideo.com/videoplayback?expire=${now - 10}", now))
        assertTrue(LumenServer.isUrlExpired("https://rr1.googlevideo.com/videoplayback?expire=${now + 30}", now))
        assertFalse(LumenServer.isUrlExpired("https://rr1.googlevideo.com/videoplayback?expire=${now + 3600}", now))
        assertTrue(LumenServer.isUrlExpired("https://scontent.cdninstagram.com/v.mp4?oe=${(now - 5).toString(16)}", now))
        assertFalse(LumenServer.isUrlExpired("https://scontent.cdninstagram.com/v.mp4?oe=${(now + 7200).toString(16)}", now))
    }

    private fun sampleItem(
        id: Long,
        uri: String,
        type: MediaType = MediaType.VIDEO,
        duration: Long = 120_000L
    ) = MediaItem(
        id = id,
        uri = uri,
        name = if (type == MediaType.VIDEO) "clip_$id.mp4" else "track_$id.mp3",
        type = type,
        duration = duration,
        size = 1024L * 1024L,
        bucket = "Test",
        mime = if (type == MediaType.VIDEO) "video/mp4" else "audio/mpeg",
        dateAdded = 1_700_000_000L
    )
}
