package com.duplayer.app.data.manifest

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.34 核心回归：不再只测手搓的理想 JSON。
 *
 * 夹具来源：工程内 res/raw/ytdlp（真实 yt-dlp 2026.12.12）在本机对本地 HTTP 服务执行
 * `--dump-single-json --skip-download` 的真实输出：
 *  - real_ytdlp_single.json   : 网页 <video> 的 Generic 提取结果（含真实 http_headers / formats）
 *  - real_ytdlp_entries.json  : 三个真实 yt-dlp 条目（直链 mp4 / jpg 图片 / 网页 formats），
 *                               外层按 yt-dlp playlist 结构封装，用于验证递归展开与混合顺序。
 * 其余平台结构夹具按真实平台字段命名构造，用于覆盖 yt-dlp 主提取 + 平台补全的合并路径。
 */
class ManifestCoreTest {

    private fun fixture(name: String): JSONObject = JSONObject(
        javaClass.classLoader!!.getResourceAsStream("fixtures/$name")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
    )

    private fun compile(
        vararg s: CollectedSources,
        transport: ProbeTransport? = null,
        resolverUsed: String = "",
        proxyPath: String = "",
        ytDlpVersion: String = ""
    ) = ManifestCompiler.compile(s.toList(), transport, resolverUsed, proxyPath, ytDlpVersion)

    private fun candidate(url: String, w: Int, h: Int, vcodec: String = "avc1.4d401f",
                          acodec: String = "mp4a.40.2", br: Int = 2000,
                          container: String = "mp4", formatId: String = "f",
                          extractor: String = "yt-dlp"): VideoCandidate = VideoCandidate(
        url = url, width = w, height = h, vcodec = vcodec, acodec = acodec, bitrateKbps = br,
        container = container, formatId = formatId, mime = if (container == "mp4") "video/mp4" else "video/webm",
        sourceExtractors = setOf(extractor),
        compatibility = if (acodec == "none") CompatibilityTier.SEPARATE_AUDIO else CompatibilityTier.UNPROBED
    )

    private fun sourcesOf(extractor: String, vararg v: VideoCandidate) = CollectedSources(
        extractor, v.mapIndexed { i, c -> CollectedItem(i + 1, extractor, videos = listOf(c)) }
    )

    // ---------------------------------------------------------- 真实 yt-dlp JSON
    @Test fun real_ytdlp_single_json_yields_probeable_candidate_with_real_headers() {
        val s = YtDlpJson.collect(fixture("real_ytdlp_single.json"), "http://127.0.0.1:18923/index.html")
        assertNull(s.refused)
        val m = compile(s)
        assertEquals(1, m.videoCandidates.size)
        val c = m.videoCandidates[0]
        assertTrue(c.url.endsWith("clip.mp4"))
        assertTrue("real Referer header must survive", c.headers.values.any { it.contains("index.html") })
        assertEquals("mp4", c.container)
        assertEquals("video/mp4", c.mime)
        assertFalse(c.requiresSeparateAudio)
        assertTrue(m.diagnostics.stages.any { it.name == "collect" })
    }

    @Test fun real_ytdlp_entries_preserve_image_and_video_in_original_order() {
        val s = YtDlpJson.collect(fixture("real_ytdlp_entries.json"), "http://127.0.0.1:18923/index.html")
        assertNull(s.refused)
        val m = compile(s)
        assertEquals(ManifestKind.MIXED, m.kind)
        assertTrue("video must not be dropped", m.videoCandidates.isNotEmpty())
        assertTrue("image must not be dropped", m.galleryItems.any { it.type == GalleryItemType.IMAGE })
        assertTrue("real jpg entry", m.galleryItems.any { (it.stillUrl ?: "").endsWith("pic.jpg") })
        assertEquals("三个真实条目里两张 mp4 是同一媒体，按稳定身份去重后只剩一张静图",
            listOf(1), m.galleryItems.map { it.order })
        assertEquals(1, m.videoCandidates.size)
    }

