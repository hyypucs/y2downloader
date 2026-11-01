package com.hyypucs.y2downloader.core

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UploadDataProviders
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Chrome's own network stack (Cronet, embedded in the app), for
 * hosts that refuse every other client. Some video CDNs sit behind
 * a TLS-fingerprint gate that only lets Chrome-family fingerprints
 * through — verified live: OkHttp, WebView and plain HTTP clients
 * get connection resets, while Chrome (desktop and Android) passes.
 * A request made here is indistinguishable from Chrome's at the TLS
 * layer.
 *
 * The provider is embedded (org.chromium.net:cronet-embedded), not
 * Play services: the Play services variant silently stayed
 * unavailable on devices without an installable provider, which
 * dropped every gated host back to the resetting plain client.
 *
 * Still degrades gracefully: if the embedded engine fails to build,
 * [available] stays false and callers keep using the plain HTTP
 * client, exactly as before.
 */
object CronetHttp {

    class HttpStatusException(val status: Int) : Exception("HTTP $status")

    /** A completed response: status, headers and body together. */
    class Response(
        val status: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        /** Every value sent for [name], matched case-insensitively. */
        fun headerValues(name: String): List<String> =
            headers.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value ?: emptyList()

        /**
         * Cookie name=value pairs from all Set-Cookie headers,
         * attributes stripped — ready to send back as a Cookie
         * header so a handshake's session survives to the next
         * request in the chain.
         */
        fun cookies(): String = headerValues("Set-Cookie")
            .map { it.substringBefore(';').trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
    }

    @Volatile
    private var engine: CronetEngine? = null

    @Volatile
    private var failed = false

    private val executor = Executors.newCachedThreadPool()

    /** Idempotent. Safe to call from any component's startup. */
    fun init(context: Context) {
        if (engine != null || failed) return
        synchronized(this) {
            if (engine != null || failed) return
            engine = runCatching {
                CronetEngine.Builder(context.applicationContext)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .enableBrotli(true)
                    .build()
            }.getOrElse {
                failed = true
                null
            }
        }
    }

    fun available(): Boolean = engine != null

    /** The headers a stream request needs, mirroring Http.request. */
    fun headers(info: StreamInfo): Map<String, String> = buildMap {
        put("User-Agent", info.userAgent)
        if (info.referer.isNotEmpty()) put("Referer", info.referer)
        if (info.cookie.isNotEmpty()) put("Cookie", info.cookie)
    }

    /**
     * GET [url] and return the body bytes. Throws [HttpStatusException]
     * on a non-2xx status and the transport exception on failure, so
     * callers can treat it like the OkHttp path.
     */
    suspend fun get(url: String, headers: Map<String, String>): ByteArray {
        val resp = execute("GET", url, headers, null)
        if (resp.status !in 200..299) throw HttpStatusException(resp.status)
        return resp.body
    }

    /** Convenience: the body decoded as UTF-8 text. */
    suspend fun getString(url: String, headers: Map<String, String>): String =
        get(url, headers).toString(Charsets.UTF_8)

    /**
     * POST [body] to [url] and return the whole response — status,
     * headers (Set-Cookie included) and body. Unlike [get], a non-2xx
     * status is data, not an exception: a session handshake needs to
     * inspect what the server actually answered. Transport failures
     * still throw.
     */
    suspend fun post(url: String, body: ByteArray, headers: Map<String, String>): Response =
        execute("POST", url, headers, body)

    private suspend fun execute(
        method: String,
        url: String,
        headers: Map<String, String>,
        uploadBody: ByteArray?,
    ): Response {
        val eng = engine ?: throw IllegalStateException("Cronet not available")
        return suspendCancellableCoroutine { cont ->
            val out = ByteArrayOutputStream()
            val callback = object : UrlRequest.Callback() {
                override fun onRedirectReceived(
                    request: UrlRequest,
                    info: UrlResponseInfo,
                    newLocationUrl: String,
                ) {
                    request.followRedirect()
                }

                override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                    request.read(ByteBuffer.allocateDirect(32 * 1024))
                }

                override fun onReadCompleted(
                    request: UrlRequest,
                    info: UrlResponseInfo,
                    byteBuffer: ByteBuffer,
                ) {
                    byteBuffer.flip()
                    val chunk = ByteArray(byteBuffer.remaining())
                    byteBuffer.get(chunk)
                    out.write(chunk)
                    byteBuffer.clear()
                    request.read(byteBuffer)
                }

                override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                    if (cont.isActive) {
                        cont.resume(
                            Response(info.httpStatusCode, info.allHeaders, out.toByteArray()),
                        )
                    }
                }

                override fun onFailed(
                    request: UrlRequest,
                    info: UrlResponseInfo?,
                    error: CronetException,
                ) {
                    if (cont.isActive) cont.resumeWithException(error)
                }

                override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                    if (cont.isActive) {
                        cont.resumeWithException(CancellationException("cronet canceled"))
                    }
                }
            }
            val builder = eng.newUrlRequestBuilder(url, callback, executor)
                .setHttpMethod(method)
                .apply { headers.forEach { (k, v) -> addHeader(k, v) } }
            if (uploadBody != null) {
                builder.setUploadDataProvider(UploadDataProviders.create(uploadBody), executor)
            }
            val request = builder.build()
            cont.invokeOnCancellation { runCatching { request.cancel() } }
            request.start()
        }
    }
}
