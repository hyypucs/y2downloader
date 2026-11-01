package com.hyypucs.y2downloader.x

import com.hyypucs.y2downloader.core.CronetHttp
import com.hyypucs.y2downloader.core.Http
import com.hyypucs.y2downloader.core.StreamInfo
import com.hyypucs.y2downloader.extract.ExtractException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.net.URLEncoder

/** Extraction needs an X login first; the UI opens the login panel. */
class XLoginRequiredException :
    ExtractException("X 로그인이 필요합니다. 먼저 X에 로그인해 주세요.")

/**
 * Resolves a tweet link to a downloadable video, app-locally: the
 * X web GraphQL TweetDetail call the server-side open-xdownload
 * makes (same bearer, features and queryId candidates), but with
 * the in-app WebView login session and over the app's Cronet stack.
 * Protected / sensitive tweets work as far as the logged-in account
 * itself can see them — the session is the user's own.
 */
class XExtractor {

    /** This queryId is dead (404/422); try the next candidate. */
    private class QueryIdMiss : Exception()

    suspend fun extract(
        pageUrl: String,
        quality: String,
        onPhase: (String) -> Unit,
    ): StreamInfo {
        val ref = XUrls.parse(pageUrl)
            ?: throw ExtractException("X 게시물 주소를 해석하지 못했습니다")
        val creds = XSession.credentials() ?: throw XLoginRequiredException()
        onPhase("X 게시물 확인 중…")
        var lastMiss = false
        for (queryId in QUERY_IDS) {
            val body = try {
                fetchTweetDetail(queryId, ref.id, creds)
            } catch (e: QueryIdMiss) {
                lastMiss = true
                continue
            }
            val media = try {
                XParse.parseTweetDetail(body, ref.id)
            } catch (e: XParseException) {
                throw ExtractException(e.message ?: "게시물을 읽지 못했습니다")
            }
            return toStreamInfo(media, ref, pageUrl, quality)
        }
        throw ExtractException(
            if (lastMiss) {
                "X 서버가 요청을 받아들이지 않았습니다. 잠시 후 다시 시도해 주세요."
            } else {
                "게시물을 가져오지 못했습니다"
            },
        )
    }

    private fun toStreamInfo(
        media: XParse.TweetMedia,
        ref: XUrls.TweetRef,
        pageUrl: String,
        quality: String,
    ): StreamInfo {
        if (media.variants.isEmpty()) {
            throw ExtractException(
                "게시물에서 동영상을 찾지 못했습니다. 사진만 있는 게시물이거나 동영상이 삭제됐을 수 있습니다.",
            )
        }
        val canonical = XUrls.canonical(ref)
        val picked = XUrls.selectVariant(media.variants, quality)
        if (picked != null) {
            // A progressive mp4: streamed straight to a file by the
            // download service, no playlist/remux involved.
            return StreamInfo(
                streamUrl = XUrls.normalizeMediaUrl(picked.url),
                title = media.title,
                referer = canonical,
                cookie = "",
                userAgent = Http.BROWSER_UA,
                isDash = false,
                via = "x",
                directFile = true,
            )
        }
        // No mp4 variant: fall back to the HLS playlist variant and
        // let the regular engine handle it.
        val playlist = media.variants.firstOrNull { it.isPlaylist }
            ?: throw ExtractException("게시물에서 받을 수 있는 동영상 형식을 찾지 못했습니다")
        return StreamInfo(
            streamUrl = playlist.url,
            title = media.title,
            referer = canonical,
            cookie = "",
            userAgent = Http.BROWSER_UA,
            isDash = false,
            via = "x",
            directFile = false,
        )
    }

    private fun detailUrl(queryId: String, tweetId: String): String {
        val variables = """{"focalTweetId":"$tweetId","with_rux_injections":false,"includePromotedContent":true,"withCommunity":true,"withQuickPromoteEligibilityTweetFields":true,"withBirdwatchNotes":true,"withVoice":true,"withV2Timeline":true}"""
        val fieldToggles = """{"withArticleRichContentState":true,"withArticlePlainText":false,"withGrokAnalyze":false,"withDisallowedReplyControls":false}"""
        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
        return "https://x.com/i/api/graphql/$queryId/TweetDetail" +
            "?variables=${enc(variables)}&features=${enc(FEATURES)}&fieldToggles=${enc(fieldToggles)}"
    }