    @Test fun recursive_entries_flattened_up_to_30_and_no_first_item_shortcut() {
        val leaf = { i: Int -> JSONObject().put("id", "e$i").put("ext", "jpg")
            .put("url", "https://cdn.test/$i.jpg").put("width", 1080).put("height", 1080) }
        val inner = JSONArray().apply { for (i in 20..29) put(leaf(i)) }
        val outer = JSONArray().apply {
            for (i in 1..19) put(leaf(i))
            put(JSONObject().put("_type", "playlist").put("entries", inner))
            put(JSONObject().put("_type", "url_transparent").put("url", "https://cdn.test/31.jpg")
                .put("ext", "jpg").put("id", "e31"))
        }
        val root = JSONObject().put("_type", "playlist").put("extractor_key", "Generic")
            .put("webpage_url", "https://x.test/p/1").put("entries", outer)
        val s = YtDlpJson.collect(root, "https://x.test/p/1")
        assertNull(s.refused)
        // 三个层级共 31 条，递归展开且上限 30
        assertEquals(YtDlpJson.MAX_ITEMS, s.rawEntryCount)
        val m = compile(s)
        assertEquals(30, m.galleryItems.size)
        assertEquals(ManifestKind.GALLERY, m.kind)
        assertEquals((1..30).toList(), m.galleryItems.map { it.order })
    }

    @Test fun single_post_guard_rejects_profile_hashtag_and_large_playlist() {
        assertNotNull(YtDlpJson.singlePostGuard(
            JSONObject().put("extractor_key", "InstagramUser").put("playlist_count", 5),
            "https://www.instagram.com/demo/"))
        assertNotNull(YtDlpJson.singlePostGuard(
            JSONObject().put("extractor_key", "TikTokHashtag"), "https://www.tiktok.com/tag/funny"))
        val arr = JSONArray().apply { for (i in 1..31) put(JSONObject().put("id", "$i")) }
        assertNotNull(YtDlpJson.singlePostGuard(
            JSONObject().put("_type", "playlist").put("entries", arr).put("playlist_count", 31),
            "https://www.youtube.com/playlist?list=PLx"))
        assertNull(YtDlpJson.singlePostGuard(
            JSONObject().put("extractor_key", "Instagram").put("playlist_count", 3),
            "https://www.instagram.com/p/Cx123/"))
    }

    // ---------------------------------------------------------- 平台轮播 / 实况
    @Test fun instagram_edge_sidecar_to_children_full_support() {
        val edges = JSONArray()
            .put(JSONObject().put("node", JSONObject().put("is_video", false).put("id", "n1")
                .put("display_url", "https://scontent.test/1.jpg").put("dimensions", JSONObject().put("width", 1080).put("height", 1350))))
            .put(JSONObject().put("node", JSONObject().put("is_video", true).put("id", "n2")
                .put("display_url", "https://scontent.test/2.jpg").put("video_url", "https://scontent.test/2.mp4")))
            .put(JSONObject().put("node", JSONObject().put("is_video", false).put("id", "n3")
                .put("display_url", "https://scontent.test/3.jpg")))
        val root = JSONObject().put("extractor_key", "Instagram")
            .put("webpage_url", "https://www.instagram.com/p/Cx123/")
            .put("edge_sidecar_to_children", JSONObject().put("edges", edges))
        val m = compile(YtDlpJson.collect(root, "https://www.instagram.com/p/Cx123/"))
        assertEquals(3, m.galleryItems.size)
        assertEquals(GalleryItemType.IMAGE, m.galleryItems[0].type)
        assertEquals(1080, m.galleryItems[0].width)
        assertEquals("sidecar 里的视频条目保持可播视频类型", GalleryItemType.VIDEO, m.galleryItems[1].type)
        assertNotNull(m.galleryItems[1].motionUrl)
        assertTrue(m.videoCandidates.any { it.url.endsWith("2.mp4") })
        assertEquals(3, m.galleryItems[2].order)
        assertEquals(3, m.galleryItems.size)
    }

