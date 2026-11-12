package com.hyypucs.y2downloader.core

import org.junit.Assert.assertEquals
import org.junit.Test

class TitlesTest {

    @Test
    fun testCleanTitleStripsBrandAndReplaySuffix() {
        // A digit-free trailing segment is the site brand and is dropped.
        assertEquals("아는 형님 310화", Titles.cleanTitle("아는 형님 310화 - 후후티비"))
        // A trailing segment with digits belongs to the episode title.
        assertEquals("아는 형님 - 8화", Titles.cleanTitle("아는 형님 - 8화"))
        assertEquals("무한도전", Titles.cleanTitle("무한도전 다시보기"))
        assertEquals("제목 하나", Titles.cleanTitle("  제목   하나  "))
    }

    @Test
    fun testPickFromHeadings() {
        // Stopwords are skipped.
        assertEquals("그 해 우리는 3화", Titles.pickFromHeadings(listOf("줄거리", "그 해 우리는 3화")))
        // An episode marker is preferred over a plain heading.
        assertEquals("본편 5화", Titles.pickFromHeadings(listOf("오프닝 영상", "본편 5화")))
        assertEquals("", Titles.pickFromHeadings(listOf("로그인", "회원가입")))
        assertEquals("", Titles.pickFromHeadings(emptyList()))
    }

    @Test
    fun testFileBaseName() {
        assertEquals("가 나 다 은", Titles.fileBaseName("가/나:다*은?", "fb"))
        assertEquals("fb", Titles.fileBaseName("   ", "fb"))
        assertEquals("fb", Titles.fileBaseName("", "fb"))
        // Long titles are capped at 80 chars.
        assertEquals(80, Titles.fileBaseName("가".repeat(120), "fb").length)
    }
}
