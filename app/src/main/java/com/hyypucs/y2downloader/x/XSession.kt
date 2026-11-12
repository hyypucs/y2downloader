package com.hyypucs.y2downloader.x

import android.webkit.CookieManager

/**
 * The X login session, held by the WebView's cookie store: the user
 * logs in on x.com inside the app (see XLoginScreen), and the
 * session cookies (auth_token + ct0) persist with the WebView
 * profile across app restarts. This object only reads/expires them —
 * credentials never touch app-private storage of their own.
 */
object XSession {

    data class Credentials(
        val authToken: String,
        val csrfToken: String,
        /** The full Cookie header for x.com, auth_token/ct0 included. */
        val cookieHeader: String,
    )

    /** The current session, or null when not logged in. */
    fun credentials(): Credentials? {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
        val raw = cm.getCookie("https://x.com")
            ?: cm.getCookie("https://twitter.com")
            ?: return null
        val pairs = raw.split(';')
            .map { it.trim() }
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
            }
            .toMap()
        val auth = pairs["auth_token"].orEmpty()
        val ct0 = pairs["ct0"].orEmpty()
        if (auth.isEmpty() || ct0.isEmpty()) return null
        return Credentials(authToken = auth, csrfToken = ct0, cookieHeader = raw)
    }

    fun isLoggedIn(): Boolean = credentials() != null

    /**
     * Log out of X only: expire the known X session cookies on the X
     * domains. Other sites' cookies (the video pages the extractor
     * signs into) are left alone — the previous global
     * removeSessionCookies(null) wiped those sessions too.
     */
    fun logout() {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val names = listOf(
            "auth_token", "ct0", "twid", "_twitter_sess", "kdt", "att",
            "guest_id", "personalization_id", "lang", "fm", "gt", "dnt",
            "remember_checked_on", "auth_token_secure",
        )
        val hosts = listOf(
            "https://x.com", "https://twitter.com", "https://mobile.twitter.com",
            "https://api.x.com",
        )
        for (host in hosts) {
            for (name in names) {
                cm.setCookie(
                    host,
                    "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/",
                )
                cm.setCookie(
                    host,
                    "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Domain=.x.com",
                )
                cm.setCookie(
                    host,
                    "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Domain=.twitter.com",
                )
            }
        }
        cm.flush()
    }
}