    @Test fun tiktok_imagePost_supports_live_photo_and_motion_only_downgrade() {
        val images = JSONArray()
            .put(JSONObject().put("image", JSONObject().put("url_list", JSONArray().put("https://tk.test/a.jpeg"))
                .put("width", 1080).put("height", 1920))
                .put("video", JSONObject().put("url_list", JSONArray().put("https://tk.test/a.mp4"))))
            .put(JSONObject().put("video", JSONObject().put("url_list", JSONArray().put("https://tk.test/b.mp4"))))
        val root = JSONObject().put("extractor_key", "TikTok")
            .put("webpage_url", "https://www.tiktok.com/@u/photo/123")
            .put("imagePost", JSONObject().put("images", images))
        val m = compile(YtDlpJson.collect(root, "https://www.tiktok.com/@u/photo/123"))
        assertEquals(GalleryItemType.LIVE_PHOTO, m.galleryItems[0].type)
        assertNotNull(m.galleryItems[0].stillUrl); assertNotNull(m.galleryItems[0].motionUrl)
        assertEquals("只有动态内容时降级为视频/动图，不冒充实况照片",
            GalleryItemType.VIDEO, m.galleryItems[1].type)
        assertTrue(m.videoCandidates.any { it.url.endsWith("b.mp4") })
    }

    @Test fun live_photo_requires_both_still_and_motion() {
        val onlyMotion = GalleryItem(1, GalleryItemType.LIVE_PHOTO, motionUrl = "https://x.test/m.mp4")
        assertEquals(GalleryItemType.VIDEO, onlyMotion.normalized().type)
        val onlyStill = GalleryItem(1, GalleryItemType.LIVE_PHOTO, stillUrl = "https://x.test/s.jpg")
        assertEquals(GalleryItemType.IMAGE, onlyStill.normalized().type)
        val both = GalleryItem(1, GalleryItemType.LIVE_PHOTO, "https://x.test/s.jpg", "https://x.test/m.mp4")
        assertEquals(GalleryItemType.LIVE_PHOTO, both.normalized().type)
    }

    @Test fun twitter_multiimage_gif_and_video_mix() {
        fun variants(u: String) = JSONArray().put(JSONObject().put("content_type", "video/mp4")
            .put("bitrate", 2500000).put("url", u))
        val media = JSONArray()
            .put(JSONObject().put("type", "photo").put("media_url_https", "https://pbs.twimg.com/1.jpg"))
            .put(JSONObject().put("type", "photo").put("media_url_https", "https://pbs.twimg.com/2.jpg"))
            .put(JSONObject().put("type", "animated_gif").put("media_url_https", "https://pbs.twimg.com/g.gif")
                .put("video_info", JSONObject().put("variants", variants("https://video.twimg.com/gif.mp4"))))
            .put(JSONObject().put("type", "video").put("media_url_https", "https://pbs.twimg.com/p.jpg")
                .put("video_info", JSONObject().put("variants", variants("https://video.twimg.com/v.mp4"))))
        val root = JSONObject().put("extractor_key", "Twitter")
            .put("webpage_url", "https://x.com/u/status/123")
            .put("extended_entities", JSONObject().put("media", media))
        val m = compile(YtDlpJson.collect(root, "https://x.com/u/status/123"))
        assertEquals(4, m.galleryItems.size)
        assertEquals(2, m.videoCandidates.size)
        assertEquals(ManifestKind.MIXED, m.kind)
    }

    @Test fun douyin_image_text_note_and_mixed_post_keep_both_categories() {
        val images = JSONArray().put("https://p.douyin.com/1.jpeg").put("https://p.douyin.com/2.jpeg")
        val root = JSONObject().put("extractor_key", "Douyin")
            .put("webpage_url", "https://www.douyin.com/note/123")
            .put("images", images)
            .put("formats", JSONArray().put(JSONObject().put("url", "https://vod.douyin.com/v.mp4")
                .put("ext", "mp4").put("width", 1080).put("height", 1920).put("vcodec", "avc1.4d401f")
                .put("acodec", "mp4a.40.2")))
        val m = compile(YtDlpJson.collect(root, "https://www.douyin.com/note/123"))
        assertEquals(ManifestKind.MIXED, m.kind)
        assertEquals(2, m.galleryItems.size)
        assertEquals(1, m.videoCandidates.size)
    }

