package com.hyypucs.y2downloader.x

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XUrlsTest {

    @Test
    fun testParseStatusUrls() {
        val ref = XUrls.parse("https://x.com/someuser/status/1234567890")
        assertEquals("someuser", ref?.user)
        assertEquals("1234567890", ref?.id)
        // Mobile/www hosts and trailing query strings parse the same.
        assertEquals("42", XUrls.parse("https://mobile.twitter.com/u2/status/42?s=20&t=x")?.id)
        assertEquals("42", XUrls.parse("https://www.x.com/u2/status/42")?.id)
        assertNull(XUrls.parse("https://example.com/u/status/123"))
        assertNull(XUrls.parse("https://x.com/u/status/abc"))
        assertEquals("https://x.com/someuser/status/1234567890", XUrls.canonical(ref!!))
    }

    private fun mp4(heightPath: String, bitrate: Int) = XUrls.VideoVariant(
        url = "https://video.twimg.com/ext_tw_video/1/pu/vid/$heightPath/v.mp4?tag=12",
        contentType = "video/mp4",
        bitrate = bitrate,
    )

    @Test
    fun testSelectVariant() {
        val v240 = mp4("320x240", 300_000)
        val v720 = mp4("1280x720", 2_000_000)
        val v1080 = mp4("1920x1080", 5_000_000)
        val playlist = XUrls.VideoVariant(
            "https://video.twimg.com/ext_tw_video/1/pu/pl/playlist.m3u8",
            "application/x-mpegURL",
            0,
        )
        val all = listOf(v240, v720, v1080, playlist)
        assertEquals(v1080, XUrls.selectVariant(all, "best"))
        assertEquals(v720, XUrls.selectVariant(all, "720"))
        // The cap picks the best fitting variant, not the nearest above.
        assertEquals(v240, XUrls.selectVariant(all, "480"))
        // Below every height: the smallest available wins.
        assertEquals(v240, XUrls.selectVariant(all, "100"))
        // Playlists are never picked for direct download.
        assertNull(XUrls.selectVariant(listOf(playlist), "best"))
    }

    @Test
    fun testNormalizeMediaUrl() {
        assertEquals(
            "https://video.twimg.com/a/b.mp4",
            XUrls.normalizeMediaUrl("https://video.twimg.com/a/b.mp4?tag=12"),
        )
        assertEquals(
            "https://video.twimg.com/a/b.mp4?x=1",
            XUrls.normalizeMediaUrl("https://video.twimg.com/a/b.mp4?tag=12&x=1"),
        )
        // Only twimg URLs are touched.
        assertEquals(
            "https://other.com/a.mp4?tag=12",
            XUrls.normalizeMediaUrl("https://other.com/a.mp4?tag=12"),
        )
        assertEquals("https://video.twimg.com/a/b.mp4", XUrls.normalizeMediaUrl("https://video.twimg.com/a/b.mp4"))
    }
}
