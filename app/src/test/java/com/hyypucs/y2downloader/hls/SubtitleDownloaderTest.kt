package com.hyypucs.y2downloader.hls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleDownloaderTest {

    @Test
    fun testParseSubtitles() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",DEFAULT=YES,URI="audio/eng.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Korean",DEFAULT=YES,AUTOSELECT=YES,LANGUAGE="ko",URI="subs/ko.m3u8"
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",DEFAULT=NO,AUTOSELECT=NO,LANGUAGE="en",URI="subs/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1920x1080,AUDIO="audio",SUBTITLES="subs"
            video/1080.m3u8
        """.trimIndent()

        val base = "https://example.com/stream/master.m3u8"
        val tracks = SubtitleDownloader.parseSubtitles(master, base)

        assertEquals(2, tracks.size)
        assertEquals("subs", tracks[0].groupId)
        assertEquals("Korean", tracks[0].name)
        assertEquals("ko", tracks[0].language)
        assertTrue(tracks[0].isDefault)
        assertTrue(tracks[0].isAutoSelect)
        assertEquals("https://example.com/stream/subs/ko.m3u8", tracks[0].url)

        assertEquals("English", tracks[1].name)
        assertEquals("en", tracks[1].language)
        assertEquals("https://example.com/stream/subs/en.m3u8", tracks[1].url)
    }

    @Test
    fun testConvertSegmentsToSrtWithTimestampMap() {
        val seg1 = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            00:00:01.000 --> 00:00:03.000
            첫 번째 자막
        """.trimIndent()

        val seg2 = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            00:00:03.500 --> 00:00:05.000
            두 번째 자막
        """.trimIndent()

        // MPEGTS: 900000 / 90 = 10000ms = 10s.
        // Seg1 start: 1000ms + 10000ms = 11000ms -> 00:00:11,000
        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg1, seg2))
        val expected = """
            1
            00:00:11,000 --> 00:00:13,000
            첫 번째 자막

            2
            00:00:13,500 --> 00:00:15,000
            두 번째 자막
        """.trimIndent() + "\n"

        assertEquals(expected, srt)
    }
}
