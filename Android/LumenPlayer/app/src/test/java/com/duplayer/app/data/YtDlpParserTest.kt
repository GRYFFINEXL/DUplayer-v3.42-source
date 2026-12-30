package com.duplayer.app.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v3.34：旧测试里「手搓理想 JSON + 硬编码客户端/证书策略」的断言已随架构重构更新。
 * 递归 entries、真实 yt-dlp JSON、混合内容、顶档合并、探测、代理选路、故障切换的
 * 端到端覆盖见 data/manifest/ManifestCoreTest.kt（夹具来自真实 yt-dlp 2026.12.12 输出）。
 */
class YtDlpParserTest {

    private fun fmt(
        id: String,
        url: String,
        ext: String = "mp4",
        protocol: String = "https",
        vcodec: String = "avc1.4d401f",
        acodec: String = "mp4a.40.2",
        width: Int = 1280,
        height: Int = 720,
        tbr: Double = 1200.0,
        headers: JSONObject? = null,
        cookies: String? = null
    ): JSONObject = JSONObject()
        .put("format_id", id)
        .put("url", url)
        .put("ext", ext)
        .put("protocol", protocol)
        .put("vcodec", vcodec)
        .put("acodec", acodec)
        .put("width", width)
        .put("height", height)
        .put("tbr", tbr)
        .apply {
            if (headers != null) put("http_headers", headers)
            if (cookies != null) put("cookies", cookies)
        }

    @Test fun parseInfo_now_compiles_a_unified_manifest_with_highest_real_tier() {
        val headers = JSONObject()
            .put("User-Agent", "Mozilla/5.0 yt-dlp-test")
            .put("Accept", "*/*")
            .put("Host", "should.be.removed")
        val formats = JSONArray()
            .put(fmt("140", "https://cdn.example/audio.m4a", ext = "m4a", vcodec = "none", acodec = "mp4a.40.2", height = 0, width = 0, tbr = 128.0, headers = headers))
            .put(fmt("313", "https://cdn.example/4k-video.webm", ext = "webm", vcodec = "vp9", acodec = "none", width = 3840, height = 2160, tbr = 16000.0, headers = headers))
            .put(fmt("248", "https://cdn.example/1080-video.mp4", ext = "mp4", vcodec = "avc1.640028", acodec = "none", width = 1920, height = 1080, tbr = 4200.0, headers = headers))
            .put(fmt("18", "https://cdn.example/360.mp4", width = 640, height = 360, tbr = 500.0, headers = headers))
            .put(fmt("22", "https://cdn.example/720.mp4", width = 1280, height = 720, tbr = 1500.0, headers = headers))
        val info = JSONObject()
            .put("_type", "video")
            .put("extractor_key", "Youtube")
            .put("webpage_url", "https://www.youtube.com/watch?v=test123")
            .put("title", "Demo YouTube Clip")
            .put("uploader", "Demo Channel")
            .put("duration", 135.5)
            .put("thumbnail", "https://i.ytimg.com/vi/test123/hqdefault.jpg")
            .put("formats", formats)

        val r = YtDlpEngine.parseInfo(info, "https://www.youtube.com/watch?v=test123")
        assertNotNull("必须产出统一清单", r.manifest)
        assertEquals("YouTube", r.sourceLabel)
        assertEquals("Demo Channel", r.author)
        val first = r.candidates[0]
        assertEquals("https://cdn.example/4k-video.webm", first.url)
        assertEquals("4K", first.quality)
        assertEquals("https://cdn.example/audio.m4a", first.audioUrl)
        assertEquals("Mozilla/5.0 yt-dlp-test", first.headers["User-Agent"])
        assertFalse(first.headers.containsKey("Host"))
        assertEquals("1080P", r.candidates[1].quality)
        assertTrue(r.candidates.any { it.url == "https://cdn.example/720.mp4" && it.audioUrl == null })
        assertEquals(2160, r.height)
        assertEquals(3840, r.width)
        assertEquals(135.5, r.duration!!, 0.01)
        assertEquals("4K", r.manifest!!.videoCandidates.first().tierLabel)
        assertEquals("3840×2160 (4K)", r.manifest!!.diagnostics.maxResolution)
    }

    @Test fun portrait_video_labels_use_short_side_resolution() {
        val formats = JSONArray()
            .put(fmt("p1080", "https://cdn.example/1080v.mp4", width = 1080, height = 1920, tbr = 3000.0))
            .put(fmt("p720", "https://cdn.example/720v.mp4", width = 720, height = 1280, tbr = 1500.0))
        val info = JSONObject().put("extractor_key", "TikTok")
            .put("webpage_url", "https://www.tiktok.com/@demo/video/999")
            .put("title", "Portrait Clip").put("formats", formats)
        val r = YtDlpEngine.parseInfo(info, "https://www.tiktok.com/@demo/video/999")
        assertEquals("1080P", r.candidates[0].quality)
        assertEquals("720P", r.candidates[1].quality)
    }

