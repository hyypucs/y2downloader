package com.hyypucs.y2downloader.x

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class XParseTest {

    private fun tweetResult(legacyExtra: String = "") = """
        {
          "rest_id": "111",
          "__typename": "Tweet",
          "core": {"user_results": {"result": {"legacy": {"screen_name": "someone", "name": "썸원"}}}},
          "legacy": {
            "full_text": "첫 줄 제목\n둘째 줄은 무시",
            "extended_entities": {"media": [
              {"type": "video", "video_info": {"variants": [
                {"bitrate": 300000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/320x240/a.mp4?tag=12"},
                {"bitrate": 2000000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/b.mp4?tag=12"},
                {"content_type": "application/x-mpegURL", "url": "https://video.twimg.com/ext_tw_video/1/pu/pl/playlist.m3u8?tag=12"}
              ]}}
            ]}
            $legacyExtra
          }
        }
    """.trimIndent()

    private fun envelope(result: String) = """
        {"data": {"threaded_conversation_with_injections_v2": {"instructions": [
          {"type": "TimelineAddEntries", "entries": [
            {"entryId": "tweet-111", "content": {"itemContent": {"tweet_results": {"result": $result}}}}
          ]}
        ]}}}
    """.trimIndent()

    @Test
    fun testParsesVideoVariantsAndTitle() {
        val media = XParse.parseTweetDetail(envelope(tweetResult()), "111")
        assertEquals("첫 줄 제목", media.title)
        assertEquals("someone", media.screenName)
        assertEquals(3, media.variants.size)
        assertEquals(2, media.variants.count { it.isMp4 })
        assertEquals(1, media.variants.count { it.isPlaylist })
    }

    @Test
    fun testTweetWithVisibilityResultsUnwrapped() {
        val wrapped = """{"__typename": "TweetWithVisibilityResults", "tweet": ${tweetResult()}}"""
        val media = XParse.parseTweetDetail(envelope(wrapped), "111")
        assertEquals("someone", media.screenName)
        assertEquals(3, media.variants.size)
    }

    @Test
    fun testTweetWithoutMediaYieldsEmptyVariants() {
        val noMedia = """
        {
          "rest_id": "111",
          "core": {"user_results": {"result": {"legacy": {"screen_name": "someone", "name": "썸원"}}}},
          "legacy": {"full_text": "텍스트만 있는 트윗"}
        }
        """.trimIndent()
        val media = XParse.parseTweetDetail(envelope(noMedia), "111")
        assertTrue(media.variants.isEmpty())
    }

    @Test
    fun testErrorsPayloadThrowsWithMessage() {
        try {
            XParse.parseTweetDetail("""{"errors": [{"message": "Something bad"}]}""", "111")
            fail("expected XParseException")
        } catch (e: XParseException) {
            assertTrue(e.message!!.contains("Something bad"))
        }
    }

    @Test
    fun testInvalidJsonThrows() {
        try {
            XParse.parseTweetDetail("not json at all", "111")
            fail("expected XParseException")
        } catch (e: XParseException) {
            assertEquals("X 응답을 해석하지 못했습니다", e.message)
        }
    }
}