    @Test fun one_video_plus_one_image_is_mixed_not_gallery_or_video() {
        val images = JSONArray("[\"https://cdn.test/only.jpg\"]")
        val root = JSONObject().put("extractor_key", "Generic").put("images", images)
            .put("formats", JSONArray().put(JSONObject().put("url", "https://cdn.test/only.mp4")
                .put("ext", "mp4").put("width", 720).put("height", 1280)
                .put("vcodec", "avc1.4d401f").put("acodec", "mp4a.40.2")))
        val m = compile(YtDlpJson.collect(root, "https://cdn.test/post/1"))
        assertEquals(ManifestKind.MIXED, m.kind)
        assertEquals("一个视频时也不能丢图片", 1, m.galleryItems.size)
        assertEquals("一个图片时也不能丢视频", 1, m.videoCandidates.size)
    }

    // ---------------------------------------------------------- 合并 / 排序 / 画质
    @Test fun multiple_extraction_passes_merge_instead_of_replace_top_quality() {
        val firstPass = sourcesOf("yt-dlp", candidate("https://cdn.test/720.mp4", 1280, 720, formatId = "22"))
        val secondPass = sourcesOf("yt-dlp", candidate("https://cdn.test/1080.mp4", 1920, 1080, formatId = "137",
            acodec = "none", container = "mp4"))
        val thirdPass = sourcesOf("yt-dlp", candidate("https://cdn.test/4k.webm", 3840, 2160,
            vcodec = "vp9", acodec = "none", container = "webm", formatId = "313"))
        val m = compile(firstPass, secondPass, thirdPass)
        assertEquals(3, m.videoCandidates.size)
        assertEquals("4K", m.videoCandidates[0].tierLabel)
        assertEquals("1080P", m.videoCandidates[1].tierLabel)
        assertEquals("720P", m.videoCandidates[2].tierLabel)
        assertEquals("3840×2160 (4K)", m.diagnostics.maxResolution)
    }

    @Test fun platform_completion_merges_with_ytdlp_by_stable_identity_and_keeps_backups() {
        val yt = sourcesOf("yt-dlp", candidate("https://cdn.test/v.mp4?sig=aaa&expire=1", 1920, 1080, formatId = "137"))
        val platform = sourcesOf("instagram-completion",
            candidate("https://cdn.test/v.mp4?sig=bbb&expire=2", 1920, 1080, formatId = "137"))
        val m = compile(yt, platform)
        assertEquals("同一媒体不同签名必须去重", 1, m.videoCandidates.size)
        assertTrue(m.videoCandidates[0].sourceExtractors.containsAll(setOf("yt-dlp", "instagram-completion")))
        assertTrue(m.videoCandidates[0].backups.isNotEmpty())
    }

    @Test fun equal_resolution_prefers_h264_aac_mp4_but_keeps_other_codecs() {
        val vp9 = candidate("https://cdn.test/vp9.webm", 1920, 1080, vcodec = "vp9", acodec = "opus",
            container = "webm", formatId = "248")
        val h264 = candidate("https://cdn.test/h264.mp4", 1920, 1080, formatId = "137")
        val m = compile(sourcesOf("yt-dlp", vp9, h264))
        assertEquals("https://cdn.test/h264.mp4", m.videoCandidates[0].url)
        assertTrue(m.videoCandidates.any { it.url.endsWith("vp9.webm") })
    }

