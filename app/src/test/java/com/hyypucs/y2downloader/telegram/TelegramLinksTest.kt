package com.hyypucs.y2downloader.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramLinksTest {

    @Test
    fun testMessageLinks() {
        val yes = listOf(
            "https://t.me/durov/123",
            "https://t.me/c/123456/78",
            "https://t.me/c/123456/7/78", // private link inside a topic
            "https://t.me/+AbC_dEf-gh/12",
            "https://telegram.me/durov/1",
            "https://telegram.dog/durov/1",
            "https://www.t.me/durov/1",
            "https://t.me/durov/123?single",
        )
        for (u in yes) assertTrue("expected match: $u", TelegramLinks.isTelegramMessageUrl(u))
        val no = listOf(
            "https://t.me/durov", // no message id
            "https://t.me/ab/1", // usernames need 3+ chars
            "https://x.com/u/status/1",
            "https://example.com/t.me/durov/1",
        )
        for (u in no) assertFalse("expected no match: $u", TelegramLinks.isTelegramMessageUrl(u))
    }

    @Test
    fun testPrivateChatId() {
        assertEquals(-1001234567L, TelegramLinks.privateChatId("https://t.me/c/1234567/89"))
        assertNull(TelegramLinks.privateChatId("https://t.me/durov/123"))
        assertNull(TelegramLinks.privateChatId("https://example.com/"))
    }
}
