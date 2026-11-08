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

        // MPEGTS: 900000 / 90 = 10000ms = 10s is the TS clock's base,
        // not a media position: the remuxed mp4 starts at 0, so cues
        // are normalized against the first segment's raw offset and
        // land at their LOCAL times.
        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg1, seg2))
        val expected = """
            1
            00:00:01,000 --> 00:00:03,000
            첫 번째 자막

            2
            00:00:03,500 --> 00:00:05,000
            두 번째 자막
        """.trimIndent() + "\n"

        assertEquals(expected, srt)
    }

    @Test
    fun testConvertAccumulatingLocal() {
        // Packager whose LOCAL accumulates across segments (and whose
        // X-TIMESTAMP-MAP lists LOCAL before MPEGTS): seg2's raw
        // offset is 1800000/90 - 10000 = 10000ms, same as seg1's, so
        // after normalization its 11s cue stays at 11s.
        val seg1 = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            00:00:01.000 --> 00:00:02.000
            첫째
        """.trimIndent()
        val seg2 = """
            WEBVTT
            X-TIMESTAMP-MAP=LOCAL:00:00:10.000,MPEGTS:1800000

            00:00:11.000 --> 00:00:12.000
            둘째
        """.trimIndent()

        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg1, seg2))
        assertTrue(srt.contains("00:00:01,000 --> 00:00:02,000"))
        assertTrue(srt.contains("00:00:11,000 --> 00:00:12,000"))
    }

    @Test
    fun testRollingCueDedupedToUnion() {
        val seg1 = """
            WEBVTT

            00:00:04.000 --> 00:00:06.000
            같은 말
        """.trimIndent()
        val seg2 = """
            WEBVTT

            00:00:04.000 --> 00:00:08.500
            같은 말
        """.trimIndent()

        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg1, seg2, seg1))
        assertEquals(1, srt.split("같은 말").size - 1)
        assertTrue(srt.contains("00:00:04,000 --> 00:00:08,500"))
    }

    @Test
    fun testTouchingSameTextCuesStaySeparate() {
        // Back-to-back utterances of the same text (windows merely
        // touching, start == previous end) are NOT a rolling-caption
        // repeat and must not merge into one cue.
        val seg = """
            WEBVTT

            00:00:01.000 --> 00:00:02.000
            네

            00:00:02.000 --> 00:00:03.000
            네
        """.trimIndent()

        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg))
        assertEquals(2, srt.split("네").size - 1)
    }

    @Test
    fun testCueTextTagsStrippedAndEntitiesUnescaped() {
        val seg = """
            WEBVTT

            00:00:01.000 --> 00:00:02.000
            <c.color>안녕</c> &amp; <v 철수>반가워</v>
        """.trimIndent()

        val srt = SubtitleDownloader.convertSegmentsToSrt(listOf(seg))
        assertTrue(srt.contains("안녕 & 반가워"))
        assertTrue(!srt.contains("<c>") && !srt.contains("&amp;"))
    }
}
