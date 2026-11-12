package com.hyypucs.y2downloader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlPolicyTest {

    @Test
    fun testAllowedSchemes() {
        assertTrue(UrlPolicy.isAllowed("http://example.com/watch/1"))
        assertTrue(UrlPolicy.isAllowed("https://example.com/watch/1"))
        assertFalse(UrlPolicy.isAllowed("ftp://example.com/f"))
        assertFalse(UrlPolicy.isAllowed("file:///sdcard/x"))
        assertFalse(UrlPolicy.isAllowed("intent://example.com#Intent;end"))
        assertFalse(UrlPolicy.isAllowed("not a url"))
    }

    @Test
    fun testPrivateHostsRejected() {
        val denied = listOf(
            "http://127.0.0.1/", "http://127.5.6.7/", "http://localhost/admin",
            "http://10.1.2.3/", "http://192.168.0.1/", "http://0.0.0.0/",
            "http://172.16.0.1/", "http://172.31.255.255/",
            // link-local (cloud metadata) and CGNAT ranges
            "http://169.254.169.254/latest/meta-data", "http://169.254.0.1/",
            "http://100.64.0.1/", "http://100.127.255.254/",
            "http://[::1]/",
        )
        for (u in denied) assertFalse("expected denied: $u", UrlPolicy.isAllowed(u))
        val allowed = listOf(
            "http://172.15.0.1/", "http://172.32.0.1/",
            "http://100.63.0.1/", "http://100.128.0.1/",
            "https://11.0.0.1/", "https://192.169.0.1/",
        )
        for (u in allowed) assertTrue("expected allowed: $u", UrlPolicy.isAllowed(u))
    }

    @Test
    fun testNormalize() {
        // A bare host gets https://.
        assertEquals("https://example.com/watch/1", UrlPolicy.normalize("example.com/watch/1"))
        // Shared text wrapped in prose: the first URL-ish token wins.
        assertEquals("https://example.com/v/1", UrlPolicy.normalize("이 영상 https://example.com/v/1 봐봐"))
        // Private addresses never normalize.
        assertNull(UrlPolicy.normalize("http://192.168.1.1/admin"))
        assertNull(UrlPolicy.normalize("169.254.169.254/latest/meta-data"))
        assertNull(UrlPolicy.normalize("   "))
    }

    @Test
    fun testExtractUrl() {
        assertEquals(
            "https://example.com/a/b",
            UrlPolicy.extractUrl("제목: https://example.com/a/b ..."),
        )
        assertNull(UrlPolicy.extractUrl("no url here"))
        assertNull(UrlPolicy.extractUrl(null))
    }
}
