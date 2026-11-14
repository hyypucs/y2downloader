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
            """169\.254\.\d{1,3}\.\d{1,3}|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d{1,3}\.\d{1,3}|""" +
            """f[cd][0-9a-f]{2}:[0-9a-f:]*|fe[89ab][0-9a-f]:[0-9a-f:]*)$""",
        RegexOption.IGNORE_CASE,
    )

    /** True when [url] may be loaded/fetched by this app. */
    fun isAllowed(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        // Credentials in the authority are a parser-confusion risk
        // (which host does the loader really talk to?) and no page
        // this app opens needs them.
        if (uri.rawUserInfo != null) return false
        val host = uri.host ?: return false
        if (privateHostRegex.matches(host)) return false
        if (isNonStandardIpLiteral(host)) return false
        return true
    }

    /**
     * Hosts written as numbers but not as a canonical dotted-quad
     * IPv4 — 127.1, 2130706433, 0x7f000001, 0177.0.0.1 (leading-zero
     * octets) — are still parsed as IP addresses by
     * inet_aton/getaddrinfo even though they slip past
     * [privateHostRegex]; no real site uses them, so refuse them
     * outright. IPv6 literals get the same treatment for the forms a
     * regex cannot spell: the unspecified address, the expanded
     * loopback, and IPv4-mapped forms (judged by the embedded IPv4).
     */
    private fun isNonStandardIpLiteral(host: String): Boolean {
        val h = host.removeSurrounding("[", "]").substringBefore('%').lowercase()
        if (h.contains(':')) {
            if (h == "::" || h == "0:0:0:0:0:0:0:1") return true
            val mapped = h.removePrefix("::ffff:")
            if (mapped != h) return privateHostRegex.matches(mapped)
            return false
        }
        if (h.startsWith("0x")) return true
        val numericOnly = h.isNotEmpty() && h.all { it.isDigit() || it == '.' }
        if (numericOnly) {
            if (!Regex("""\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}""").matches(h)) return true
            if (h.split('.').any { it.length > 1 && it.startsWith('0') }) return true
        }
        return false
    }

    /**
     * Blocking DNS check: true when [host] resolves to any private,
     * loopback or link-local address — and true when resolution
     * fails (deny on doubt, matching the red-team posture). A public
     * DNS name pointing at 127.0.0.1 passes the regex above, so this
     * is the second stage. It does network I/O: never call it on the
     * main thread (callers wrap it in Dispatchers.IO).
     */
    fun resolvesToPrivate(host: String): Boolean = try {
        java.net.InetAddress.getAllByName(host).any { isPrivateAddress(it) }
    } catch (e: Exception) {
        true
    }

    /**
     * True for a private, loopback, link-local, unspecified or
     * reserved address. Used on resolved hosts and on the address an
     * HTTP connection actually reached (see [Http.client]), which
     * also covers redirects and DNS answers that change between the
     * check and the fetch.
     */
    fun isPrivateAddress(addr: java.net.InetAddress): Boolean =
        addr.isSiteLocalAddress || addr.isLoopbackAddress ||
            addr.isLinkLocalAddress || addr.isAnyLocalAddress ||
            isReservedRange(addr.address)

    private fun isPrivateV4(b: ByteArray, off: Int): Boolean {
        val a = b[off].toInt() and 0xFF
        val c = b[off + 1].toInt() and 0xFF
        return a == 10 || a == 127 || a == 0 ||
            (a == 172 && c in 16..31) ||
            (a == 192 && c == 168) ||
            (a == 169 && c == 254) ||
            (a == 100 && c in 64..127)
    }

    /**
     * Ranges the InetAddress site-local flags do not cover: CGNAT
     * 100.64.0.0/10 and 0.0.0.0/8 on the IPv4 side, ULA fc00::/7, and
     * IPv4-mapped IPv6 addresses (judged by the embedded IPv4 bytes).
     */
    private fun isReservedRange(bytes: ByteArray): Boolean = when (bytes.size) {
        4 -> isPrivateV4(bytes, 0)
        16 -> (bytes[0].toInt() and 0xFE) == 0xFC ||
            ((0..9).all { bytes[it] == 0.toByte() } &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF &&
                isPrivateV4(bytes, 12))
        else -> false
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