    @Test fun tiktok_propagates_format_cookies_for_cdn_playback() {
        val formats = JSONArray().put(fmt("h264_720",
            "https://v16-webapp-prime.tiktok.com/video/tos/demo.mp4",
            width = 720, height = 1280, cookies = "tt_chain_token=abc123; ttwid=xyz789"))
        val info = JSONObject().put("extractor_key", "TikTok")
            .put("webpage_url", "https://www.tiktok.com/@demo/video/12345")
            .put("title", "TikTok Demo").put("formats", formats)
        val r = YtDlpEngine.parseInfo(info, "https://www.tiktok.com/@demo/video/12345")
        assertEquals("TikTok", r.sourceLabel)
        assertEquals(1, r.candidates.size)
        assertEquals("tt_chain_token=abc123; ttwid=xyz789", r.candidates[0].headers["Cookie"])
    }

    @Test fun prefers_h264_over_av1_at_same_resolution() {
        val formats = JSONArray()
            .put(fmt("av1_720", "https://cdn.example/720-av1.mp4", vcodec = "av01.0.05M.08", width = 1280, height = 720, tbr = 1800.0))
            .put(fmt("avc_720", "https://cdn.example/720-h264.mp4", vcodec = "avc1.64001f", width = 1280, height = 720, tbr = 1400.0))
        val info = JSONObject().put("extractor_key", "Youtube")
            .put("webpage_url", "https://www.youtube.com/watch?v=avc")
            .put("title", "Codec Test").put("formats", formats)
        val r = YtDlpEngine.parseInfo(info, "https://www.youtube.com/watch?v=avc")
        assertEquals("https://cdn.example/720-h264.mp4", r.candidates[0].url)
        assertTrue("其它编码仍保留为可选项", r.candidates.any { it.url.endsWith("720-av1.mp4") })
    }

    @Test fun playlist_wrapper_unwraps_entries_without_first_playable_shortcut() {
        val video = JSONObject().put("_type", "video").put("extractor_key", "Twitter")
            .put("webpage_url", "https://x.com/demo/status/123").put("title", "X post")
            .put("formats", JSONArray().put(fmt("hls-720", "https://video.twimg.com/v.m3u8", ext = "mp4", protocol = "m3u8_native")))
        val playlist = JSONObject().put("_type", "playlist").put("title", "Multi video post")
            .put("entries", JSONArray().put(video))
        val r = YtDlpEngine.parseInfo(playlist, "https://x.com/demo/status/123")
        assertEquals("X", r.sourceLabel)
        assertEquals("hls", r.kind)
        assertEquals(1, r.candidates.size)
        assertEquals("https://video.twimg.com/v.m3u8", r.candidates[0].url)
        assertEquals("application/vnd.apple.mpegurl", r.candidates[0].mime)
    }

    @Test fun dash_video_pairs_audio_and_never_invents_no_watermark_labels() {
        val formatsWithAudio = JSONArray()
            .put(fmt("v1080", "https://scontent.example/video-only.mp4", vcodec = "avc1", acodec = "none", width = 1920, height = 1080))
            .put(fmt("a1", "https://scontent.example/audio.m4a", ext = "m4a", vcodec = "none", acodec = "mp4a", width = 0, height = 0))
        val info = JSONObject().put("extractor_key", "Instagram")
            .put("webpage_url", "https://www.instagram.com/reel/demo/")
            .put("title", "Reel").put("formats", formatsWithAudio)
        val r = YtDlpEngine.parseInfo(info, "https://www.instagram.com/reel/demo/")
        assertEquals("Instagram", r.sourceLabel)
        assertEquals(1, r.candidates.size)
        assertEquals("1080P", r.candidates[0].quality)
        assertEquals("https://scontent.example/audio.m4a", r.candidates[0].audioUrl)
        assertFalse(r.candidates[0].label.orEmpty().contains("无水印"))
    }

    @Test fun direct_top_level_url_generic_format_without_codecs() {
        val info = JSONObject().put("_type", "video").put("extractor_key", "Generic")
            .put("webpage_url", "https://example.org/watch/123").put("title", "Example")
            .put("url", "https://cdn.example.org/video.mp4").put("ext", "mp4")
            .put("width", 640).put("height", 360)
        val r = YtDlpEngine.parseInfo(info, "https://example.org/watch/123")
        assertEquals(1, r.candidates.size)
        assertEquals("https://cdn.example.org/video.mp4", r.candidates[0].url)
        assertEquals(360, r.height)
        assertNotNull(r.candidates[0].mime)
    }

