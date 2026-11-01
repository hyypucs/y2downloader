package com.hyypucs.y2downloader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Open-source license notices. TDLib (Boost Software License 1.0)
 * and the OpenSSL toolkit statically linked into libtdjni.so both
 * require their license texts to ship with the binary — the texts
 * live in assets/licenses/ and are shown verbatim here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val tdlibText by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.assets.open("licenses/tdlib-license.txt")
                    .bufferedReader().readText()
            }.getOrNull()
        }
    }
    val opensslText by produceState<String?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                context.assets.open("licenses/openssl-license.txt")
                    .bufferedReader().readText()
            }.getOrNull()
        }
    }
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("오픈소스 라이선스") },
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
                .padding(padding)
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("Telegram Database Library (TDLib)", style = MaterialTheme.typography.titleMedium)
            Text(
                tdlibText ?: "라이선스 파일을 읽지 못했습니다",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            Text(
                "OpenSSL Toolkit",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 16.dp),
            )
            Text(
                "This product includes software developed by the OpenSSL Project " +
                    "for use in the OpenSSL Toolkit (https://www.openssl.org/).",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(
                opensslText ?: "라이선스 파일을 읽지 못했습니다",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        }
    }
}