    @Test fun quality_options_first_is_auto_with_actual_top_tier() {
        val m = compile(sourcesOf("yt-dlp", candidate("https://cdn.test/4k.mp4", 3840, 2160, formatId = "313"),
            candidate("https://cdn.test/720.mp4", 1280, 720, formatId = "22")))
        val o = ManifestCompiler.qualityOptions(m)
        assertTrue(o[0].isAuto)
        assertTrue(o[0].label.contains("4K"))
        assertEquals(3, o.size)
        assertTrue(o[1].detail.contains("3840×2160"))
    }

    // ---------------------------------------------------------- 探测校验
    private class FakeTransport(private val responses: Map<String, ProbeResponse>) : ProbeTransport {
        override fun rangeGet(url: String, headers: Map<String, String>, offset: Int, length: Int) =
            responses[url] ?: ProbeResponse(200, url, mapOf("Content-Type" to "video/mp4"),
                "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1))
    }

    @Test fun probe_classifies_html_json_403_empty_and_real_file_headers() {
        fun kind(status: Int, ct: String, body: ByteArray) = HeaderClassifier.classify(status, ct, body)
        assertEquals(HeaderKind.HTML, kind(200, "text/html", "<!doctype html><html>".toByteArray()))
        assertEquals(HeaderKind.JSON, kind(200, "application/json", "{\"error\":\"x\"}".toByteArray()))
        assertEquals(HeaderKind.FORBIDDEN, kind(403, "text/html", "<html>403</html>".toByteArray()))
        assertEquals(HeaderKind.EMPTY, kind(200, "video/mp4", ByteArray(0)))
        assertEquals(HeaderKind.MP4, kind(206, "video/mp4", "\u0000\u0000\u0000\u0018ftypisom0000".toByteArray(Charsets.ISO_8859_1)))
        assertEquals(HeaderKind.HLS, kind(200, "application/vnd.apple.mpegurl", "#EXTM3U\n#EXT-X-VERSION:3".toByteArray()))
        assertEquals(HeaderKind.WEBM, kind(206, "video/webm",
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())))
    }

    @Test fun invalid_candidates_are_removed_before_display_and_mime_is_real() {
        val broken = "https://cdn.test/broken.mp4"
        val good = "https://cdn.test/good.mp4"
        val t = FakeTransport(mapOf(
            broken to ProbeResponse(200, broken, mapOf("Content-Type" to "text/html"), "<html>403</html>".toByteArray()),
            good to ProbeResponse(206, good, mapOf("Content-Type" to "video/mp4", "Content-Range" to "bytes 0-255/9000"),
                "\u0000\u0000\u0000\u0018ftypisom0000".toByteArray(Charsets.ISO_8859_1))
        ))
        val m = compile(sourcesOf("douyin-native", candidate(broken, 1920, 1080, formatId = "b"),
            candidate(good, 1280, 720, formatId = "g")), transport = t)
        assertEquals(1, m.videoCandidates.size)
        assertEquals(good, m.videoCandidates[0].url)
        assertEquals("video/mp4", m.videoCandidates[0].mime)
        assertEquals(CompatibilityTier.NATIVE_MP4_H264_AAC, m.videoCandidates[0].compatibility)
        assertTrue(m.diagnostics.notes.any { it.contains("无效") })
    }

    // ---------------------------------------------------------- 代理路径
    private class FakeRunner(
        private val valid: Set<String?>,
        private val clients: Set<String> = emptySet()
    ) : YtDlpRunner {
        val calls = ArrayList<String?>()
        override fun probe(url: String, proxyArg: String?, timeoutMs: Long): YtDlpProbeResult {
            calls += proxyArg
            val ok = proxyArg in valid
            return YtDlpProbeResult(ok, listOf(
                DiagnosticStage("dns", ok, "yt-dlp $proxyArg"),
                DiagnosticStage("tls", ok, ""), DiagnosticStage("http", ok, ""),
                DiagnosticStage("extractor", ok, "")
            ), if (ok) null else "no valid JSON", 42, if (ok) 2048 else 0)
        }
        override fun supportedYoutubeClients() = clients
        override fun version() = "2026.12.12"
    }

