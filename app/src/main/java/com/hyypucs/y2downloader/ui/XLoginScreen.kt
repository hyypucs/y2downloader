package com.hyypucs.y2downloader.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.hyypucs.y2downloader.core.Http
import com.hyypucs.y2downloader.x.XSession
import kotlinx.coroutines.delay

/**
 * X login, in-app: the real x.com login page in a WebView. The
 * session lands in the WebView cookie store (auth_token/ct0), where
 * XSession reads it for GraphQL calls; nothing is typed into or
 * stored by the app itself. Login completion is detected by polling
 * the cookie store — X gives no callback to embedders.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun XLoginScreen(vm: MainViewModel, onBack: () -> Unit) {
    var loggedIn by remember { mutableStateOf(vm.xLoggedIn) }
    var webShown by remember { mutableStateOf(!vm.xLoggedIn) }
    BackHandler { onBack() }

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
                        "비밀번호는 앱이 보지도 저장하지도 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                AndroidView(
                    factory = { ctx -> createLoginWebView(ctx) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    onRelease = { wv ->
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
private fun createLoginWebView(ctx: android.content.Context): WebView {
    val wv = WebView(ctx)
    wv.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        // Present as plain mobile Chrome (same as the extractor):
        // X's login flow behaves better than in a detectable WebView.
        userAgentString = Http.MOBILE_UA
    }
    CookieManager.getInstance().setAcceptCookie(true)
    // The login flow crosses subdomains (and sometimes a Google /
    // Apple sign-in hop); third-party cookies must ride along.
    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
    wv.webViewClient = WebViewClient()
    wv.loadUrl("https://x.com/login")
    return wv
}