    @Test fun rejects_mhtml_and_empty_result() {
        val formats = JSONArray()
            .put(fmt("garbage", "mhtml:https://example.com/x"))
        val info = JSONObject().put("extractor_key", "Generic").put("title", "No direct stream")
            .put("formats", formats)
        var code = ""
        try { YtDlpEngine.parseInfo(info, "https://example.com/page") }
        catch (e: LumenExtractors.ExtractException) { code = e.code }
        assertEquals("NO_MEDIA", code)
    }

    @Test fun primary_options_no_longer_force_clients_or_disable_cert_checks() {
        assertTrue(YtDlpEngine.isProxyTargetPlatform("www.youtube.com"))
        assertFalse(YtDlpEngine.isProxyTargetPlatform("www.bilibili.com"))
        assertTrue("首选参数交给当前 yt-dlp 默认客户端", YtDlpEngine.buildPrimaryOptions("www.youtube.com", true).isEmpty())
        assertTrue("代理开启也不再 blanket --no-check-certificates", YtDlpEngine.buildPrimaryOptions("x.com", true).isEmpty())
        val ytChain = YtDlpEngine.buildFallbackOptionChain("www.youtube.com", RuntimeException("Sign in"), true)
        assertTrue("客户端链为空时不硬编码 tv_embedded/android_sdkless", ytChain.isEmpty())
        val xChain = YtDlpEngine.buildFallbackOptionChain("x.com", RuntimeException("guest token"), true)
        assertTrue(xChain.any { s -> s.any { it.second == "twitter:api=syndication" } })
        assertTrue(YtDlpEngine.buildFallbackOptionChain("www.bilibili.com", RuntimeException("err"), true).isEmpty())
        val drm = LumenExtractors.ExtractException("DRM_PROTECTED", "drm", "hint", 403)
        assertNull(YtDlpEngine.buildFallbackOptions("www.youtube.com", drm))
    }

    @Test fun instagram_carousel_parser_extracts_highest_res_photos_and_video() {
        val sidecar = JSONObject().put("shortcode_media", JSONObject()
            .put("owner", JSONObject().put("username", "ig_creator"))
            .put("edge_media_to_caption", JSONObject().put("edges", JSONArray().put(JSONObject().put("node", JSONObject().put("text", "Carousel Post")))))
            .put("edge_sidecar_to_children", JSONObject().put("edges", JSONArray()
                .put(JSONObject().put("node", JSONObject().put("is_video", false)
                    .put("display_resources", JSONArray()
                        .put(JSONObject().put("src", "https://ig.cdn/p1_640.jpg").put("config_width", 640).put("config_height", 800))
                        .put(JSONObject().put("src", "https://ig.cdn/p1_1080.jpg").put("config_width", 1080).put("config_height", 1350)))))
                .put(JSONObject().put("node", JSONObject().put("is_video", true)
                    .put("video_url", "https://ig.cdn/clip.mp4")
                    .put("dimensions", JSONObject().put("width", 1080).put("height", 1920)))))))
        val res = MediaCarouselExtractor.parseInstagramPayload(sidecar.toString(), "https://www.instagram.com/p/ABC123/")
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals("ig_creator", res.author)
        assertEquals(2, res.gallery.size)
        assertEquals("image", res.gallery[0].type)
        assertEquals("https://ig.cdn/p1_1080.jpg", res.gallery[0].url)
        assertEquals("video", res.gallery[1].type)
        assertEquals("https://ig.cdn/clip.mp4", res.gallery[1].url)
    }

    @Test fun tiktok_photo_carousel_and_live_photo_parser() {
        val html = """
            <html><script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
            {"__DEFAULT_SCOPE__":{"webapp.video-detail":{"itemInfo":{"itemStruct":{
              "desc":"TikTok Photo Mode + Live","author":{"nickname":"tt_user"},
              "music":{"playUrl":"https://sf16.tiktokcdn.com/bgm.mp3"},
              "imagePost":{"images":[
                {"imageURL":{"urlList":["https://p16.tiktokcdn.com/photo1.jpg"]},"imageWidth":1080,"imageHeight":1440},
                {"imageURL":{"urlList":["https://p16.tiktokcdn.com/photo2.jpg"]},"imageWidth":1080,"imageHeight":1440,
                 "livePhoto":{"playAddr":{"urlList":["https://v16.tiktokcdn.com/live2.mp4"]}}}
              ]}}}}}}}
            </script></html>
        """.trimIndent()
        val res = MediaCarouselExtractor.parseTikTokHtml(html, "https://www.tiktok.com/@tt_user/photo/123456")
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals("TikTok", res.sourceLabel)
        assertEquals("https://sf16.tiktokcdn.com/bgm.mp3", res.bgmUrl)
        assertEquals(2, res.gallery.size)
        assertEquals("image", res.gallery[0].type)
        assertEquals("live_photo", res.gallery[1].type)
        assertEquals("https://v16.tiktokcdn.com/live2.mp4", res.gallery[1].motionUrl)
    }