    @Test fun auto_proxy_tries_detected_then_direct_and_records_effective_path() {
        val runner = FakeRunner(setOf(null))
        val detected = listOf(ProxyPath(ProxyMode.LOCAL_HTTP, "http://127.0.0.1:7890", "http://127.0.0.1:7890", "port-scan"))
        val sel = ProxyPathResolver.select(runner, "https://x.test/video/1", detected, "auto")
        assertTrue(sel.ok)
        assertEquals(ProxyMode.DIRECT, sel.path.mode)
        assertEquals(listOf("http://127.0.0.1:7890", null), runner.calls)
        assertTrue(sel.stages.any { it.resolver == "yt-dlp" })
    }

    @Test fun auto_proxy_stops_on_first_valid_json() {
        val runner = FakeRunner(setOf("http://127.0.0.1:7890"))
        val detected = listOf(
            ProxyPath(ProxyMode.LOCAL_HTTP, "http://127.0.0.1:7890", "http://127.0.0.1:7890"),
            ProxyPath(ProxyMode.LOCAL_SOCKS5H, "socks5h://127.0.0.1:10808", "socks5h://127.0.0.1:10808")
        )
        val sel = ProxyPathResolver.select(runner, "https://x.test/video/1", detected, "auto")
        assertEquals("http://127.0.0.1:7890", sel.path.arg)
        assertEquals(1, runner.calls.size)
    }

    @Test fun custom_proxy_failure_never_silently_switches() {
        val runner = FakeRunner(setOf(null))
        val p = ProxyPath(ProxyMode.LOCAL_SOCKS5H, "socks5h://127.0.0.1:10808", "socks5h://127.0.0.1:10808")
        val sel = ProxyPathResolver.select(runner, "https://x.test/video/1", emptyList(), "custom", p)
        assertFalse(sel.ok)
        assertEquals(1, runner.calls.size)
        assertTrue(sel.note.contains("未切换"))
    }

    @Test fun local_socks_always_uses_socks5h_and_detects_common_ports() {
        assertEquals("socks5h://127.0.0.1:10808", ProxyPathResolver.forceSocks5h("socks5://127.0.0.1:10808"))
        val scanner = object : LocalPortScanner {
            override fun isOpen(host: String, port: Int, timeoutMs: Int) = port == 7890 || port == 10808
        }
        val paths = ProxyPathResolver.detectLocal(scanner)
        assertTrue(paths.any { it.mode == ProxyMode.LOCAL_HTTP && it.arg == "http://127.0.0.1:7890" })
        assertTrue(paths.any { it.mode == ProxyMode.LOCAL_SOCKS5H && it.arg == "socks5h://127.0.0.1:10808" })
        assertTrue(paths.none { it.arg?.startsWith("socks5://") == true })
    }

    @Test fun tun_mode_detected_when_vpn_active_and_no_local_proxy() {
        val p = ProxyPathResolver.detectLocal(null, null, object : TunDetector {
            override fun vpnActive() = true
        })
        assertEquals(ProxyMode.TUN, p.single().mode)
        assertNull(p.single().arg)
    }

    @Test fun self_check_reports_dns_tls_http_extractor_from_same_runtime() {
        val runner = FakeRunner(setOf(null))
        val stages = ProxyPathResolver.selfCheck(runner, "https://x.test/v", ProxyPath(ProxyMode.DIRECT, null, "直连"))
        assertEquals(setOf("dns", "tls", "http", "extractor"), stages.map { it.name }.toSet())
        assertTrue(stages.all { it.resolver == "yt-dlp" || it.name == "dns" })
    }

