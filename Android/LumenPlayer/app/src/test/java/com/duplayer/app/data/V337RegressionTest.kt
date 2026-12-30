package com.duplayer.app.data

import com.duplayer.app.data.manifest.ProxyMode
import com.duplayer.app.data.manifest.ProxyPath
import com.duplayer.app.data.manifest.ProxyPathResolver
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.37 回归测试：
 * 1) 小红书/抖音图文 + Live 实况（gallery 优先，静图与实况流成对保留，BGM 单独输出）
 * 2) YouTube Invidious 备用解析（muxed + 分离音轨配对）
 * 3) Instagram 嵌入页转义 JSON 直链兜底
 * 4) 自动代理选路：TUN/VPN 优先，直连兜底永不被挤出候选
 */
class V337RegressionTest {

    @Test fun xiaohongshu_gallery_live_photo_and_plain_images() {
        val html = """<script>window.__INITIAL_STATE__={"note":{"noteDetailMap":{"67abc":{"note":{"type":"normal","title":"t","imageList":[
{"urlDefault":"https:\u002F\u002Fsns-webpic-qc.xhscdn.com\u002Fimg1.jpg","urlPre":"https://sns-webpic-qc.xhscdn.com/pre1.jpg","width":1080,"height":1440,"livePhoto":true,"stream":{"h264":[{"masterUrl":"http:\u002F\u002Fsns-video-qc.xhscdn.com\u002Flive1.mp4"}]}},
{"urlDefault":"https://sns-webpic-qc.xhscdn.com/img2.webp","width":1080,"height":1440},
{"infoList":[{"url":"https://sns-webpic-qc.xhscdn.com/img3.jpg"}]}
]}}}}},"firstNoteId":"67abc"}</script>"""
        val res = MediaCarouselExtractor.extractXiaohongshuGallery(html, emptyMap(), "测试笔记")
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals(3, res.gallery.size)
        val live = res.gallery[0]
        assertEquals("live_photo", live.type)
        assertEquals("https://sns-webpic-qc.xhscdn.com/img1.jpg", live.url)
        assertEquals("http://sns-video-qc.xhscdn.com/live1.mp4", live.motionUrl)
        assertEquals("image", res.gallery[1].type)
        assertEquals("https://sns-webpic-qc.xhscdn.com/img2.webp", res.gallery[1].url)
        assertEquals("image", res.gallery[2].type)
        assertEquals("https://sns-webpic-qc.xhscdn.com/img3.jpg", res.gallery[2].url)
    }

    @Test fun xiaohongshu_gallery_skips_empty_list_and_handles_h265_backup() {
        val html = """{"note":{"imageList":[]},"imageList":[
{"url":"https:\u002F\u002Fsns-webpic-qc.xhscdn.com\u002Fa.jpg","width":100,"height":200,
 "stream":{"h265":[{"backupUrls":["https:\u002F\u002Fsns-video-qc.xhscdn.com\u002Flive-h265.mp4"]}]}}
]}"""
        val res = MediaCarouselExtractor.extractXiaohongshuGallery(html, emptyMap(), "")
        assertNotNull(res)
        assertEquals(1, res!!.gallery.size)
        assertEquals("live_photo", res.gallery[0].type)
        assertEquals("https://sns-video-qc.xhscdn.com/live-h265.mp4", res.gallery[0].motionUrl)
        assertEquals("小红书图文", res.title)
    }

    @Test fun douyin_gallery_keeps_images_live_motion_and_bgm_separately() {
        val html = """{"item_list":[{"images":[
{"url_list":["https://p3-sign.douyinpic.com/img1.jpeg"],"width":1080,"height":1440,
 "video":{"play_addr":{"url_list":["https://v3.douyinvod.com/live1.mp4"]}}},
{"url_list":["https://p3-sign.douyinpic.com/img2.jpeg"],"width":1080,"height":1440},
{"url_list":[]}
],"music":{"play_url":{"uri":"music","url_list":["https://sf3-cdn-tos.douyinstatic.com/obj/ies-music/bgm.mp3"]}}}]}"""
        val res = MediaCarouselExtractor.extractDouyinGallery(mapOf("p" to html), emptyMap(), "图文")
        assertNotNull(res)
        assertEquals(2, res!!.gallery.size)
        assertEquals("live_photo", res.gallery[0].type)
        assertEquals("https://v3.douyinvod.com/live1.mp4", res.gallery[0].motionUrl)
        assertEquals("image", res.gallery[1].type)
        assertEquals("https://sf3-cdn-tos.douyinstatic.com/obj/ies-music/bgm.mp3", res.bgmUrl)
    }

