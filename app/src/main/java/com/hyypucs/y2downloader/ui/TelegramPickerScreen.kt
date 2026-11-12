package com.hyypucs.y2downloader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hyypucs.y2downloader.telegram.TelegramAttachment

/**
 * Attachment picker for one Telegram message: shown after a t.me
 * link resolves, so the user chooses which of the message's files
 * to download. A single message carries one file, but an album
 * post (photo + video, …) arrives as several messages and the
 * resolver lists every item of the album here.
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
                    Text(
                        "링크가 올바른지 확인한 뒤 다시 열어 주세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onBack,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("닫기") }
                }
                is TelegramPickerUi.Ready -> {
                    val info = state.info
                    // Multi-select: everything starts checked, so the
                    // common "take them all" is one tap on the button;
                    // uncheck what is not wanted. A single attachment
                    // behaves the same, just with nothing to uncheck.
                    var selected by remember(info) {
                        mutableStateOf(info.attachments.map { it.fileId }.toSet())
                    }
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "받을 파일을 선택하세요",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f),
                        )
                        if (info.attachments.size > 1) {
                            val allSelected =
                                selected.size == info.attachments.size
                            TextButton(onClick = {
                                selected = if (allSelected) {
                                    emptySet()
                                } else {
                                    info.attachments.map { it.fileId }.toSet()
                                }
                            }) {
                                Text(if (allSelected) "전체 해제" else "전체 선택")
                            }
                        }
                    }
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(info.attachments, key = { it.fileId }) { att ->
                            AttachmentCard(
                                att = att,
                                selected = att.fileId in selected,
                                onToggle = {
                                    selected = if (att.fileId in selected) {
                                        selected - att.fileId
                                    } else {
                                        selected + att.fileId
                                    }
                                },
                            )
                        }
                    }
                    Button(
                        onClick = {
                            vm.pickTelegramAttachments(
                                info,
                                info.attachments.filter { it.fileId in selected },
                            )
                        },
                        enabled = selected.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (selected.size > 1) {
                                "선택한 파일 ${selected.size}개 다운로드"
                            } else {
                                "다운로드"
                            },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                }
                is TelegramPickerUi.Hidden -> Unit
            }
        }
    }
}

@Composable
private fun AttachmentCard(
    att: TelegramAttachment,
    selected: Boolean,
    onToggle: () -> Unit,
) {
    Card(
        // One toggleable node for the whole card: a clickable card
        // around a live Checkbox gives TalkBack two stops and can
        // double-fire the toggle.
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = selected,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            ),
        shape = RoundedCornerShape(16.dp),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(checked = selected, onCheckedChange = null)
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
        }
    }
}