    // ---------------------------------------------------------- YouTube 客户端
    @Test fun youtube_fallback_clients_built_only_from_currently_supported_names() {
        // 取自工程内真实 yt-dlp 2026.12.12 的 yt_dlp/extractor/youtube/_base.py INNERTUBE_CLIENTS
        val actual = setOf("web", "web_safari", "web_embedded", "web_music", "web_creator",
            "android", "android_vr", "ios", "ios_producer", "visionos", "mweb")
        val chains = YouTubeClients.fallbackChains(actual)
        assertTrue(chains.isNotEmpty())
        assertTrue(chains.flatten().all { it in actual })
        assertTrue(chains.flatten().none { it in setOf("tv_embedded", "android_sdkless") })
        assertEquals("youtube:player_client=web_safari,android_vr", YouTubeClients.extractorArgs(chains[0]))
        assertTrue(YouTubeClients.fallbackChains(emptySet()).isEmpty())
    }

    // ---------------------------------------------------------- 故障切换
    @Test fun failover_same_tier_backup_then_next_tier_then_error() {
        val c1 = candidate("https://cdn.test/4k-a.mp4", 3840, 2160, formatId = "313")
        val c2 = candidate("https://cdn.test/4k-b.mp4", 3840, 2160, formatId = "313b")
        val c3 = candidate("https://cdn.test/1080.mp4", 1920, 1080, formatId = "137")
        val m = compile(sourcesOf("yt-dlp", c1, c2, c3))
        val f = PlaybackFailover(m)
        assertEquals(FailoverStep.PRIMARY, f.current()!!.step)
        val a = f.onFailure("FORMAT_ERROR", c1.url)!!
        assertEquals(FailoverStep.SAME_TIER_BACKUP, a.step)
        val b = f.onFailure("FORMAT_ERROR", a.url)!!
        assertEquals(FailoverStep.NEXT_TIER, b.step)
        assertTrue(b.downgraded); assertTrue(b.message.contains("自动降级"))
        assertNull("穷尽后才报错", f.onFailure("DECODE_ERROR", b.url))
        assertTrue(f.evidenceReport().contains("step=NEXT_TIER"))
    }

    @Test fun format_error_never_retries_the_same_broken_candidate_indefinitely() {
        val c = candidate("https://cdn.test/broken.mp4", 1280, 720, formatId = "b")
            .copy(backups = listOf("https://cdn.test/broken-mirror.mp4"))
        val f = PlaybackFailover(compile(sourcesOf("douyin-native", c)))
        val first = f.current()!!
        val second = f.onFailure("FORMAT_ERROR", first.url)!!
        assertEquals("https://cdn.test/broken-mirror.mp4", second.url)
        assertNotEquals(first.url, second.url)
        assertNull(f.onFailure("FORMAT_ERROR", second.url))
        assertEquals(2, f.history.count { it.startsWith("attempt=") })
    }

    // ---------------------------------------------------------- 序列化
    @Test fun session_json_exposes_real_options_gallery_and_diagnostics() {
        val m = compile(sourcesOf("yt-dlp", candidate("https://cdn.test/4k.mp4", 3840, 2160, formatId = "313")),
            resolverUsed = "yt-dlp+proxy", proxyPath = "socks5h://127.0.0.1:10808", ytDlpVersion = "2026.12.12")
        val j = ManifestJson.toSession(m, "sid", "https://x.test/p/1",
            listOf("/api/stream/t1"), audioUrls = listOf(null), galleryUrls = emptyList(),
            motionUrls = emptyList(), coverUrl = null)
        assertEquals("video", j.getString("kind"))
        assertEquals("4K", j.getJSONArray("variants").getJSONObject(0).getString("quality"))
        assertTrue(j.getJSONArray("quality_options").getJSONObject(0).getString("label").contains("4K"))
        assertEquals("yt-dlp+proxy", j.getJSONObject("diagnostics").getString("resolver_used"))
        assertEquals("socks5h://127.0.0.1:10808", j.getJSONObject("diagnostics").getString("proxy_path"))
        assertTrue(j.getJSONObject("diagnostics").getJSONArray("stages").length() >= 3)
        assertFalse(j.getJSONArray("variants").getJSONObject(0).getString("label").contains("无水印"))
    }
}
