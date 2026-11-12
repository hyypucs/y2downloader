package com.hyypucs.y2downloader.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hyypucs.y2downloader.core.HistoryEntry
import com.hyypucs.y2downloader.core.REMUX_FALLBACK
import com.hyypucs.y2downloader.core.REMUX_FFMPEG
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything downloaded so far, read from the persisted history
 * store (not the session task list), newest first. Item actions
 * mirror the main list — 열기·공유·삭제 — plus 상세 and 다시 받기.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(vm: MainViewModel, onBack: () -> Unit) {
    val entries by vm.history.collectAsStateWithLifecycle()
    val context = LocalContext.current
    BackHandler { onBack() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("다운로드 히스토리") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                },
            )
        },
    ) { padding ->
        if (entries.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                EmptyState(
                    icon = Icons.Filled.History,
                    title = "아직 다운로드한 영상이 없어요",
                    subtitle = "메인 화면에서 링크를 붙여넣어 다운로드하면 여기에 기록이 남아요",
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item { Spacer(Modifier.height(4.dp)) }
                items(entries, key = { it.id }) { entry ->
                    HistoryCard(vm, entry, context, onRedownload = onBack)
                }
                item { Spacer(Modifier.height(8.dp)) }
            }
        }
    }
}

@Composable
private fun HistoryCard(
    vm: MainViewModel,
    entry: HistoryEntry,
    context: Context,
    onRedownload: () -> Unit,
) {
    // The file may have been deleted outside the app (gallery,
    // file manager); check through the resolver instead of
    // trusting the record, and say so on the card.
    var fileExists by remember(entry.outputUri) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(entry.outputUri) {
        fileExists = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver
                    .openFileDescriptor(Uri.parse(entry.outputUri), "r")
                    ?.use { true } ?: false
            }.getOrDefault(false)
        }
    }
    var showDetail by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    fun fileMissing() {
        Toast.makeText(context, "파일을 찾을 수 없습니다", Toast.LENGTH_SHORT).show()
    }

    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                entry.title.ifEmpty { entry.outputName },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${entry.outputName} · ${formatBytes(entry.sizeBytes)} · " +
                    formatCompletedAt(entry.completedAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (fileExists == false) {
                Text(
                    "파일 없음 (외부에서 삭제됨)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (entry.remuxMethod == REMUX_FALLBACK) {
                Text(
                    "폴백 변환 (소리가 안 나올 수 있어요)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    enabled = fileExists != false,
                    onClick = {
                    if (fileExists == false) {
                        fileMissing()
                    } else {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(Uri.parse(entry.outputUri), entryMimeType(entry))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { context.startActivity(intent) }
                            .onFailure { fileMissing() }
                    }
                }) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("열기")
                }
                TextButton(
                    enabled = fileExists != false,
                    onClick = {
                    if (fileExists == false) {
                        fileMissing()
                    } else {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = entryMimeType(entry)
                            putExtra(Intent.EXTRA_STREAM, Uri.parse(entry.outputUri))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "공유"))
                        }.onFailure { fileMissing() }
                    }
                }) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("공유")
                }
                TextButton(onClick = { showDetail = true }) {
                    Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("상세")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = {
                    // Back to the main list so the new task (and its
                    // extraction panel) is what the user sees.
                    vm.redownload(entry)
                    onRedownload()
                }) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("다시 받기")
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = {
                    if (fileExists == false) {
                        // Nothing on disk to ask about.
                        vm.deleteHistory(entry, deleteFile = false)
                    } else {
                        showDeleteDialog = true
                    }
                }) {
                    Icon(Icons.Filled.Delete, contentDescription = "삭제")
                }
            }
        }
    }
    if (showDetail) {
        AlertDialog(
            onDismissRequest = { showDetail = false },
            title = { Text("상세 정보") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DetailRow("제목", entry.title.ifEmpty { "-" })
                    DetailRow("출처", sourceLabel(entry.source))
                    DetailRow("페이지 주소", entry.pageUrl)
                    DetailRow("파일명", entry.outputName)
                    DetailRow("크기", formatBytes(entry.sizeBytes))
                    DetailRow("화질", qualityLabel(entry.quality))
                    DetailRow("완료 일시", formatCompletedAt(entry.completedAt))
                    DetailRow(
                        "변환 방식",
                        when (entry.source) {
                            "x" -> "변환 없음 (원본 mp4 그대로)"
                            "telegram" -> "변환 없음 (원본 파일 그대로)"
                            else -> remuxMethodLabel(entry.remuxMethod)
                        },
                    )
                    DetailRow("저장 위치", "다운로드/Y2Downloader")
                }
            },
            confirmButton = {
                TextButton(onClick = { showDetail = false }) { Text("닫기") }
            },
        )
    }
    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            title = { Text("삭제") },
            text = {
                Text(
                    "기록만 지울까요, 다운로드한 파일도 함께 지울까요?\n" +
                        "파일: ${entry.outputName}",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteDialog = false
                    vm.deleteHistory(entry, deleteFile = true)
                }) {
                    Text("파일도 함께 삭제", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        showDeleteDialog = false
                        vm.deleteHistory(entry, deleteFile = false)
                    }) { Text("기록만 삭제") }
                    TextButton(onClick = { showDeleteDialog = false }) { Text("취소") }
                }
            },
        )
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun formatCompletedAt(millis: Long): String =
    SimpleDateFormat("yyyy. M. d. HH:mm", Locale.KOREAN).format(Date(millis))

private fun remuxMethodLabel(method: String): String = when (method) {
    REMUX_FFMPEG -> "ffmpeg"
    REMUX_FALLBACK -> "폴백 변환 (MediaMuxer — 소리가 안 나올 수 있어요)"
    else -> "기록 없음"
}

private fun qualityLabel(quality: String): String = when (quality) {
    "best" -> "최고화질"
    "1080" -> "1080p"
    "720" -> "720p"
    "480" -> "480p"
    else -> quality
}

private fun sourceLabel(source: String): String = when (source) {
    "x" -> "X (트위터)"
    "telegram" -> "텔레그램"
    else -> "웹페이지"
}

/**
 * The type to open/share a history file with. Web and X exports are
 * always mp4; Telegram attachments keep their own extension, so the
 * type follows the file name.
 */
private fun entryMimeType(entry: HistoryEntry): String =
    android.webkit.MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(entry.outputName.substringAfterLast('.', ""))
        ?: "video/mp4"
