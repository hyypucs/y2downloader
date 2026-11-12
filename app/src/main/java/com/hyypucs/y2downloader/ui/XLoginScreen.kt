package com.hyypucs.y2downloader.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import com.hyypucs.y2downloader.BuildConfig
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hyypucs.y2downloader.x.XSession
import kotlinx.coroutines.delay

private const val LOGIN_URL = "https://x.com/login"
private const val TAG = "XLoginWebView"
private const val LOGIN_CSS_FIX =
    "html,body{height:100%!important;min-height:100%!important}" +
    "[class*=\"group/xds-modal\"]{display:flex!important;flex-direction:column!important;height:100%!important;max-height:100%!important}" +
    "[class*=\"group/xds-modal\"]>div{display:flex!important;flex-direction:column!important;flex:1 1 auto!important;height:100%!important;max-height:100%!important;min-height:0!important}" +
    ".jf-vscroller{flex:1 1 auto!important;height:100%!important;max-height:100%!important;min-height:0!important;overflow-y:auto!important;-webkit-overflow-scrolling:touch!important}"

/**
 * X login, in-app: the real x.com login page in a WebView. The
 * session lands in the WebView cookie store (auth_token/ct0), where
 * XSession reads it for GraphQL calls; nothing is typed into or
 * stored by the app itself. Login completion is detected by polling
 * the cookie store — X gives no callback to embedders.
 *
 * The login page is a heavy SPA whose boot is easy to break silently
 * (a white WebView and no error anywhere), so this screen is wired
 * for visibility: a progress bar while it loads, main-frame errors
 * surfaced in the UI with a retry button, and console output in
 * logcat under [TAG]. The WebView settings also matter:
 *
 * - The user agent is the WebView's own, with only the "; wv" /
 *   "Version/4.0" WebView markers stripped. An earlier build spoofed
 *   a Chrome 130 / Pixel 8 string, which disagrees with the Client
 *   Hints (sec-ch-ua) the WebView actually sends — X's bot checks
 *   flag exactly that mismatch and the app JS never boots, leaving
 *   a blank page.
 * - Popups are supported (WebChromeClient.onCreateWindow): the
 *   Google / Apple sign-in hops open a window, and without a chrome
 *   client those taps — and parts of the flow itself — go nowhere.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XLoginScreen(vm: MainViewModel, onBack: () -> Unit) {
    var loggedIn by remember { mutableStateOf(vm.xLoggedIn) }
    var webShown by remember { mutableStateOf(!vm.xLoggedIn) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var currentUrl by remember { mutableStateOf("") }
    BackHandler {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else onBack()
    }

    LaunchedEffect(webShown) {
        while (webShown) {
            delay(2_000)
            if (XSession.isLoggedIn()) {
                loggedIn = true
                webShown = false
                vm.refreshXLogin()
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("X 로그인") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (loggedIn && !webShown) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "X에 로그인되어 있습니다",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        "X 게시물 링크를 붙여넣으면 그 게시물의 동영상을 받아요. " +
                            "보호된 계정의 게시물도 로그인한 계정이 볼 수 있으면 받을 수 있습니다.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) { Text("닫기") }
                    OutlinedButton(
                        onClick = {
                            vm.logoutX()
                            loggedIn = false
                            webShown = true
                        },
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) { Text("로그아웃") }
                }
            } else {
                Text(
                    "X 계정으로 로그인해 주세요. 로그인은 X 페이지 안에서만 일어나고, " +
                        "비밀번호는 앱이 보지도 저장하지도 않습니다. " +
                        "로그인을 마치면 자동으로 완료 화면으로 넘어갑니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (loadError != null) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            loadError ?: "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        if (currentUrl.isNotEmpty()) {
                            Text(
                                currentUrl,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                loadError = null
                                progress = 0
                                webView?.loadUrl(LOGIN_URL)
                            }) { Text("다시 불러오기") }
                        }
                    }
                }
                AndroidView(
                    factory = { ctx ->
                        createLoginWebView(
                            ctx,
                            onProgress = { progress = it },
                            onPageStarted = { url ->
                                currentUrl = url
                                loadError = null
                            },
                            onPageFinished = { url ->
                                currentUrl = url
                                progress = 100
                            },
                            onMainError = { loadError = it },
                        ).also { webView = it }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    onRelease = { wv ->
                        if (webView === wv) webView = null
                        runCatching { wv.stopLoading() }
                        runCatching {
                            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
                        }
                        wv.destroy()
                    },
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.applyLoginSettings(ctx: android.content.Context) {
    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        @Suppress("DEPRECATION")
        databaseEnabled = true
        javaScriptCanOpenWindowsAutomatically = true
        setSupportMultipleWindows(true)
        loadsImagesAutomatically = true
        useWideViewPort = true
        loadWithOverviewMode = true
        mediaPlaybackRequiresUserGesture = false
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        allowFileAccess = false
        allowContentAccess = true
        // The WebView's own UA minus its WebView markers: the
        // Chromium version in the string then still matches the
        // Client Hints the WebView sends (see the screen doc).
        userAgentString = WebSettings.getDefaultUserAgent(ctx)
            .replace("; wv", "")
            .replace(" Version/4.0", "")
    }
    CookieManager.getInstance().setAcceptCookie(true)
    // The login flow crosses subdomains (and sometimes a Google /
    // Apple sign-in hop); third-party cookies must ride along.
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
}

private fun createLoginWebView(
    ctx: android.content.Context,
    onProgress: (Int) -> Unit,
    onPageStarted: (String) -> Unit,
    onPageFinished: (String) -> Unit,
    onMainError: (String) -> Unit,
): WebView {
    // Login credentials and session cookies pass through this WebView,
    // so content debugging (chrome://inspect exposure of every WebView
    // in the app) stays off in release builds.
    if (BuildConfig.DEBUG) {
        WebView.setWebContentsDebuggingEnabled(true)
    }
    val wv = WebView(ctx)
    wv.applyLoginSettings(ctx)
    wv.webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            onProgress(newProgress)
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            Log.d(
                TAG,
                "${consoleMessage.messageLevel()}: ${consoleMessage.message()} " +
                    "(${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
            )
            return true
        }

        /**
         * Sign-in hops (Google / Apple) open a popup window. Host it
         * as a full-size child over the login page; when the popup
         * lands back on an X domain, hand the URL to the main view
         * and take the popup away.
         */
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message,
        ): Boolean {
            val popup = WebView(view.context)
            popup.applyLoginSettings(view.context)
            popup.webViewClient = object : WebViewClient() {
                override fun onPageStarted(
                    popupView: WebView,
                    url: String,
                    favicon: android.graphics.Bitmap?,
                ) {
                    val host = runCatching { Uri.parse(url).host }.getOrNull().orEmpty()
                    if (host == "x.com" || host.endsWith(".x.com") ||
                        host == "twitter.com" || host.endsWith(".twitter.com")
                    ) {
                        view.loadUrl(url)
                        (popupView.parent as? ViewGroup)?.removeView(popupView)
                        popupView.destroy()
                    }
                }
            }
            (view.parent as? ViewGroup)?.addView(
                popup,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            val transport = resultMsg.obj as WebView.WebViewTransport
            transport.webView = popup
            resultMsg.sendToTarget()
            return true
        }
    }
    wv.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest,
        ): Boolean {
            val uri = request.url
            when (uri.scheme?.lowercase()) {
                "http", "https" -> return false
                "intent" -> {
                    runCatching {
                        val intent = Intent.parseUri(
                            uri.toString(),
                            Intent.URI_INTENT_SCHEME,
                        )
                        view.context.startActivity(intent)
                    }.onFailure {
                        val fallback = runCatching {
                            Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                                .getStringExtra("browser_fallback_url")
                        }.getOrNull()
                        if (!fallback.isNullOrEmpty()) view.loadUrl(fallback)
                    }
                    return true
                }
                else -> {
                    // tel:, mailto:, app schemes: hand to the system,
                    // never leave the WebView sitting on a dead page.
                    runCatching {
                        view.context.startActivity(
                            Intent(Intent.ACTION_VIEW, uri),
                        )
                    }
                    return true
                }
            }
        }

        override fun onPageStarted(
            view: WebView,
            url: String,
            favicon: android.graphics.Bitmap?,
        ) {
            onPageStarted(url)
        }

        override fun onPageFinished(view: WebView, url: String) {
            CookieManager.getInstance().flush()
            val js = "(function(){var s=document.getElementById('y2-css-fix');" +
                "if(!s){s=document.createElement('style');s.id='y2-css-fix';document.head.appendChild(s);}" +
                "s.textContent='" + LOGIN_CSS_FIX + "';})();"
            view.evaluateJavascript(js, null)
            onPageFinished(url)
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError,
        ) {
            Log.w(TAG, "error ${error.errorCode} ${error.description} @ ${request.url}")
            if (request.isForMainFrame) {
                onMainError("페이지를 불러오지 못했어요. 네트워크 연결을 확인한 뒤 다시 시도해 주세요.")
            }
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            Log.w(TAG, "http ${errorResponse.statusCode} @ ${request.url}")
            if (request.isForMainFrame) {
                onMainError("서버 응답 오류로 페이지를 불러오지 못했어요. 잠시 뒤 다시 시도해 주세요.")
            }
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError,
        ) {
            Log.w(TAG, "ssl error $error @ ${error.url}")
            handler.cancel()
            onMainError("보안 인증서 오류로 중단했어요. 기기 시간과 네트워크를 확인해 주세요.")
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail,
        ): Boolean {
            Log.w(TAG, "render process gone, crashed=${detail.didCrash()}")
            onMainError("페이지가 종료됐어요. 다시 불러와 주세요.")
            return true
        }
    }
    wv.loadUrl(LOGIN_URL)
    return wv
}
