package com.hyypucs.y2downloader.hls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsParserTest {

    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Korean",DEFAULT=NO,URI="audio/ko.m3u8"
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio/en.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aud"
        video/1080/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
        https://cdn.example.com/v/720.m3u8
    """.trimIndent()
    private val base = "https://site.com/watch/master.m3u8"

    @Test
    fun testParseMasterVariantsAndRelativeResolution() {
        val (variants, audioGroups) = HlsEngine.parseMaster(master, base)
        assertEquals(2, variants.size)
        assertEquals(5_000_000L, variants[0].bandwidth)
        assertEquals(1080, variants[0].height)
        assertEquals("https://site.com/watch/video/1080/index.m3u8", variants[0].url)
        assertEquals("aud", variants[0].audioGroup)
        assertEquals("https://cdn.example.com/v/720.m3u8", variants[1].url)
        assertNull(variants[1].audioGroup)
        // DEFAULT=YES rendition wins its group even when listed second.
        assertEquals("https://site.com/watch/audio/en.m3u8", audioGroups["aud"])
    }

    @Test
    fun testSelectVariant() {
        val (variants, _) = HlsEngine.parseMaster(master, base)
        assertEquals(1080, HlsEngine.selectVariant(variants, "best").height)
        assertEquals(720, HlsEngine.selectVariant(variants, "720").height)
        // A cap below every variant falls back to the smallest height.
        assertEquals(720, HlsEngine.selectVariant(variants, "100").height)
        // An unparsable quality string degrades to "best".
        assertEquals(1080, HlsEngine.selectVariant(variants, "hd").height)
        // Variants without RESOLUTION fall back to the top bandwidth.
        val noHeight = listOf(Variant(1_000_000L, 0, "u1", null), Variant(3_000_000L, 0, "u2", null))
        assertEquals("u2", HlsEngine.selectVariant(noHeight, "1080").url)
    }

    @Test
    fun testParseMediaKeyMapDurations() {
        val media = HlsEngine.parseMedia(
            """
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:7
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x0000000000000000000000000000000a
            #EXT-X-MAP:URI="init.mp4"
            #EXTINF:4.5,
            seg0.ts
            #EXTINF:6.0,
            seg1.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
            "https://x.com/pl/media.m3u8",
        )
        assertEquals(listOf("https://x.com/pl/seg0.ts", "https://x.com/pl/seg1.ts"), media.segments)
        assertEquals("https://x.com/pl/key.bin", media.keys[0]?.uri)
        assertEquals("0x0000000000000000000000000000000a", media.keys[0]?.ivHex)
        assertEquals("https://x.com/pl/init.mp4", media.initSegment)
        assertEquals(10.5, media.totalDuration, 0.001)
        assertTrue(media.endlist)
        assertEquals(7L, media.mediaSequence)
        assertEquals(listOf(4.5, 6.0), media.durations)
    }

    @Test
    fun testParseMediaKeyWithoutIvAndMethodNone() {
        // No IV attribute: the engine derives it from the media sequence later.
        val noIv = HlsEngine.parseMedia(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"k2\"\n#EXTINF:1.0,\ns0.ts\n#EXT-X-ENDLIST",
            "https://x.com/m.m3u8",
        )
        assertEquals("https://x.com/k2", noIv.keys[0]?.uri)
        assertNull(noIv.keys[0]?.ivHex)
        // METHOD=NONE clears the key for following segments.
        val none = HlsEngine.parseMedia(
            "#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n#EXTINF:1.0,\ns0.ts\n#EXT-X-ENDLIST",
            "https://x.com/m.m3u8",
        )
        assertNull(none.keys[0])
    }
}
