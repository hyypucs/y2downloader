package com.hyypucs.y2downloader.extract

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.hyypucs.y2downloader.core.Http
import com.hyypucs.y2downloader.core.StreamInfo
import com.hyypucs.y2downloader.core.Titles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

class ExtractException(message: String) : Exception(message)

/**
 * Locates the playable stream behind a page URL, in three stages of
 * increasing cost (the same pipeline the web service uses):
 *
 *  1. Static: fetch the HTML with plain HTTP; a direct manifest link
 *     or an absolute stream URL in the markup wins immediately.
 *  2. WebView: load the page (or its embed iframe directly when the
 *     markup exposed one) in a real WebView and sniff the network for
 *     .m3u8/.mpd requests — the page's own JavaScript performs any
 *     session handshake, so no per-site chain code is needed, and
 *     iframes are captured at the network level regardless of origin.
 *  3. Interaction: while sniffing, periodically click likely play
 *     controls (many players only fetch the stream after a click,
 *     behind an ad gate). The WebView is visible in the UI, so the
 *     user can also tap the player manually as a final fallback.
 */
class Extractor(private val webViewProvider: () -> WebView?) {

    private val manifestPath = Regex("""\.(m3u8|mpd)$""", RegexOption.IGNORE_CASE)
    private val streamInText =
        Regex("""https?:[\\/]+[^"'<>\s]+?\.(?:m3u8|mpd)(?:\?[^"'<>\s]*)?""", RegexOption.IGNORE_CASE)
    private val iframeRe =
        Regex("""<iframe[^>]+?(?:data-src|src)\s*=\s*"(https?://[^"]+)"""", RegexOption.IGNORE_CASE)

    suspend fun extract(pageUrl: String, onPhase: (String) -> Unit): StreamInfo {
        // ---- Stage 1: static probe ----
        onPhase("페이지 확인 중…")
        var fallbackTitle = ""
        var embedUrl: String? = null
        try {
            val (finalUrl, html) = withContext(Dispatchers.IO) { fetchPage(pageUrl) }
            fallbackTitle = Titles.cleanTitle(pageTitle(html))
            if (isManifest(finalUrl)) {
                return StreamInfo(finalUrl, fallbackTitle, pageUrl, "", Http.BROWSER_UA, finalUrl.endsWith(".mpd", true), "direct")
            }
            streamInText.find(html)?.let { m ->
                val u = m.value.replace("\\/", "/")
                return StreamInfo(u, fallbackTitle, finalUrl, "", Http.BROWSER_UA, u.contains(".mpd", true), "static")
            }
            embedUrl = iframeRe.findAll(html).map { it.groupValues[1] }
                .firstOrNull { u ->
                    listOf("embed", "player", "video", "play").any { u.contains(it, true) }
                } ?: iframeRe.find(html)?.groupValues?.get(1)
            Titles.pickFromHeadings(headingsIn(html)).takeIf { it.isNotEmpty() }
                ?.let { fallbackTitle = it }
        } catch (e: ExtractException) {
            throw e
        } catch (e: Exception) {
            // Static probe is best-effort; the WebView stage decides.
        }

        // ---- Stages 2+3: WebView sniff + auto-click ----
        // The UI attaches its WebView when the extraction phase shows
        // the panel; wait a few seconds for it to appear.
        var webView = webViewProvider()
        var waited = 0
        while (webView == null && waited < 5_000) {
            delay(150)
            waited += 150
            webView = webViewProvider()
        }
        webView ?: throw ExtractException("브라우저를 준비하지 못했습니다. 다시 시도해 주세요.")
        onPhase("페이지 여는 중…")
        return captureInWebView(webView, embedUrl ?: pageUrl, pageUrl, fallbackTitle, onPhase)
    }

    private fun fetchPage(url: String): Pair<String, String> {
        Http.client.newCall(Http.request(url)).execute().use { resp ->
            if (!resp.isSuccessful) throw ExtractException("페이지를 열 수 없습니다 (HTTP ${resp.code})")
            val body = resp.body?.string() ?: ""
            return resp.request.url.toString() to body
        }
    }

    private fun isManifest(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#')
        return manifestPath.containsMatchIn(path)
    }

    private fun pageTitle(html: String): String {
        Regex("""property="og:title"\s+content="([^"]+)"""").find(html)
            ?.let { return it.groupValues[1] }
        return Regex("""<title>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.replace(Regex("""\s+"""), " ")?.trim() ?: ""
    }

    private fun headingsIn(html: String): List<String> =
        Regex("""<h[12][^>]*>(.*?)</h[12]>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .findAll(html)
            .map { it.groupValues[1].replace(Regex("""<[^>]+>"""), "").trim() }
            .toList()

    // ---------------- WebView capture ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun captureInWebView(
        webView: WebView,
        startUrl: String,
        pageUrl: String,
        fallbackTitle: String,
        onPhase: (String) -> Unit,
    ): StreamInfo = withContext(Dispatchers.Main) {
        val captured = AtomicReference<String?>(null)
        val pageLoaded = AtomicReference(false)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            loadsImagesAutomatically = true
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase()
                // Only web pages may navigate; intent:/file:/market: are dropped.
                return scheme != "http" && scheme != "https"
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
                val url = request.url.toString()
                val path = url.substringBefore('?').substringBefore('#')
                if (manifestPath.containsMatchIn(path) && !isAdUrl(url)) {
                    if (captured.get() == null) captured.set(url)
                }
                return null
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageLoaded.set(true)
            }
        }
        webView.loadUrl(startUrl)

        val hookJs = """
            (function(){ if (window.__y2hook) return; window.__y2hook = 1; window.__y2cap = [];
              var push = function(u){ try { if (u && /\.(m3u8|mpd)(\?|$)/i.test(u)) window.__y2cap.push(u); } catch(e){} };
              var of = window.fetch; if (of) window.fetch = function(){ push(arguments[0] && arguments[0].url ? arguments[0].url : arguments[0]); return of.apply(this, arguments); };
              var oo = XMLHttpRequest.prototype.open; XMLHttpRequest.prototype.open = function(m, u){ push(u); return oo.apply(this, arguments); };
            })();
        """.trimIndent()
        val clickJs = """
            (function(){ var sels = ['.playstart', '.vjs-big-play-button', '.jw-display-icon-container',
              '.play-button', '.btn-play', '[class*="play-btn"]', 'button[aria-label*="play" i]'];
              for (var i = 0; i < sels.length; i++) { var el = document.querySelector(sels[i]);
                if (el) { el.click(); return 'clicked'; } }
              var v = document.querySelector('video'); if (v && v.paused) { v.play(); return 'video'; }
              return ''; })();
        """.trimIndent()
        val probeJs = """
            JSON.stringify({ cap: window.__y2cap || [],
              cfg: (window.TVP_CONFIG && window.TVP_CONFIG.src) || '',
              title: document.title || '',
              heads: Array.from(document.querySelectorAll('h1, h2')).map(function(e){ return e.innerText || ''; }).slice(0, 12) })
        """.trimIndent()

        try {
            val found = withTimeoutOrNull(60_000) {
                var polls = 0
                var stream: String? = null
                var title = fallbackTitle
                while (stream == null) {
                    delay(800)
                    polls++
                    captured.get()?.let { stream = it }
                    if (stream == null) {
                        webView.eval(hookJs)
                        val raw = webView.eval(probeJs)
                        if (raw != null) {
                            val obj = runCatching { JSONObject(raw) }.getOrNull()
                            if (obj != null) {
                                val cap = obj.optJSONArray("cap")
                                if (cap != null && cap.length() > 0) {
                                    stream = cap.optString(0).takeIf { it.isNotEmpty() && !isAdUrl(it) }
                                }
                                if (stream == null) {
                                    val cfg = obj.optString("cfg")
                                    if (cfg.isNotEmpty() && !isAdUrl(cfg)) stream = cfg
                                }
                                val heads = obj.optJSONArray("heads")
                                if (heads != null && title.isEmpty()) {
                                    val list = (0 until heads.length()).map { heads.optString(it) }
                                    Titles.pickFromHeadings(list).takeIf { it.isNotEmpty() }
                                        ?.let { title = it }
                                }
                                if (title.isEmpty()) {
                                    Titles.cleanTitle(obj.optString("title")).takeIf { it.isNotEmpty() }
                                        ?.let { title = it }
                                }
                            }
                        }
                    }
                    if (stream == null && polls % 3 == 0) {
                        onPhase("재생 버튼을 눌러 동영상 찾는 중… (안 되면 화면에서 직접 눌러주세요)")
                        webView.eval(clickJs)
                    } else if (stream == null && pageLoaded.get()) {
                        onPhase("동영상 찾는 중…")
                    }
                }
                stream!! to title
            } ?: throw ExtractException(
                "페이지에서 동영상을 찾지 못했습니다. 사이트 구조가 다르거나 로그인이 필요한 페이지일 수 있습니다.",
            )

            val streamUrl = found.first
            val cookie = runCatching {
                CookieManager.getInstance().getCookie(streamUrl) ?: ""
            }.getOrDefault("")
            StreamInfo(
                streamUrl = streamUrl,
                title = found.second,
                referer = webView.url ?: pageUrl,
                cookie = cookie,
                userAgent = webView.settings.userAgentString ?: Http.BROWSER_UA,
                isDash = streamUrl.substringBefore('?').endsWith(".mpd", true),
                via = "webview",
            )
        } finally {
            runCatching { webView.stopLoading() }
            runCatching { webView.loadUrl("about:blank") }
        }
    }

    private fun isAdUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("preroll") || u.contains("/ads/") || u.contains("adserver") ||
            u.contains("doubleclick") || u.contains("googlesyndication")
    }

    /** evaluateJavascript as a suspend call; returns the decoded string value. */
    private suspend fun WebView.eval(js: String): String? =
        suspendCancellableCoroutine { cont ->
            // Without this, canceling the coroutine while a JS call is
            // in flight leaves the continuation un-resumed forever.
            cont.invokeOnCancellation { /* WebView drops the callback */ }
            runCatching {
                evaluateJavascript(js) { raw ->
                    if (!cont.isActive) return@evaluateJavascript
                    if (raw == null || raw == "null") {
                        cont.resume(null)
                    } else {
                        val decoded = runCatching {
                            JSONTokener(raw).nextValue() as? String
                        }.getOrNull()
                        cont.resume(decoded ?: raw)
                    }
                }
            }.onFailure {
                if (cont.isActive) cont.resume(null)
            }
        }
}
