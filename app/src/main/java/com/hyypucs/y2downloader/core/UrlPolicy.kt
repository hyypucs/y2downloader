package com.hyypucs.y2downloader.core

import java.net.URI

/**
 * Input policy for user-supplied page URLs (red-team review): only
 * http/https, and never at private / loopback hosts. The app loads
 * arbitrary pages in a WebView, so intent:, file: and friends must
 * never reach it, and a shared link must not be able to point the
 * WebView at the home router or the NAS admin page.
 */
object UrlPolicy {
    private val privateHostRegex = Regex(
        """^(localhost|127\.\d{1,3}\.\d{1,3}\.\d{1,3}|0\.0\.0\.0|""" +
            """10\.\d{1,3}\.\d{1,3}\.\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|""" +
            """172\.(1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|::1|\[::1\]|""" +
            """f[cd][0-9a-f]{2}:[0-9a-f:]*|fe[89ab][0-9a-f]:[0-9a-f:]*)$""",
        RegexOption.IGNORE_CASE,
    )

    /** True when [url] may be loaded/fetched by this app. */
    fun isAllowed(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        if (privateHostRegex.matches(host)) return false
        return true
    }

    /**
     * Normalize raw user input into a loadable URL, or null when it is
     * unusable. Bare hosts ("example.com/watch/1") get https://.
     */
    fun normalize(raw: String): String? {
        var t = raw.trim()
        if (t.isEmpty()) return null
        // Shared text often wraps the URL in prose — take the first URL-ish token.
        if (!t.startsWith("http", ignoreCase = true)) {
            val m = Regex("""https?://\S+""").find(t) ?: Regex("""\S+\.\S+/\S*""").find(t)
            t = m?.value ?: t
        }
        if (!t.startsWith("http://", true) && !t.startsWith("https://", true)) {
            t = "https://$t"
        }
        return t.takeIf { isAllowed(it) }
    }

    /** Extract the first URL from arbitrary shared text, if any. */
    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = Regex("""https?://[^\s"'<>]+""").find(text) ?: return null
        return normalize(m.value)
    }
}