    private fun headers(creds: XSession.Credentials): Map<String, String> = mapOf(
        "Authorization" to "Bearer $BEARER",
        "X-Csrf-Token" to creds.csrfToken,
        "Cookie" to creds.cookieHeader,
        "User-Agent" to Http.BROWSER_UA,
        "Accept" to "application/json",
        "Referer" to "https://x.com/",
    )

    private suspend fun fetchTweetDetail(
        queryId: String,
        tweetId: String,
        creds: XSession.Credentials,
    ): String {
        val url = detailUrl(queryId, tweetId)
        if (CronetHttp.available()) {
            try {
                return CronetHttp.getString(url, headers(creds))
            } catch (e: CronetHttp.HttpStatusException) {
                throw mapStatus(e.status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Transport failure on Cronet — one plain-HTTP attempt
                // before giving up on this queryId.
                return fetchViaOkHttp(url, creds)
            }
        }
        return fetchViaOkHttp(url, creds)
    }

    private fun mapStatus(status: Int): Exception = when (status) {
        404, 422 -> QueryIdMiss()
        401, 403 -> ExtractException("X 세션이 만료됐습니다. 다시 로그인해 주세요.")
        429 -> ExtractException("X 요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.")
        else -> ExtractException("X 서버 오류입니다 (HTTP $status)")
    }

    private suspend fun fetchViaOkHttp(
        url: String,
        creds: XSession.Credentials,
    ): String = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        headers(creds).forEach { (k, v) -> builder.header(k, v) }
        Http.client.newCall(builder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw mapStatus(resp.code)
            resp.body?.string() ?: throw ExtractException("X에서 빈 응답이 왔습니다")
        }
    }

    companion object {
        // The X web client's public bearer (same one the server uses).
        private const val BEARER =
            "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D" +
                "1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"

        // X rotates GraphQL queryIds; try the known ones in order
        // (list ported from open-xdownload, newest first).
        private val QUERY_IDS = listOf(
            "559hs_YZNV4IgA3Z6zIIuw",
            "0hWvD1BQxiLm3Wn6xSEfuc",
            "V1ze5q3ijDS1VeLwLY0m7g",
            "qW7uAj2S2EfuJfW3UMk8oA",
            "YoZG9N3yM8W5C0sx7Tp3vw",
            "2RSA5sdIi3Ojr10SwWq4Nw",
        )

        // TweetDetail feature flags, verbatim from open-xdownload.
        private const val FEATURES =
            """{"rweb_video_screen_enabled":true,"rweb_cashtags_enabled":true,"profile_label_improvements_pcf_label_in_post_enabled":true,"responsive_web_profile_redirect_enabled":true,"rweb_tipjar_consumption_enabled":true,"verified_phone_label_enabled":true,"creator_subscriptions_tweet_preview_api_enabled":true,"responsive_web_graphql_timeline_navigation_enabled":true,"premium_content_api_read_enabled":true,"communities_web_enable_tweet_community_results_fetch":true,"c9s_tweet_anatomy_moderator_badge_enabled":true,"responsive_web_grok_analyze_button_fetch_trends_enabled":true,"responsive_web_grok_analyze_post_followups_enabled":true,"rweb_cashtags_composer_attachment_enabled":true,"responsive_web_jetfuel_frame":true,"responsive_web_grok_share_attachment_enabled":true,"responsive_web_grok_annotations_enabled":true,"articles_preview_enabled":true,"responsive_web_edit_tweet_api_enabled":true,"rweb_conversational_replies_downvote_enabled":true,"graphql_is_translatable_rweb_tweet_is_translatable_enabled":true,"view_counts_everywhere_api_enabled":true,"longform_notetweets_consumption_enabled":true,"responsive_web_twitter_article_tweet_consumption_enabled":true,"content_disclosure_indicator_enabled":true,"content_disclosure_ai_generated_indicator_enabled":true,"responsive_web_grok_show_grok_translated_post":true,"responsive_web_grok_analysis_button_from_backend":true,"post_ctas_fetch_enabled":true,"freedom_of_speech_not_reach_fetch_enabled":true,"standardized_nudges_misinfo":true,"tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled":true,"longform_notetweets_rich_text_read_enabled":true,"longform_notetweets_inline_media_enabled":true,"responsive_web_grok_image_annotation_enabled":true,"responsive_web_grok_imagine_annotation_enabled":true,"responsive_web_grok_community_note_auto_translation_is_enabled":true,"responsive_web_enhance_cards_enabled":true}"""
    }
}
