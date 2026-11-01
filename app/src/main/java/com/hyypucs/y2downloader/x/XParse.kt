package com.hyypucs.y2downloader.x

import com.hyypucs.y2downloader.core.Titles
import org.json.JSONArray
import org.json.JSONObject

/** The TweetDetail response could not yield a usable tweet. */
class XParseException(message: String) : Exception(message)

/**
 * Parses an X GraphQL TweetDetail response into the tweet's video
 * variants — a port of the server parser's path through the payload
 * (threaded_conversation_with_injections_v2 → tweet_results.result →
 * legacy.extended_entities.media[].video_info.variants), including
 * the TweetWithVisibilityResults unwrap. Depends only on org.json,
 * so it runs off-device against captured fixtures.
 */
object XParse {

    /** What extraction needs from one tweet. */
    data class TweetMedia(
        val title: String,
        val screenName: String,
        val variants: List<XUrls.VideoVariant>,
    )

    fun parseTweetDetail(body: String, focalTweetId: String): TweetMedia {
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw XParseException("X 응답을 해석하지 못했습니다")
        }
        val result = findTweetResult(root, focalTweetId)
            ?: run {
                val errors = root.optJSONArray("errors")
                val msg = if (errors != null && errors.length() > 0) {
                    errors.optJSONObject(0)?.optString("message").orEmpty()
                } else {
                    ""
                }
                throw XParseException(
                    if (msg.isNotEmpty()) "X 오류: $msg"
                    else "게시물을 찾지 못했습니다. 삭제됐거나 볼 수 없는 게시물일 수 있습니다.",
                )
            }
        return tweetFromResult(result)
    }

    /**
     * Locate the focal tweet's result object. The server reads
     * instructions[1] first (instructions[0] is TimelineClearCache)
     * and falls back to [0]; here every instruction/entry is scanned
     * and the entry whose id matches the focal tweet wins, so a
     * leading promoted/quoted entry cannot shadow it.
     */
    private fun findTweetResult(root: JSONObject, focalTweetId: String): JSONObject? {
        val instructions = root.optJSONObject("data")
            ?.optJSONObject("threaded_conversation_with_injections_v2")
            ?.optJSONArray("instructions") ?: return null
        var first: JSONObject? = null
        // instructions[1] is the usual home of the focal tweet; try
        // it first, then the rest in order.
        val order = (0 until instructions.length()).sortedBy { if (it == 1) 0 else 1 }
        for (i in order) {
            val entries = instructions.optJSONObject(i)?.optJSONArray("entries") ?: continue
            for (j in 0 until entries.length()) {
                val result = entries.optJSONObject(j)
                    ?.optJSONObject("content")
                    ?.optJSONObject("itemContent")
                    ?.optJSONObject("tweet_results")
                    ?.optJSONObject("result") ?: continue
                if (first == null) first = result
                if (unwrap(result)?.optString("rest_id") == focalTweetId) return result
            }
        }
        return first
    }

    /** TweetWithVisibilityResults wraps the real tweet one level down. */
    private fun unwrap(result: JSONObject): JSONObject? {
        var cur: JSONObject? = result
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.optString("__typename") == "TweetWithVisibilityResults" &&
                cur.optJSONObject("tweet") != null
            ) {
                cur = cur.optJSONObject("tweet")
                depth++
                continue
            }
            return cur
        }
        return cur
    }

    private fun tweetFromResult(rawResult: JSONObject): TweetMedia {
        val result = unwrap(rawResult) ?: throw XParseException("게시물을 읽지 못했습니다")
        val typename = result.optString("__typename")
        if (typename == "TweetUnavailable") {
            val reason = result.optString("reason")
            throw XParseException(
                when (reason) {
                    "Protected" -> "보호된 계정의 게시물입니다. 팔로우 중인 계정으로 로그인했는지 확인해 주세요."
                    "Nsf" -> "민감한 콘텐츠로 표시된 게시물이라 지금 세션에서는 열 수 없습니다."
                    "Suspended" -> "정지된 계정의 게시물입니다."
                    else -> "볼 수 없는 게시물입니다${if (reason.isNotEmpty()) " ($reason)" else ""}."
                },
            )
        }
        val legacy = result.optJSONObject("legacy")
            ?: throw XParseException("게시물 내용을 읽지 못했습니다")
        val author = parseAuthor(result)
        val variants = collectVariants(legacy)
        return TweetMedia(
            title = buildTitle(legacy.optString("full_text"), author.second),
            screenName = author.first,
            variants = variants,
        )
    }

    /** (screenName, displayName) from core.user_results.result.legacy. */
    private fun parseAuthor(result: JSONObject): Pair<String, String> {
        val userResult = result.optJSONObject("core")
            ?.optJSONObject("user_results")
            ?.optJSONObject("result")
        val unwrapped = userResult?.let { unwrap(it) } ?: userResult
        val legacy = unwrapped?.optJSONObject("legacy")
        return (legacy?.optString("screen_name") ?: "") to (legacy?.optString("name") ?: "")
    }

    /**
     * Display title: the tweet's first line, cleaned — the download
     * list already shows the page URL (which carries the author), so
     * the text is what distinguishes one video from the next.
     */
    private fun buildTitle(fullText: String, displayName: String): String {
        val firstLine = fullText.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        val cleaned = Titles.cleanTitle(firstLine)
        if (cleaned.isNotEmpty()) return cleaned.take(100)
        return if (displayName.isNotEmpty()) "${displayName}의 동영상" else "X 동영상"
    }

    private fun collectVariants(legacy: JSONObject): List<XUrls.VideoVariant> {
        val media = legacy.optJSONObject("extended_entities")?.optJSONArray("media")
            ?: legacy.optJSONObject("entities")?.optJSONArray("media")
            ?: return emptyList()
        val out = mutableListOf<XUrls.VideoVariant>()
        val seen = mutableSetOf<String>()
        for (i in 0 until media.length()) {
            val item = media.optJSONObject(i) ?: continue
            val type = item.optString("type")
            if (type != "video" && type != "animated_gif") continue
            val variants = item.optJSONObject("video_info")?.optJSONArray("variants") ?: continue
            out += parseVariants(variants, seen)
        }
        return out
    }

    private fun parseVariants(
        variants: JSONArray,
        seen: MutableSet<String>,
    ): List<XUrls.VideoVariant> {
        val out = mutableListOf<XUrls.VideoVariant>()
        for (i in 0 until variants.length()) {
            val v = variants.optJSONObject(i) ?: continue
            val url = v.optString("url")
            if (url.isEmpty() || !seen.add(url)) continue
            out += XUrls.VideoVariant(
                url = url,
                contentType = v.optString("content_type")
                    .ifEmpty { v.optString("contentType") },
                bitrate = v.optInt("bitrate"),
            )
        }
        return out
    }
}
