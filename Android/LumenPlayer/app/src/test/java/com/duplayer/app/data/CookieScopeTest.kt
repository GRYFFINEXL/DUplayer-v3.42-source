package com.duplayer.app.data

import org.junit.Assert.*
import org.junit.Test

class CookieScopeTest {
    @Test fun sameSiteSubdomainAndAlias() {
        assertTrue(CookieScope.applies("youtube.com", "www.youtube.com"))
        assertTrue(CookieScope.applies("youtube.com", "music.youtube.com"))
        assertTrue(CookieScope.applies("youtube.com", "youtu.be"))
        assertTrue(CookieScope.applies("x.com", "twitter.com"))
    }

    @Test fun otherSitesGetNothing() {
        assertFalse(CookieScope.applies("instagram.com", "youtube.com"))
        assertFalse(CookieScope.applies("x.com", "evilx.com"))
        assertFalse(CookieScope.applies("instagram.com", "instagram.com.evil.net"))
    }

    @Test fun redirectSameSiteOnly() {
        assertTrue(CookieScope.sameSite("v16.tiktok.com", "www.tiktok.com"))
        assertFalse(CookieScope.sameSite("www.tiktok.com", "cdn.example.net"))
        assertFalse(CookieScope.sameSite("10.0.0.1", "11.0.0.1"))
    }

    @Test fun rejectsNonSites() {
        assertNull(CookieScope.site("com"))
        assertNull(CookieScope.site(""))
        assertEquals("instagram.com", CookieScope.site("https://www.instagram.com/p/abc"))
    }
}
