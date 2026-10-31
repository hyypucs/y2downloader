package com.hyypucs.y2downloader.core

/**
 * Title cleanup, ported from the web service's extractor: a page's
 * <title>/og:title carries the site brand and a "다시보기" suffix,
 * while the video's own title usually sits in an h1/h2 on the page.
 */
object Titles {
    private val episodeRegex = Regex("""(\d+\s*화|\d+\s*회|시즌\s*\d+|EP\s*\d+)""", RegexOption.IGNORE_CASE)
    private val stopwords = listOf(
        "줄거리", "댓글", "작품정보", "전체회차", "출연진", "인기컨텐츠",
        "인기 콘텐츠", "검색어", "로그인", "회원가입", "공지", "카테고리",
    )

    /** Trim a trailing brand segment (" - 후후티비") and "다시보기". */
    fun cleanTitle(raw: String): String {
        var t = raw.replace(Regex("""\s+"""), " ").trim()
        val m = Regex("""^(.*\S)\s+[-|]\s+([^-|]+)$""").find(t)
        if (m != null && m.groupValues[2].none { it.isDigit() }) {
            // A trailing segment with digits (시즌1, 8화) belongs to the
            // episode title and is kept; a digit-free one is the brand.
            t = m.groupValues[1].trim()
        }
        t = t.replace(Regex("""\s*다시보기\s*$"""), "").trim()
        return t
    }

    /**
     * Pick the video's own title from the page's headings, preferring
     * one with an episode marker. Returns "" when no heading qualifies.
     */
    fun pickFromHeadings(headings: List<String>): String {
        val cands = mutableListOf<String>()
        for (raw in headings) {
            val txt = raw.replace(Regex("""\s+"""), " ").trim()
            if (txt.isEmpty() || txt.length > 60) continue
            if (txt.count { it == ',' } >= 2) continue // site tagline listing categories
            if (stopwords.any { txt.contains(it) }) continue
            val cleaned = cleanTitle(txt)
            if (cleaned.isNotEmpty()) cands.add(cleaned)
        }
        if (cands.isEmpty()) return ""
        return cands.firstOrNull { episodeRegex.containsMatchIn(it) } ?: cands.first()
    }

    /** Sanitize a title into a safe mp4 file name (without extension). */
    fun fileBaseName(title: String, fallback: String): String {
        val cleaned = title.replace(Regex("""[\\/:*?"<>|\x00-\x1F]"""), " ")
            .replace(Regex("""\s+"""), " ").trim().take(80)
        return cleaned.ifEmpty { fallback }
    }
}