    @Test fun invidious_streams_muxed_and_adaptive_audio_pairing() {
        val json = JSONObject()
            .put("title", "Inv Title").put("author", "Inv Author").put("lengthSeconds", 42)
            .put("formatStreams", JSONArray()
                .put(JSONObject().put("url", "https://inv.test/360.mp4").put("type", "video/mp4; codecs=\"avc1,mp4a\"")
                    .put("resolution", "640x360").put("itag", 18)))
            .put("adaptiveFormats", JSONArray()
                .put(JSONObject().put("url", "https://inv.test/1080.mp4").put("type", "video/mp4; codecs=\"avc1\"")
                    .put("resolution", "1920x1080").put("bitrate", "4000000").put("itag", 137))
                .put(JSONObject().put("url", "https://inv.test/a.webm").put("type", "audio/webm; codecs=\"opus\"")
                    .put("bitrate", "160000").put("itag", 251))
                .put(JSONObject().put("url", "https://inv.test/a.m4a").put("type", "audio/mp4; codecs=\"mp4a\"")
                    .put("bitrate", "128000").put("itag", 140)))
        val res = FallbackExtractors.parseInvidiousVideo(json.toString(), "dQw4w9WgXcQ", emptyMap())
        assertNotNull(res)
        assertTrue(res!!.candidates.any { it.height == 360 && it.audioUrl == null })
        val hd = res.candidates.first { it.height == 1080 }
        assertEquals("https://inv.test/a.m4a", hd.audioUrl)
        assertEquals("audio/mp4", hd.audioMime)
        assertEquals("h264", hd.vcodec)
        assertEquals("Inv Title", res.title)
        assertTrue(res.candidates.all { c -> c.compatibility != "INVALID" })
    }

    @Test fun instagram_escaped_video_url_fallback() {
        val html = """<html><head><meta property="og:title" content="Reel Title"></head><body>
<script>var cfg = {"video_url":"https:\/\/scontent.cdninstagram.com\/v\/reel.mp4\u0026sig=abc"};</script>
</body></html>"""
        val res = MediaCarouselExtractor.parseInstagramPayload(html, "https://www.instagram.com/reel/ABC/")
        assertNotNull(res)
        assertEquals("video", res!!.kind)
        assertEquals("https://scontent.cdninstagram.com/v/reel.mp4&sig=abc", res.candidates.first().url)
        assertEquals("Reel Title", res.title)
    }

    @Test fun instagram_api_v1_video_url_field_fallback() {
        val body = JSONObject()
            .put("items", JSONArray().put(JSONObject()
                .put("media_type", 2)
                .put("video_url", "https://scontent.test/direct-video.mp4")
                .put("image_versions2", JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("url", "https://scontent.test/thumb.jpg").put("width", 640))))
            )).toString()
        val res = FallbackExtractors.parseInstagramApiV1(body, emptyMap())
        assertNotNull(res)
        assertEquals("video", res!!.kind)
        assertEquals("https://scontent.test/direct-video.mp4", res.candidates.first().url)
    }

    @Test fun auto_proxy_candidates_prefer_tun_and_never_drop_direct() {
        val sys = ProxyPath(ProxyMode.LOCAL_HTTP, "http://10.0.0.2:8080", "http://10.0.0.2:8080", "system")
        val locals = (1..5).map { i -> ProxyPath(ProxyMode.LOCAL_HTTP, "http://127.0.0.1:${7890 + i}", "local$i", "port-scan") }
        val withTun = ProxyPathResolver.autoCandidates(listOf(sys) + locals, tunActive = true)
        assertEquals(4, withTun.size)
        assertEquals("system", withTun[0].detectedBy)
        assertEquals("TUN/VPN 默认路由", withTun[1].masked)
        assertNull(withTun[1].arg)
        assertTrue("VPN 活跃时直连/TUN 路径必须保留", withTun.any { it.mode == ProxyMode.DIRECT && it.arg == null })

        val noTun = ProxyPathResolver.autoCandidates(listOf(sys) + locals, tunActive = false)
        assertEquals(4, noTun.size)
        assertNotNull("无 VPN 时直连兜底仍必须保留", noTun.last().takeIf { it.mode == ProxyMode.DIRECT })
        assertTrue(noTun.any { it.mode == ProxyMode.DIRECT })

        val onlyLocals = ProxyPathResolver.autoCandidates(locals, tunActive = true)
        assertEquals(ProxyMode.DIRECT, onlyLocals.first().mode)
        assertEquals(4, onlyLocals.size)
    }
}
