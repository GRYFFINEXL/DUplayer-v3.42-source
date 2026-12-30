package com.duplayer.app.data

import org.junit.Assert.*
import org.junit.Test

/**
 * v3.35 B 站登录态 Cookie 白名单/完整性/合并回归（纯 JVM，不依赖 Android Keystore）。
 */
class BiliCookiesTest {

    @Test fun sanitize_keeps_only_bilibili_session_whitelist_and_strips_trackers() {
        val raw = "Cookie: SESSDATA=abc%2Cdef; bili_jct=jct123; DedeUserID=123456; DedeUserID__ckMd5=md5x; " +
            "buvid3=b3val; _ga=GA1.2.3; tracking=evil; SESSDATA=; sid=sidv; buvid_fp_extra=ignored-not-starts"
        val clean = BiliCookies.sanitize(raw)
        assertTrue(clean.contains("SESSDATA=abc%2Cdef"))
        assertTrue(clean.contains("bili_jct=jct123"))
        assertTrue(clean.contains("DedeUserID=123456"))
        assertTrue(clean.contains("DedeUserID__ckMd5=md5x"))
        assertTrue(clean.contains("buvid3=b3val"))
        assertFalse(clean.contains("_ga"))
        assertFalse(clean.contains("tracking"))
        assertFalse("空值不应保存", clean.contains("SESSDATA=;"))
        assertFalse(clean.startsWith("Cookie"))
    }

    @Test fun is_logged_in_requires_both_sessdata_and_dedeuserid() {
        assertFalse(BiliCookies.isLoggedIn(""))
        assertFalse(BiliCookies.isLoggedIn("SESSDATA=only"))
        assertFalse(BiliCookies.isLoggedIn("DedeUserID=1"))
        assertFalse(BiliCookies.isLoggedIn("SESSDATA=; DedeUserID=1"))
        assertTrue(BiliCookies.isLoggedIn("SESSDATA=abc; DedeUserID=42; bili_jct=x"))
    }

    @Test fun merge_user_session_wins_and_no_duplicate_keys() {
        val merged = BiliCookies.merge(
            "SESSDATA=user; DedeUserID=7; buvid3=userval",
            "buvid3=auto3; buvid4=auto4; b_nut=100"
        )
        val pairs = merged.split("; ").map { it.substringBefore('=') }
        assertEquals(pairs.size, pairs.toSet().size)
        assertTrue(merged.contains("SESSDATA=user"))
        assertTrue(merged.contains("DedeUserID=7"))
        assertTrue("用户会话优先于匿名 buvid", merged.contains("buvid3=userval"))
        assertTrue(merged.contains("buvid4=auto4"))
        assertTrue(merged.contains("b_nut=100"))
        // 空白自动值不应影响
        assertEquals("SESSDATA=u; DedeUserID=1", BiliCookies.merge("SESSDATA=u; DedeUserID=1", null))
    }
}
