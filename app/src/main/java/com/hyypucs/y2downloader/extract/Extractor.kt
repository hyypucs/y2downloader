package com.hyypucs.y2downloader.extract

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.hyypucs.y2downloader.core.CronetHttp
import com.hyypucs.y2downloader.core.Http
import com.hyypucs.y2downloader.core.StreamInfo
import com.hyypucs.y2downloader.core.Titles
import com.hyypucs.y2downloader.core.UrlPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

open class ExtractException(message: String) : Exception(message)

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

    /**
     * Step-by-step outcome of the session chain, kept only so a total
     * extraction failure can say exactly where the chain broke (which
     * client, which HTTP status). Reset per [extract] call and
     * dropped again on success.
     */
    private val chainTrace = StringBuilder()

    private fun traceStep(step: String) {
        if (chainTrace.isNotEmpty()) chainTrace.append(" · ")
        chainTrace.append(step)
    }

    suspend fun extract(pageUrl: String, onPhase: (String) -> Unit): StreamInfo {
        chainTrace.clear()
        try {
            // Second policy stage for the page URL: normalize() only
            // checked syntax; a public DNS name can still resolve to
            // a private address, so check resolution off the main
            // thread before any fetching happens. Re-run the full
            // policy here as well: a URL whose host cannot even be
            // parsed must not slip past the DNS stage.
            if (!UrlPolicy.isAllowed(pageUrl)) {
                throw ExtractException("내부 네트워크 주소는 열 수 없습니다.")
            }
            val pageHost = runCatching { java.net.URI(pageUrl).host }.getOrNull()
            if (pageHost == null ||
                withContext(Dispatchers.IO) { UrlPolicy.resolvesToPrivate(pageHost) }
            ) {
                throw ExtractException("내부 네트워크 주소는 열 수 없습니다.")
            }
            return extractStages(pageUrl, onPhase).also { validateStreamUrl(it.streamUrl) }
        } catch (e: ExtractException) {
            val trace = chainTrace.toString()
            if (trace.isEmpty() || e.message?.contains(trace) == true) throw e
            throw ExtractException("${e.message}\n[세션 체인 진단] $trace")
        }
    }

    /**
     * Final gate for every captured stream URL (static markup, session
     * chain, WebView sniff): it must pass the same URL policy as user
     * input, and its host must not resolve into a private network —
     * otherwise a malicious page could point the downloader at
     * internal addresses (SSRF) through the injected hooks.
     */
    private suspend fun validateStreamUrl(streamUrl: String) {
        val host = runCatching { java.net.URI(streamUrl).host }.getOrNull()
        if (!UrlPolicy.isAllowed(streamUrl) ||
            host == null ||
            withContext(Dispatchers.IO) { UrlPolicy.resolvesToPrivate(host) }
        ) {
            throw ExtractException("허용되지 않는 스트림 주소입니다 (내부 네트워크 주소는 받을 수 없습니다).")
        }
    }

    private suspend fun extractStages(pageUrl: String, onPhase: (String) -> Unit): StreamInfo {
        // ---- Stage 1: static probe ----
        onPhase("페이지 확인 중…")
        var fallbackTitle = ""
        var embedUrl: String? = null
        var priorityPlayerUrl: String? = null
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
            // Sites that gate the player behind a session handshake
            // (data-session1 in the markup): run the handshake directly,
            // the same chain the web service uses. Best-effort — any
            // failure falls through to the WebView stages. When only
            // the player-page fetch fails (some player hosts reset
            // plain HTTP clients), the signed player URL still tells
            // the WebView stage which host is the session player, so
            // it is never promoted out of its iframe there.
            val chain = withContext(Dispatchers.IO) { bunnySessionChain(html, pageUrl) }
            chain.first?.let { return it.copy(title = fallbackTitle) }
            priorityPlayerUrl = chain.second
        } catch (e: ExtractException) {
            throw e
        } catch (e: CancellationException) {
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
        return captureInWebView(
            webView, embedUrl ?: pageUrl, pageUrl, fallbackTitle, onPhase, priorityPlayerUrl,
        )
    }

    /**
     * Session-gated player chain (bunny-frame style): the markup
     * carries a data-session1 JSON blob; POSTing it to the site's
     * session endpoint returns a signed player URL whose page holds
     * window.TVP_CONFIG with the real playlist address — which may be
     * disguised under a non-playlist extension, so it is read from the
     * config, never matched by extension. Returns (info, null) on
     * success, (null, signedPlayerUrl) when the session worked but the
     * player page itself could not be fetched over plain HTTP, and
     * (null, null) when the page does not use this pattern.
     */
    private suspend fun bunnySessionChain(html: String, pageUrl: String): Pair<StreamInfo?, String?> {
        val m = Regex("""data-session1="([^"]+)"""").find(html) ?: return null to null
        val sessionJson = m.groupValues[1].replace("&quot;", "\"")
        runCatching { JSONObject(sessionJson) }.getOrNull() ?: return null to null
        val uri = runCatching { java.net.URI(pageUrl) }.getOrNull() ?: return null to null
        val origin = "${uri.scheme}://${uri.host}" +
            (if (uri.port > 0) ":${uri.port}" else "")

        // The whole chain — session POST, player GET, and later the
        // stream itself — runs on one stack with cookies carried
        // across, exactly like the web service's single impersonated
        // session. Cronet goes first because the player host resets
        // plain HTTP clients (non-Chrome TLS) on sight; the plain
        // client is only the fallback for when Cronet is unavailable.
        // Every step leaves a trace note so a total failure can be
        // reported with its breaking point (see extract()).
        var data: JSONObject? = null
        var sessionCookie = ""
        if (CronetHttp.available()) {
            try {
                val r = CronetHttp.post(
                    origin + "/api/create_session.php",
                    sessionJson.toByteArray(Charsets.UTF_8),
                    mapOf(
                        "User-Agent" to Http.BROWSER_UA,
                        "Referer" to pageUrl,
                        "Content-Type" to "application/json; charset=utf-8",
                    ),
                )
                traceStep("POST cronet ${r.status}")
                if (r.status in 200..299) {
                    data = runCatching {
                        JSONObject(r.body.toString(Charsets.UTF_8))
                    }.getOrNull()
                    if (data != null) sessionCookie = r.cookies()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                traceStep("POST cronet 실패(${e.javaClass.simpleName})")
            }
        }
        if (data == null) {
            val post = okhttp3.Request.Builder()
                .url(origin + "/api/create_session.php")
                .header("User-Agent", Http.BROWSER_UA)
                .header("Referer", pageUrl)
                .post(sessionJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            data = try {
                Http.client.newCall(post).execute().use { r ->
                    traceStep("POST okhttp ${r.code}")
                    // OkHttp's client has no cookie jar here, so any
                    // Set-Cookie on this response is dropped — one more
                    // reason this path is only the fallback.
                    if (!r.isSuccessful) null
                    else runCatching { JSONObject(r.body?.string() ?: "") }.getOrNull()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                traceStep("POST okhttp 실패(${e.javaClass.simpleName})")
                null
            }
        }
        val resp = data ?: return null to null
        if (!resp.optBoolean("success")) {
            traceStep("세션 거부(success=false)")
            return null to null
        }
        val rawPlayer = resp.optString("player_url").takeIf { it.isNotEmpty() } ?: return null to null
        val playerUrl = when {
            rawPlayer.startsWith("http") -> rawPlayer
            rawPlayer.startsWith("/") -> origin + rawPlayer
            else -> "$origin/$rawPlayer"
        }
        val sep = if (playerUrl.contains('?')) "&" else "?"
        val signed = playerUrl + sep + "t=" + resp.optString("t") + "&sig=" + resp.optString("sig")
        val pUri = runCatching { java.net.URI(playerUrl) }.getOrNull()
        val playerOrigin = if (pUri?.host != null) {
            "${pUri.scheme}://${pUri.host}" + (if (pUri.port > 0) ":${pUri.port}" else "")
        } else {
            origin
        }
        // The player page is fetched with the page origin as Referer
        // and the session cookie attached, like the web service's
        // session does. If both stacks fail, return the signed URL:
        // the WebView stage uses its host to protect the embedded
        // player (sessionHost).
        var playerHtml: String? = null
        if (CronetHttp.available()) {
            playerHtml = try {
                val text = CronetHttp.getString(
                    signed,
                    buildMap {
                        put("User-Agent", Http.BROWSER_UA)
                        put("Referer", "$origin/")
                        if (sessionCookie.isNotEmpty()) put("Cookie", sessionCookie)
                    },
                )
                traceStep("플레이어 cronet OK")
                text
            } catch (e: CronetHttp.HttpStatusException) {
                traceStep("플레이어 cronet HTTP ${e.status}")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                traceStep("플레이어 cronet 실패(${e.javaClass.simpleName})")
                null
            }
        }
        if (playerHtml == null) {
            for (attempt in 1..2) {
                playerHtml = runCatching {
                    val req = Http.request(signed, referer = "$origin/").newBuilder()
                        .apply {
                            if (sessionCookie.isNotEmpty()) {
                                header("Cookie", sessionCookie)
                            }
                        }
                        .build()
                    Http.client.newCall(req)
                        .execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
                }.getOrNull()
                if (playerHtml != null) {
                    traceStep("플레이어 okhttp OK")
                    break
                }
            }
            if (playerHtml == null) traceStep("플레이어 okhttp 실패")
        }
        playerHtml ?: return null to signed
        val cfgM = Regex(
            """window\.TVP_CONFIG\s*=\s*(\{.*?\});</script>""",
            RegexOption.DOT_MATCHES_ALL,
        ).find(playerHtml) ?: run {
            traceStep("TVP_CONFIG 없음")
            return null to signed
        }
        val cfg = runCatching { JSONObject(cfgM.groupValues[1]) }.getOrNull() ?: return null to signed
        val src = cfg.optString("src")
        if (src.isEmpty()) return null to signed
        traceStep("TVP_CONFIG 확보")
        // TrafficGuard v3 requires a valid 8-24 char alphanumeric `sid` on c.html/keys
        val finalSrc = if (src.contains("/c.html") && !src.contains("sid=")) {
            val sid = (System.currentTimeMillis().toString(36) +
                java.util.UUID.randomUUID().toString().replace("-", "")).take(20)
            src + (if (src.contains('?')) "&" else "?") + "sid=" + sid
        } else {
            src
        }
        // The stream is fetched with the player origin as Referer
        // (the web service does the same): the playlist CDN checks
        // it against the player, not against the page.
        return StreamInfo(
            finalSrc, "", "$playerOrigin/", sessionCookie, Http.BROWSER_UA,
            finalSrc.substringBefore('?').endsWith(".mpd", true), "session",
        ) to null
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

    /** scheme://host[:port] of [url], or null when not a web URL. */
    private fun originOf(url: String): String? = runCatching {
        java.net.URI(url).let { u ->
            val scheme = u.scheme?.lowercase()
            val host = u.host?.lowercase()
            if (scheme == null || host == null) {
                null
            } else {
                // WebViewCompat matches origins in canonical form:
                // lowercase, and no explicit default port.
                val hostPart = if (host.contains(':')) "[$host]" else host
                val port = u.port
                val isDefaultPort = (scheme == "http" && port == 80) ||
                    (scheme == "https" && port == 443)
                "$scheme://$hostPart" +
                    (if (port > 0 && !isDefaultPort) ":$port" else "")
            }
        }
    }.getOrNull()

    // ---------------- WebView capture ----------------

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun captureInWebView(
        webView: WebView,
        startUrl: String,
        pageUrl: String,
        fallbackTitle: String,
        onPhase: (String) -> Unit,
        priorityUrl: String? = null,
    ): StreamInfo = withContext(Dispatchers.Main) {
        val captured = AtomicReference<String?>(null)
        val pageLoaded = AtomicReference(false)
        val mainFrameError = AtomicReference<String?>(null)
        val lastNavUrl = AtomicReference<String?>(null)
        val navCount = AtomicInteger(0)
        // Host of the session-chain player (when the static stage found
        // one). That player only works embedded in its page: opened as
        // a top page it bounces (error page, then a reload loop), so
        // the promotion step below must never lift it out of its
        // iframe — the document-start hook reads its config in-frame.
        val sessionHost = priorityUrl?.let {
            runCatching { java.net.URI(it).host }.getOrNull()
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            loadsImagesAutomatically = true
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = true
            // Present as plain mobile Chrome, not as a WebView: some
            // players refuse to serve a detectable WebView at all.
            userAgentString = Http.MOBILE_UA
        }
        // Players embedded from another origin (iframe) often need
        // their own cookies before they will hand out the stream.
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        val frameHookJs = """
            (function(){ if (window.__y2ds) return; window.__y2ds = 1;
              var send = function(kind, u){ try { if (u && window.y2post) window.y2post.postMessage(kind + u); } catch(e){} };
              var push = function(u){ try { if (u && /\.(m3u8|mpd)(\?|#|$)/i.test(u)) send('PL:', u); } catch(e){} };
              var of = window.fetch; if (of) window.fetch = function(){ var a = arguments[0]; push(a && a.url ? a.url : a); return of.apply(this, arguments); };
              var oo = XMLHttpRequest.prototype.open; XMLHttpRequest.prototype.open = function(m, u){ push(u); return oo.apply(this, arguments); };
              var n = 0;
              var iv = setInterval(function(){ n++;
                try {
                  if (window.TVP_CONFIG && window.TVP_CONFIG.src) { send('CFG:', window.TVP_CONFIG.src); clearInterval(iv); return; }
                  var v = document.querySelector('video');
                  if (v && v.currentSrc && /^https?:/i.test(v.currentSrc)) send('VID:', v.currentSrc);
                } catch(e){}
                if (n > 120) clearInterval(iv);
              }, 500);
            })();
        """.trimIndent()
        // Hooks that run inside EVERY frame, including cross-origin
        // player iframes whose DOM the top page cannot read. The script
        // reports playlist fetches and player config (TVP_CONFIG) back
        // through a WebMessageListener — no JavaScript bridge is ever
        // exposed to page code beyond this one-way postMessage port.
        val injected = AtomicReference<String?>(null)
        val injectedVid = AtomicReference<String?>(null)
        // Only the page's own origins may post captured URLs and
        // receive the frame hook — setOf("*") let any ad iframe inject
        // an arbitrary "stream" URL (including private-network ones).
        val allowedOrigins = listOfNotNull(originOf(startUrl), originOf(pageUrl)).toSet()
        var scriptHandler: ScriptHandler? = null
        if (allowedOrigins.isNotEmpty() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
        ) {
            runCatching {
                WebViewCompat.addWebMessageListener(webView, "y2post", allowedOrigins) { _, message, _, _, _ ->
                    val data = message.data ?: return@addWebMessageListener
                    val url = data.substringAfter(':', "")
                    if (!url.startsWith("http") || isAdUrl(url) || !UrlPolicy.isAllowed(url)) {
                        return@addWebMessageListener
                    }
                    // A <video> src can be an ad or a placeholder, so it
                    // is only a last-resort candidate (see poll loop);
                    // config / playlist reports win immediately.
                    if (data.startsWith("VID:")) {
                        if (injectedVid.get() == null) injectedVid.set(url)
                    } else if (injected.get() == null) {
                        injected.set(url)
                    }
                }
            }
        }
        if (allowedOrigins.isNotEmpty() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        ) {
            scriptHandler = runCatching {
                WebViewCompat.addDocumentStartJavaScript(webView, frameHookJs, allowedOrigins)
            }.getOrNull()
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
                if (manifestPath.containsMatchIn(path) && !isAdUrl(url) && UrlPolicy.isAllowed(url)) {
                    if (captured.get() == null) captured.set(url)
                }
                return null
            }

            override fun onPageStarted(
                view: WebView,
                url: String,
                favicon: android.graphics.Bitmap?,
            ) {
                if (url == lastNavUrl.get()) {
                    navCount.incrementAndGet()
                } else {
                    lastNavUrl.set(url)
                    navCount.set(1)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageLoaded.set(true)
                mainFrameError.set(null)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    mainFrameError.compareAndSet(
                        null, error.description?.toString() ?: "load error",
                    )
                }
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
              vid: (function(){ var v = document.querySelector('video'); return v ? (v.currentSrc || v.src || '') : ''; })(),
              ifr: Array.from(document.querySelectorAll('iframe')).map(function(f){ return f.src || f.getAttribute('data-src') || ''; }).slice(0, 8),
              title: document.title || '',
              heads: Array.from(document.querySelectorAll('h1, h2')).map(function(e){ return e.innerText || ''; }).slice(0, 12) })
        """.trimIndent()

        try {
            val found = withTimeoutOrNull(60_000) {
                var polls = 0
                var errorPolls = 0
                var stream: String? = null
                var title = fallbackTitle
                var topLoaded = false
                while (stream == null) {
                    delay(800)
                    polls++
                    captured.get()?.let { stream = it }
                    if (stream == null) injected.get()?.let { stream = it }
                    if (stream == null && polls >= 10) injectedVid.get()?.let { stream = it }
                    if (stream == null) {
                        if (navCount.get() >= 8) {
                            // The same page keeps restarting its load:
                            // it is bouncing us (anti-embed checks,
                            // challenge loops). Polling will not fix it.
                            throw ExtractException(
                                "페이지가 계속 새로고침되어 동영상을 찾을 수 없습니다.",
                            )
                        }
                        val err = mainFrameError.get()
                        if (err != null && topLoaded) {
                            // The promoted player page refused to load;
                            // go back and keep sniffing on the page
                            // instead of polling an error page.
                            mainFrameError.set(null)
                            runCatching { webView.goBack() }
                        } else if (err != null) {
                            // The page itself failed to load — polling
                            // an error page for a minute helps no one.
                            if (++errorPolls >= 3) {
                                throw ExtractException(
                                    "페이지를 열 수 없습니다. 네트워크 상태나 사이트 차단을 확인해 주세요.",
                                )
                            }
                        }
                    }
                    if (stream == null) {
                        webView.eval(hookJs)
                        val raw = webView.eval(probeJs)
                        if (raw != null) {
                            val obj = runCatching { JSONObject(raw) }.getOrNull()
                            if (obj != null) {
                                val cap = obj.optJSONArray("cap")
                                if (cap != null && cap.length() > 0) {
                                    stream = cap.optString(0).takeIf {
                                        it.isNotEmpty() && !isAdUrl(it) && UrlPolicy.isAllowed(it)
                                    }
                                }
                                if (stream == null) {
                                    val cfg = obj.optString("cfg")
                                    if (cfg.isNotEmpty() && !isAdUrl(cfg) && UrlPolicy.isAllowed(cfg)) {
                                        stream = cfg
                                    }
                                }
                                if (stream == null) {
                                    val vid = obj.optString("vid")
                                    if (vid.startsWith("http") && !isAdUrl(vid) && UrlPolicy.isAllowed(vid)) {
                                        stream = vid
                                    }
                                }
                                // Some sites create the player iframe only
                                // after a session handshake, and its config
                                // (or a playlist URL disguised under another
                                // extension) is invisible from the top frame
                                // because the iframe is cross-origin. Opening
                                // that iframe as the top page makes its
                                // player config readable on the next polls.
                                // This is a LAST resort (20s in): the in-frame
                                // document-start hook gets ample time first,
                                // and the session-chain player is excluded —
                                // it only works embedded (see sessionHost).
                                if (stream == null && !topLoaded && polls >= 25) {
                                    val ifr = obj.optJSONArray("ifr")
                                    if (ifr != null) {
                                        val candidates = (0 until ifr.length())
                                            .map { ifr.optString(it) }
                                            .filter {
                                                it.startsWith("http") && !isAdUrl(it) &&
                                                    (sessionHost == null || !it.contains(sessionHost, true))
                                            }
                                        val pick = candidates.firstOrNull {
                                            isPlayerIframe(it, pageUrl, webView.url, strongOnly = true)
                                        } ?: candidates.singleOrNull {
                                            // A lone cross-origin iframe on a
                                            // video page is the player; with
                                            // several, guessing could promote
                                            // an ad frame instead — don't.
                                            isPlayerIframe(it, pageUrl, webView.url, strongOnly = false)
                                        }
                                        if (pick != null) {
                                            topLoaded = true
                                            onPhase("플레이어 여는 중…")
                                            // Player hosts often refuse a bare
                                            // top-level hit; carry the page as
                                            // Referer, like the iframe load did.
                                            webView.loadUrl(pick, mapOf("Referer" to pageUrl))
                                        }
                                    }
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
                    if (stream == null && polls >= 6 && polls % 3 == 0) {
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
            runCatching { WebViewCompat.removeWebMessageListener(webView, "y2post") }
            scriptHandler?.let { h -> runCatching { h.remove() } }
            runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false) }
            runCatching { webView.webViewClient = WebViewClient() }
            runCatching { webView.stopLoading() }
            runCatching { webView.loadUrl("about:blank") }
        }
    }

    /**
     * Whether an iframe URL found in the page looks like the video
     * player. Strong matches name the player outright; otherwise any
     * cross-origin iframe qualifies (on a video page it is almost
     * always the player), while same-page/self iframes never do.
     */
    private fun isPlayerIframe(
        candidate: String,
        pageUrl: String,
        currentUrl: String?,
        strongOnly: Boolean,
    ): Boolean {
        if (candidate.trimEnd('/') == pageUrl.trimEnd('/')) return false
        if (currentUrl != null && candidate.trimEnd('/') == currentUrl.trimEnd('/')) return false
        val u = candidate.lowercase()
        val strong = u.contains("player") || u.contains("embed") || u.contains("video") ||
            u.contains("bunny") || u.contains("/play")
        if (strong) return true
        if (strongOnly) return false
        val pageHost = runCatching { java.net.URI(pageUrl).host }.getOrNull() ?: return false
        val candHost = runCatching { java.net.URI(candidate).host }.getOrNull() ?: return false
        return candHost != pageHost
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
            // A page that keeps navigating drops JS callbacks before
            // they answer; never let a lost callback hang the poll loop
            // (and with it the whole extraction timeout) forever.
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (cont.isActive) cont.resume(null)
            }, 3_000)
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
