package com.hyypucs.y2downloader.core

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Shared HTTP plumbing for extraction probes and the HLS engine. */
object Http {
    const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    // Plain mobile Chrome UA (no "wv" WebView token): some video
    // sites refuse to serve their player to a detectable WebView.
    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** A GET request carrying the page context a player CDN expects. */
    fun request(url: String, info: StreamInfo? = null, referer: String? = null): Request {
        val b = Request.Builder().url(url)
            .header("User-Agent", info?.userAgent ?: BROWSER_UA)
        val ref = info?.referer ?: referer
        if (!ref.isNullOrEmpty()) b.header("Referer", ref)
        if (info != null && info.cookie.isNotEmpty()) b.header("Cookie", info.cookie)
        return b.build()
    }
}
