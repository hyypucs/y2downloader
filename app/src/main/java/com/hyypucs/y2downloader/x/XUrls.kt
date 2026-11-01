package com.hyypucs.y2downloader.x

/**
 * Pure X (Twitter) URL / variant logic — a port of the server-side
 * open-xdownload parser pieces (ExtractTweetURL, BestVariant,
 * NormalizeMediaURL), kept free of Android APIs so it can be checked
 * off-device.
 */
object XUrls {

    /** A tweet reference pulled out of a status URL. */
    data class TweetRef(val user: String, val id: String)

    // Same shape as the server parser: (x|twitter).com/<user>/status/<id>,
    // with an optional www./mobile. subdomain.
    private val statusPattern = Regex(
        """(?i)https?://(?:www\.|mobile\.)?(?:x|twitter)\.com/([^/?#]+)/status/([0-9]+)""",
    )

    /** Parse a status URL, or null when [url] is not a tweet link. */
    fun parse(url: String): TweetRef? {
        val m = statusPattern.find(url.trim()) ?: return null
        return TweetRef(user = m.groupValues[1], id = m.groupValues[2])
    }

    fun isTweetUrl(url: String): Boolean = parse(url) != null

    /** Canonical tweet URL used as the task's page URL / referer. */
    fun canonical(ref: TweetRef): String = "https://x.com/${ref.user}/status/${ref.id}"

    /** One downloadable encoding of a tweet video. */
    data class VideoVariant(
        val url: String,
        val contentType: String,
        val bitrate: Int,
    ) {
        val isMp4: Boolean
            get() = contentType.lowercase().contains("mp4") ||
                url.lowercase().contains(".mp4")

        val isPlaylist: Boolean
            get() = contentType.lowercase().contains("mpegurl") ||
                url.lowercase().contains(".m3u8")

        /**
         * Vertical resolution parsed from the variant URL — twimg
         * URLs carry it as a "<w>x<h>" path segment (…/pu/vid/1280x720/…).
         * 0 when the URL does not say.
         */
        val height: Int
            get() {
                val m = Regex("""(\d{3,4})x(\d{3,4})""").find(url) ?: return 0
                return minOf(m.groupValues[1].toInt(), m.groupValues[2].toInt())
            }
    }

    /**
     * Map the app's quality setting ("best" | "1080" | "720" | "480")
     * onto one variant: "best" takes the highest bitrate; a numeric
     * target takes the best variant at or below that height, falling
     * back to the smallest one above it when nothing fits (never to
     * nothing — the tweet has a video, the user asked for it).
     */
    fun selectVariant(variants: List<VideoVariant>, quality: String): VideoVariant? {
        val mp4 = variants.filter { it.isMp4 }
        if (mp4.isEmpty()) return null
        val target = quality.toIntOrNull()
        if (target == null) return mp4.maxByOrNull { it.bitrate }
        val fitting = mp4.filter { it.height in 1..target }
        if (fitting.isNotEmpty()) return fitting.maxByOrNull { it.bitrate }
        val withHeight = mp4.filter { it.height > 0 }
        if (withHeight.isNotEmpty()) return withHeight.minByOrNull { it.height }
        return mp4.maxByOrNull { it.bitrate }
    }

    /**
     * Port of the server's NormalizeMediaURL: drop the volatile
     * "?tag=N" query parameter from twimg media URLs (Twitter changes
     * it on re-encode); every other URL passes through untouched.
     */
    fun normalizeMediaUrl(rawUrl: String): String {
        val q = rawUrl.indexOf('?')
        if (q < 0) return rawUrl
        val host = runCatching { java.net.URI(rawUrl).host }.getOrNull()?.lowercase()
            ?: return rawUrl
        if (host != "twimg.com" && !host.endsWith(".twimg.com")) return rawUrl
        val base = rawUrl.substring(0, q)
        val kept = rawUrl.substring(q + 1)
            .split('&')
            .filter { it.isNotEmpty() && !it.startsWith("tag=") }
        return if (kept.isEmpty()) base else base + "?" + kept.joinToString("&")
    }
}
