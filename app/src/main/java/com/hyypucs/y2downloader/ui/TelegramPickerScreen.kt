package com.hyypucs.y2downloader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hyypucs.y2downloader.telegram.TelegramAttachment

/**
 * Attachment picker for one Telegram message: shown after a t.me
 * link resolves, so the user chooses which of the message's files
 * to download (a message carries exactly one here, but the choice
 * screen stays honest when several exist — e.g. photo + document
 * posts arrive as separate messages, yet the shape costs nothing).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelegramPickerScreen(vm: MainViewModel, onBack: () -> Unit) {
    val state = vm.telegramPicker
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("텔레그램 메시지") },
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
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            when (state) {
                is TelegramPickerUi.Loading -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator()
                        Text("메시지를 읽는 중…")
                    }
                }
                is TelegramPickerUi.Failed -> {
                    Text(
                        state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                is TelegramPickerUi.Ready -> {
                    val info = state.info
                    if (info.chatTitle.isNotEmpty()) {
                        Text(
                            info.chatTitle,
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                    if (info.caption.isNotEmpty()) {
                        Text(
                            info.caption,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        "받을 파일을 선택하세요",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(info.attachments, key = { it.fileId }) { att ->
                            AttachmentCard(att) { vm.pickTelegramAttachment(info, att) }
                        }
                    }
                }
                is TelegramPickerUi.Hidden -> Unit
            }
        }
    }
}

@Composable
private fun AttachmentCard(att: TelegramAttachment, onPick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onPick() },
        shape = RoundedCornerShape(16.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(att.kindLabel, style = MaterialTheme.typography.labelMedium)
                Text(
                    att.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = listOf(
                    att.metaLabel,
                    if (att.sizeBytes > 0) formatBytes(att.sizeBytes) else "",
                ).filter { it.isNotEmpty() }.joinToString(" · ")
                if (sub.isNotEmpty()) {
                    Text(
                        sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Icon(Icons.Filled.Download, contentDescription = "다운로드")
        }
    }
}
