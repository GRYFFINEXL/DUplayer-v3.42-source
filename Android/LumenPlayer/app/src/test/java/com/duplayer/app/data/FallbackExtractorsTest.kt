package com.duplayer.app.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * v3.36：不依赖 yt-dlp 的备用解析引擎解析逻辑测试。
 * 覆盖 YouTube Innertube / Piped、Instagram v1、X syndication 的 JSON → 统一候选/图库转换。
 */
class FallbackExtractorsTest {

    @Test fun youtube_video_id_supports_watch_short_shorts_embed_live() {
        assertEquals("dQw4w9WgXcQ", FallbackExtractors.youtubeVideoId("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=10"))
        assertEquals("dQw4w9WgXcQ", FallbackExtractors.youtubeVideoId("https://youtu.be/dQw4w9WgXcQ?si=x"))
        assertEquals("dQw4w9WgXcQ", FallbackExtractors.youtubeVideoId("https://www.youtube.com/shorts/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", FallbackExtractors.youtubeVideoId("https://www.youtube.com/embed/dQw4w9WgXcQ"))
        assertEquals("dQw4w9WgXcQ", FallbackExtractors.youtubeVideoId("https://www.youtube.com/live/dQw4w9WgXcQ"))
        assertNull(FallbackExtractors.youtubeVideoId("https://www.youtube.com/"))
    }

    @Test fun innertube_parses_muxed_and_adaptive_with_best_aac_audio() {
        val json = JSONObject()
            .put("playabilityStatus", JSONObject().put("status", "OK"))
            .put("videoDetails", JSONObject().put("title", "Test 4K").put("author", "Creator").put("lengthSeconds", "60"))
            .put("streamingData", JSONObject()
                .put("formats", JSONArray()
                    .put(JSONObject().put("itag", 18)
                        .put("url", "https://rr1.googlevideo.com/videoplayback?itag=18")
                        .put("mimeType", "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"")
                        .put("width", 640).put("height", 360).put("bitrate", 500000))
                    // 带 signatureCipher 的格式无法在无 JS 环境直接解签，必须跳过
                    .put(JSONObject().put("itag", 1402)
                        .put("url", "https://rr1.googlevideo.com/cipher-only")
                        .put("mimeType", "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"")
                        .put("width", 1280).put("height", 720)
                        .put("signatureCipher", "s=abc&url=https%3A%2F%2Fexample.com"))
                )
                .put("adaptiveFormats", JSONArray()
                    .put(JSONObject().put("itag", 137)
                        .put("url", "https://rr1.googlevideo.com/videoplayback?itag=137")
                        .put("mimeType", "video/mp4; codecs=\"avc1.640028\"")
                        .put("width", 1920).put("height", 1080).put("fps", 30).put("bitrate", 4500000))
                    .put(JSONObject().put("itag", 248)
                        .put("url", "https://rr1.googlevideo.com/videoplayback?itag=248")
                        .put("mimeType", "video/webm; codecs=\"vp9\"")
                        .put("width", 1920).put("height", 1080).put("fps", 60).put("bitrate", 3000000))
                    .put(JSONObject().put("itag", 251)
                        .put("url", "https://rr1.googlevideo.com/videoplayback?itag=251")
                        .put("mimeType", "audio/webm; codecs=\"opus\"").put("bitrate", 160000))
                    .put(JSONObject().put("itag", 140)
                        .put("url", "https://rr1.googlevideo.com/videoplayback?itag=140")
                        .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"").put("bitrate", 128000))
                )
            )
        val res = FallbackExtractors.parseInnertubePlayer(json.toString(), "dQw4w9WgXcQ", "UA")
        assertNotNull(res)
        val list = res!!.candidates
        assertTrue("360p muxed 保留", list.any { it.height == 360 && it.audioUrl == null && it.vcodec == "h264" })
        val hd = list.firstOrNull { it.height == 1080 && it.container == "mp4" && it.vcodec == "h264" }
        assertNotNull("1080p H.264 分离流必须存在", hd)
        assertEquals("https://rr1.googlevideo.com/videoplayback?itag=140", hd!!.audioUrl)
        assertEquals("audio/mp4", hd.audioMime)
        assertTrue("VP9 档位也必须保留", list.any { it.height == 1080 && it.container == "webm" })
        assertFalse("signatureCipher 格式必须跳过", list.any { it.url.contains("cipher-only") })
        assertEquals("Test 4K", res.title)
    }

    @Test fun innertube_rejects_non_ok_playability() {
        val json = JSONObject()
            .put("playabilityStatus", JSONObject().put("status", "LOGIN_REQUIRED"))
            .put("streamingData", JSONObject().put("formats", JSONArray()))
        assertNull(FallbackExtractors.parseInnertubePlayer(json.toString(), "dQw4w9WgXcQ", "UA"))
    }

    @Test fun piped_streams_pairs_audio_and_skips_video_only_without_audio() {
        val json = JSONObject()
            .put("title", "Piped Title")
            .put("uploader", "Piped Author")
            .put("duration", 90)
            .put("videoStreams", JSONArray()
                .put(JSONObject().put("url", "https://cdn.piped.test/1080.mp4").put("mimeType", "video/mp4")
                    .put("width", 1920).put("height", 1080).put("bitrate", 4000000).put("videoOnly", true).put("codecs", "avc1").put("itag", 137))
                .put(JSONObject().put("url", "https://cdn.piped.test/360.mp4").put("mimeType", "video/mp4")
                    .put("width", 640).put("height", 360).put("bitrate", 500000).put("videoOnly", false).put("codecs", "avc1, mp4a").put("itag", 18))
            )
            .put("audioStreams", JSONArray()
                .put(JSONObject().put("url", "https://cdn.piped.test/a.webm").put("mimeType", "audio/webm").put("bitrate", 160000))
                .put(JSONObject().put("url", "https://cdn.piped.test/a.m4a").put("mimeType", "audio/mp4").put("bitrate", 128000))
            )
        val res = FallbackExtractors.parsePipedStreams(json.toString(), "dQw4w9WgXcQ", emptyMap())
        assertNotNull(res)
        val v1080 = res!!.candidates.first { it.height == 1080 }
        assertEquals("https://cdn.piped.test/a.m4a", v1080.audioUrl)
        assertEquals("audio/mp4", v1080.audioMime)
        assertTrue(res.candidates.any { it.height == 360 && it.audioUrl == null })
    }

    @Test fun instagram_shortcode_base64url_decodes_to_media_id() {
        assertEquals("64", FallbackExtractors.instagramMediaId("BA"))
        assertEquals("0", FallbackExtractors.instagramMediaId("A"))
        assertEquals("1", FallbackExtractors.instagramMediaId("B"))
        assertNull(FallbackExtractors.instagramMediaId("bad!char"))
        assertNull(FallbackExtractors.instagramMediaId(""))
    }

    @Test fun instagram_api_v1_parses_mixed_carousel() {
        val carouselItem = JSONObject()
            .put("media_type", 1)
            .put("original_width", 1080).put("original_height", 1080)
            .put("image_versions2", JSONObject().put("candidates", JSONArray()
                .put(JSONObject().put("url", "https://scontent.test/small.jpg").put("width", 640))
                .put(JSONObject().put("url", "https://scontent.test/big.jpg").put("width", 1080))))
        val carouselVideo = JSONObject()
            .put("media_type", 2)
            .put("original_width", 1080).put("original_height", 1920)
            .put("image_versions2", JSONObject().put("candidates", JSONArray()
                .put(JSONObject().put("url", "https://scontent.test/video-thumb.jpg").put("width", 1080))))
            .put("video_versions", JSONArray()
                .put(JSONObject().put("url", "https://scontent.test/v-low.mp4").put("width", 480).put("height", 854))
                .put(JSONObject().put("url", "https://scontent.test/v-high.mp4").put("width", 1080).put("height", 1920)))
        val body = JSONObject()
            .put("items", JSONArray().put(JSONObject()
                .put("media_type", 8)
                .put("caption", JSONObject().put("text", "轮播标题"))
                .put("user", JSONObject().put("username", "alice"))
                .put("carousel_media", JSONArray().put(carouselItem).put(carouselVideo))))
            .toString()
        val res = FallbackExtractors.parseInstagramApiV1(body, emptyMap())
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals("轮播标题", res.title)
        assertEquals("alice", res.author)
        assertEquals(2, res.gallery.size)
        assertEquals("https://scontent.test/big.jpg", res.gallery[0].url)
        assertEquals("video", res.gallery[1].type)
        assertEquals("https://scontent.test/v-high.mp4", res.gallery[1].motionUrl)
    }

    @Test fun instagram_api_v1_parses_single_video() {
        val body = JSONObject()
            .put("items", JSONArray().put(JSONObject()
                .put("media_type", 2)
                .put("original_width", 1080).put("original_height", 1920)
                .put("image_versions2", JSONObject().put("candidates", JSONArray()
                    .put(JSONObject().put("url", "https://scontent.test/thumb.jpg").put("width", 1080))))
                .put("video_versions", JSONArray()
                    .put(JSONObject().put("url", "https://scontent.test/reel.mp4").put("width", 1080).put("height", 1920)))
                .put("user", JSONObject().put("username", "bob"))))
            .toString()
        val res = FallbackExtractors.parseInstagramApiV1(body, mapOf("User-Agent" to "x"))
        assertNotNull(res)
        assertEquals("video", res!!.kind)
        assertEquals("1080P", res.candidates.first().quality)
        assertEquals("https://scontent.test/reel.mp4", res.candidates.first().url)
    }

    @Test fun x_syndication_parses_photo_and_video_details() {
        val body = JSONObject()
            .put("text", "图文混合")
            .put("user", JSONObject().put("name", "Alice").put("screen_name", "alice"))
            .put("mediaDetails", JSONArray()
                .put(JSONObject().put("type", "photo")
                    .put("media_url_https", "https://pbs.twimg.com/media/a.jpg?format=jpg&name=large"))
                .put(JSONObject().put("type", "video")
                    .put("media_url_https", "https://pbs.twimg.com/ext_tw_video_thumb/thumb.jpg")
                    .put("original_info", JSONObject().put("width", 1920).put("height", 1080))
                    .put("video_info", JSONObject().put("variants", JSONArray()
                        .put(JSONObject().put("content_type", "application/x-mpegURL").put("url", "https://video.twimg.com/x.m3u8"))
                        .put(JSONObject().put("content_type", "video/mp4").put("bitrate", 832000).put("url", "https://video.twimg.com/low.mp4"))
                        .put(JSONObject().put("content_type", "video/mp4").put("bitrate", 2176000).put("url", "https://video.twimg.com/high.mp4"))))))
        val res = FallbackExtractors.parseSyndicationTweet(body.toString(), emptyMap())
        assertNotNull(res)
        assertEquals("gallery", res!!.kind)
        assertEquals(2, res.gallery.size)
        assertTrue("原图参数升级", res.gallery[0].url.contains("name=orig"))
        assertEquals("video", res.gallery[1].type)
        assertEquals("https://video.twimg.com/high.mp4", res.gallery[1].motionUrl)
        assertTrue(res.gallery[1].width == 1920 && res.gallery[1].height == 1080)
    }

    @Test fun syndication_token_is_alphanumeric_lowercase() {
        val token = FallbackExtractors.syndicationToken("1234567890123456789")
        assertTrue(token.isNotEmpty())
        assertTrue(Regex("^[0-9a-z]+$").matches(token))
        assertEquals("", FallbackExtractors.syndicationToken("not-a-number"))
    }
}