    @Test fun twitter_fx_api_upgrades_images_to_orig() {
        val payload = JSONObject().put("tweet", JSONObject().put("text", "X Photo Post")
            .put("author", JSONObject().put("name", "XCreator"))
            .put("media", JSONObject().put("all", JSONArray()
                .put(JSONObject().put("type", "photo").put("url", "https://pbs.twimg.com/media/abc.jpg?name=medium").put("width", 2048).put("height", 1365))
                .put(JSONObject().put("type", "photo").put("url", "https://pbs.twimg.com/media/def.jpg").put("width", 1920).put("height", 1080)))))
        val res = MediaCarouselExtractor.parseTwitterApiJson(payload.toString(), "https://x.com/u/status/1")
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals(2, res.gallery.size)
        assertTrue(res.gallery[0].url.contains("name=orig"))
    }

    @Test fun site_list_parser_accepts_markdown_styles() {
        val md = """
            # Supported sites
            - **youtube**: YouTube.com - YouTube videos
            - **bilibili**: Bilibili.com - Bilibili videos
            - twitter: X/Twitter
            - `not-a-key`
            - **instagram**: Instagram
        """.trimIndent()
        val keys = YtDlpUpdater.parseSiteKeys(md)
        assertTrue(keys.contains("youtube")); assertTrue(keys.contains("bilibili"))
        assertTrue(keys.contains("twitter")); assertTrue(keys.contains("instagram"))
        assertFalse(keys.contains("not-a-key"))
    }

    @Test fun network_proxy_normalizes_and_upgrades_socks5_dns() {
        assertEquals("http://127.0.0.1:7890", NetworkProxy.normalizeProxyUrl("127.0.0.1:7890"))
        val socks = NetworkProxy.parseProxyUrl("socks5://user:secret@127.0.0.1:10808")
        assertNotNull(socks)
        assertTrue(socks!!.isSocks)
        assertEquals("socks5h://user:secret@127.0.0.1:10808", socks.forYtDlp())
        assertEquals("socks5://user:***@127.0.0.1:10808", socks.maskedUrl())
        assertNull(NetworkProxy.parseProxyUrl("ftp://127.0.0.1:21"))
        assertNull(NetworkProxy.parseProxyUrl("http://127.0.0.1:99999"))
    }

    @Test fun normalize_url_keeps_functional_params_and_strips_trackers() {
        val cleaned = LumenExtractors.normalizeUrl("https://www.youtube.com/watch?v=abc123&si=track999&utm_source=share&ts=42")
        assertTrue(cleaned.contains("v=abc123")); assertTrue(cleaned.contains("ts=42"))
        assertFalse(cleaned.contains("si=track999")); assertFalse(cleaned.contains("utm_source"))
    }

    @Test fun version_comparison_handles_date_tags() {
        assertTrue(YtDlpUpdater.isNewer("2026.12.18", "2026.12.12"))
        assertFalse(YtDlpUpdater.isNewer("2026.12.12", "2026.12.12"))
        assertFalse(YtDlpUpdater.isNewer("2025.11.12", "2026.12.12"))
    }

    @Test fun youtube_fallback_clients_are_dynamic_not_hardcoded() {
        val available = setOf("web", "web_safari", "android_vr", "tv", "mweb")
        val chains = com.duplayer.app.data.manifest.YouTubeClients.fallbackChains(available)
        assertTrue(chains.isNotEmpty())
        assertTrue(chains.flatten().all { it in available })
        assertTrue(chains.flatten().none { it in setOf("tv_embedded", "android_sdkless") })
        assertTrue(YtDlpEngine.buildFallbackOptions("www.youtube-nocookie.com", RuntimeException("boom")) == null)
    }

    @Test fun proxy_credentials_are_decoded_for_auth_and_reencoded_for_urls() {
        val p = NetworkProxy.parseProxyUrl("socks5h://demo:p%40ss%3A1@127.0.0.1:10808")
        assertNotNull(p)
        assertEquals("demo", p!!.user)
        assertEquals("p@ss:1", p.pass)
        assertEquals("socks5h://demo:p%40ss%3A1@127.0.0.1:10808", p.forYtDlp())
    }

    @Test fun quicktime_brand_probe_distinguishes_qt_from_mp4() {
        val qt = "abcdftypqt  ".toByteArray(Charsets.US_ASCII)
        val mp4 = "abcdftypisom".toByteArray(Charsets.US_ASCII)
        assertTrue(MediaFormats.isQuickTimeBrand(qt, qt.size))
        assertFalse(MediaFormats.isQuickTimeBrand(mp4, mp4.size))
        assertFalse(MediaFormats.isQuickTimeBrand(qt, 8))
    }
}
