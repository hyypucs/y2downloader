package com.hyypucs.y2downloader.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.hyypucs.y2downloader.core.DownloadTask
import com.hyypucs.y2downloader.core.REMUX_FALLBACK
import com.hyypucs.y2downloader.core.TaskPhase

private val QUALITY_OPTIONS = listOf(
    "best" to "최고화질",
    "1080" to "1080p",
    "720" to "720p",
    "480" to "480p",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val tasks by vm.tasks.collectAsStateWithLifecycle()
    val extracting = tasks.firstOrNull { it.phase == TaskPhase.EXTRACTING }
    val context = LocalContext.current
    var showHistory by rememberSaveable { mutableStateOf(false) }
    var showLicenses by rememberSaveable { mutableStateOf(false) }
    val tgAuth by vm.telegramAuth.collectAsStateWithLifecycle()
    val tgReady = tgAuth is com.hyypucs.y2downloader.telegram.TelegramClient.AuthState.Ready

    Box(modifier = Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                Icons.Filled.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(7.dp),
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Text("Y2 Downloader")
                    }
                },
                actions = {
                    // Login state gets a dot badge as well as the tint:
                    // colour alone is easy to miss (and invisible to
                    // colour-blind users).
                    BadgedBox(badge = { if (tgReady) Badge() }) {
                        IconButton(onClick = { vm.openTelegram() }) {
                            Icon(
                                Icons.Filled.Send,
                                contentDescription = if (tgReady) "텔레그램 로그인됨" else "텔레그램",
                                tint = if (tgReady) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                    BadgedBox(badge = { if (vm.xLoggedIn) Badge() }) {
                        IconButton(onClick = { vm.openXLogin() }) {
                            Icon(
                                Icons.Filled.AccountCircle,
                                contentDescription = if (vm.xLoggedIn) "X 로그인됨" else "X 로그인",
                                tint = if (vm.xLoggedIn) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                    IconButton(onClick = { showHistory = true }) {
                        Icon(Icons.Filled.History, contentDescription = "다운로드 히스토리")
                    }
                },
            )
        },
    ) { padding ->
        // Compact layout: on short viewports (landscape, small
        // phones, open keyboard) the fixed header + WebView panel
        // used to squeeze the task list to ~0dp. The panel and the
        // input card shrink, but the WebView itself stays composed
        // (it must never leave composition while extracting).
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            val compact = maxHeight < 640.dp
            var inputExpanded by rememberSaveable { mutableStateOf(false) }
            var inputEngaged by remember { mutableStateOf(false) }
            LaunchedEffect(extracting == null) {
                if (extracting == null) inputExpanded = false
            }
            // Collapse only when the user is not interacting with
            // the input: while the URL field has focus (or the
            // quality dropdown is open) the card must stay put, or
            // opening the keyboard would yank the field away.
            val inputCollapsed = compact && extracting != null &&
                !inputExpanded && !inputEngaged && vm.urlInput.isBlank()
            val webViewHeight = if (compact) {
                (maxHeight * 0.34f).coerceIn(140.dp, 200.dp)
            } else {
                260.dp
            }
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 16.dp),
            ) {
            Box(modifier = Modifier.animateContentSize()) {
                if (inputCollapsed) {
                    CollapsedInputBar(onExpand = { inputExpanded = true })
                } else {
                    InputCard(
                        vm = vm,
                        context = context,
                        onInputEngagedChanged = { inputEngaged = it },
                        onCollapse = if (compact && extracting != null) {
                            { inputExpanded = false }
                        } else {
                            null
                        },
                    )
                }
            }
            if (extracting != null) {
                ExtractionPanel(vm, extracting, webViewHeight, compact)
            }
            if (tasks.isEmpty()) {
                EmptyState(
                    icon = Icons.Filled.Download,
                    title = "동영상 페이지 주소를 넣으면 mp4로 받아드려요",
                    subtitle = "브라우저에서 공유 → Y2 Downloader로 보내도 됩니다",
                    modifier = Modifier.padding(top = 48.dp),
                )
            } else {
                Text("작업 목록", style = MaterialTheme.typography.titleSmall)
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(tasks, key = { it.id }) { task -> TaskCard(vm, task, context) }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
            }
        }
    }
    // History is an overlay, not a replacement: the main content
    // (and a running extraction's WebView) stays composed beneath.
    if (showHistory) {
        HistoryScreen(vm = vm, onBack = { showHistory = false })
    }
    // Same for the X login panel (opened from the app bar, or
    // automatically when an X task finds no session).
    if (vm.showXLogin) {
        XLoginScreen(vm = vm, onBack = { vm.closeXLogin() })
    }
    // And the Telegram panel (app bar, or automatically when a
    // Telegram link arrives before any login).
    if (vm.showTelegram) {
        TelegramScreen(
            vm = vm,
            onBack = { vm.closeTelegram() },
            onShowLicenses = { showLicenses = true },
        )
    }
    // The Telegram attachment picker follows the panel in z-order:
    // it only appears after a link resolves, which needs the login
    // panel already gone.
    if (vm.telegramPicker !is TelegramPickerUi.Hidden) {
        TelegramPickerScreen(vm = vm, onBack = { vm.closeTelegramPicker() })
    }
    if (showLicenses) {
        LicensesScreen(onBack = { showLicenses = false })
    }
    }
}

/**
 * One-line bar that replaces the input card while an extraction is
 * running on a short viewport. Tapping anywhere re-opens the card.
 */
@Composable
private fun CollapsedInputBar(onExpand: () -> Unit) {
    Card(
        onClick = onExpand,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("새 다운로드 주소 입력", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onExpand) { Text("입력창 열기") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InputCard(
    vm: MainViewModel,
    context: Context,
    onInputEngagedChanged: (Boolean) -> Unit = {},
    onCollapse: (() -> Unit)? = null,
) {
    // Focus + quality-dropdown state together decide whether the
    // user is still working in this card (see the collapse rule in
    // MainScreen): opening the dropdown steals URL-field focus, so
    // focus alone would let the card collapse mid-interaction.
    var urlFocused by remember { mutableStateOf(false) }
    var qualityExpanded by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(urlFocused, qualityExpanded) {
        onInputEngagedChanged(urlFocused || qualityExpanded)
    }
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (onCollapse != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("새 다운로드", style = MaterialTheme.typography.titleSmall)
                    TextButton(onClick = onCollapse) { Text("접기") }
                }
            }
            OutlinedTextField(
                value = vm.urlInput,
                onValueChange = { vm.urlInput = it; vm.inputError = null },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { urlFocused = it.hasFocus },
                label = { Text("동영상 페이지 주소") },
                placeholder = { Text("https://…") },
                isError = vm.inputError != null,
                supportingText = vm.inputError?.let { { Text(it) } },
                trailingIcon = {
                    if (vm.urlInput.isNotEmpty()) {
                        IconButton(onClick = { vm.urlInput = ""; vm.inputError = null }) {
                            Icon(Icons.Filled.Close, contentDescription = "지우기")
                        }
                    } else {
                        IconButton(onClick = {
                            vm.pasteFromClipboard(
                                context.getSystemService(ClipboardManager::class.java),
                            )
                        }) {
                            Icon(Icons.Filled.ContentPaste, contentDescription = "붙여넣기")
                        }
                    }
                },
                // singleLine: multi-line fields swallow the IME
                // action on several OEM keyboards (Enter becomes a
                // newline), and a URL never needs a second line.
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(
                    onGo = { if (vm.urlInput.isNotBlank()) vm.createTask() },
                ),
            )
            if (vm.suggestedUrl != null && vm.urlInput.isBlank()) {
                TextButton(onClick = { vm.useSuggestion() }) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("클립보드의 링크 사용: ${vm.suggestedUrl}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            // Quality is a select box: a chip row overflows on
            // narrow phones, a dropdown never does.
            ExposedDropdownMenuBox(
                expanded = qualityExpanded,
                onExpandedChange = { qualityExpanded = it },
            ) {
                OutlinedTextField(
                    value = QUALITY_OPTIONS.firstOrNull { it.first == vm.quality }?.second
                        ?: "최고화질",
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("화질") },
                    trailingIcon = {
                        ExposedDropdownMenuDefaults.TrailingIcon(expanded = qualityExpanded)
                    },
                    colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                    modifier = Modifier
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .fillMaxWidth(),
                )
                ExposedDropdownMenu(
                    expanded = qualityExpanded,
                    onDismissRequest = { qualityExpanded = false },
                ) {
                    QUALITY_OPTIONS.forEach { (value, label) ->
                        DropdownMenuItem(
                            text = { Text(label) },
                            onClick = {
                                vm.quality = value
                                qualityExpanded = false
                            },
                            contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                        )
                    }
                }
            }
            Button(
                onClick = { vm.createTask() },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp),
                enabled = vm.urlInput.isNotBlank(),
            ) {
                Icon(Icons.Filled.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("다운로드")
            }
        }
    }
}

@Composable
private fun ExtractionPanel(
    vm: MainViewModel,
    task: DownloadTask,
    webViewHeight: Dp,
    compact: Boolean,
) {
    // The AndroidView below is a single unconditional node: it must
    // never sit inside an if/else branch, or a compact toggle would
    // destroy the WebView (onRelease) and abort the extraction.
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(if (compact) 12.dp else 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(
                    task.detail.ifEmpty { "동영상 찾는 중…" },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).also { wv -> vm.attachWebView(wv) }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(webViewHeight),
                onRelease = { wv ->
                    vm.onWebViewGone()
                    wv.destroy()
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "광고가 나오면 잠시 기다리거나 재생 버튼을 직접 눌러주세요",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.cancelTask(task.id) }) { Text("취소") }
            }
        }
    }
}

@Composable
private fun PhaseChip(phase: TaskPhase) {
    val dark = isSystemInDarkTheme()
    val (label, color) = when (phase) {
        TaskPhase.QUEUED -> "대기 중" to MaterialTheme.colorScheme.outline
        TaskPhase.EXTRACTING -> "찾는 중" to MaterialTheme.colorScheme.primary
        TaskPhase.DOWNLOADING -> "받는 중" to MaterialTheme.colorScheme.primary
        TaskPhase.CONVERTING -> "변환 중" to MaterialTheme.colorScheme.primary
        TaskPhase.COMPLETED -> "완료" to if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
        TaskPhase.FAILED -> "실패" to MaterialTheme.colorScheme.error
        TaskPhase.CANCELED -> "취소됨" to MaterialTheme.colorScheme.outline
    }
    Surface(
        color = color.copy(alpha = 0.14f),
        contentColor = color,
        shape = RoundedCornerShape(50),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun TaskCard(vm: MainViewModel, task: DownloadTask, context: Context) {
    // Only a finished download has a file in Downloads worth asking
    // about; every other task deletes immediately, as before.
    val hasOutputFile = task.phase == TaskPhase.COMPLETED && task.outputUri.isNotEmpty()
    var showDeleteDialog by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    task.title.ifEmpty { task.pageUrl },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                PhaseChip(task.phase)
            }
            Text(
                task.pageUrl,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (task.phase == TaskPhase.EXTRACTING && task.detail.isNotEmpty()) {
                Text(task.detail, style = MaterialTheme.typography.bodySmall)
            }
            if (task.phase == TaskPhase.DOWNLOADING || task.phase == TaskPhase.CONVERTING) {
                // No meaningful ratio exists while converting or
                // while the total size is still unknown: a determinate
                // bar pinned near 0% reads as "stuck", so those phases
                // get the indeterminate bar and no % in the text.
                val unknownTotal = task.phase == TaskPhase.CONVERTING || task.totalBytes <= 0L
                if (unknownTotal) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { task.progress.toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(
                    if (task.phase == TaskPhase.CONVERTING) {
                        "mp4로 변환 중…"
                    } else if (task.totalBytes > 0) {
                        "${(task.progress * 100).toInt()}% · ${formatBytes(task.downloadedBytes)} / ${formatBytes(task.totalBytes)} · ${formatSpeed(task.speedBps)}"
                    } else {
                        "${formatBytes(task.downloadedBytes)} 받는 중 · ${formatSpeed(task.speedBps)}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (task.phase == TaskPhase.COMPLETED) {
                Text(
                    if (task.downloadedBytes > 0) {
                        "${task.outputName} · ${formatBytes(task.downloadedBytes)}"
                    } else {
                        task.outputName
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (task.remuxMethod == REMUX_FALLBACK) {
                    // The fallback (MediaMuxer) path is known to
                    // produce mp4s with missing sound on some
                    // sources — never let it pass as a clean result.
                    Surface(
                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                        contentColor = MaterialTheme.colorScheme.error,
                        shape = RoundedCornerShape(50),
                    ) {
                        Text(
                            "폴백 변환 (소리가 안 나올 수 있어요)",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
            }
            if (task.error.isNotEmpty()) {
                Text(
                    task.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (task.phase == TaskPhase.COMPLETED && task.outputUri.isNotEmpty()) {
                    // Telegram attachments keep their own type; the
                    // web/X outputs are always mp4, where the lookup
                    // lands anyway.
                    val outputMime = android.webkit.MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(
                            task.outputName.substringAfterLast('.', ""),
                        ) ?: "video/mp4"
                    TextButton(onClick = {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(Uri.parse(task.outputUri), outputMime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { context.startActivity(intent) }
                    }) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("열기")
                    }
                    TextButton(onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = outputMime
                            putExtra(Intent.EXTRA_STREAM, Uri.parse(task.outputUri))
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(intent, "공유"))
                        }
                    }) {
                        Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("공유")
                    }
                }
                if (task.phase == TaskPhase.FAILED || task.phase == TaskPhase.CANCELED) {
                    TextButton(onClick = { vm.retryTask(task.id) }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("재시도")
                    }
                }
                if (task.isActive) {
                    TextButton(onClick = { vm.cancelTask(task.id) }) { Text("취소") }
                }
                IconButton(onClick = {
                    if (hasOutputFile) {
                        showDeleteDialog = true
                    } else {
                        vm.deleteTask(task.id)
                    }
                }) {
                    Icon(Icons.Filled.Delete, contentDescription = "삭제")
                }
            }
        }
    }
    if (showDeleteDialog) {
        DeleteFileChoiceDialog(
            fileName = task.outputName,
            onKeepFile = {
                showDeleteDialog = false
                vm.deleteTask(task.id)
            },
            onDeleteFile = {
                showDeleteDialog = false
                vm.deleteTask(task.id, deleteFile = true)
            },
            onDismiss = { showDeleteDialog = false },
        )
    }
}

/**
 * Shared delete dialog (main task list + history screen): the two
 * choices are a vertical list, and Cancel sits apart at the
 * bottom-right so a tap aimed at closing the dialog can never land
 * on the destructive action. Built on BasicAlertDialog because the
 * standard AlertDialog forces its confirm/dismiss slots into a
 * single bottom row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeleteFileChoiceDialog(
    fileName: String,
    onKeepFile: () -> Unit,
    onDeleteFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            tonalElevation = 6.dp,
        ) {
            Column(modifier = Modifier.padding(24.dp)) {
                Text("삭제", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(16.dp))
                Text(
                    "어떻게 삭제할까요?\n파일: $fileName",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                TextButton(
                    onClick = onKeepFile,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "파일은 유지하고 삭제",
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Start,
                    )
                }
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = onDeleteFile,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "파일까지 모두 삭제",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Start,
                    )
                }
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("취소") }
                }
            }
        }
    }
}

/**
 * Shared empty-state block (round icon + two lines of guidance),
 * used by the main list and the history screen so both read the
 * same way.
 */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(76.dp),
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(20.dp),
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}

fun formatSpeed(bps: Double): String = when {
    bps <= 0 -> "-"
    bps < 1024 -> "%.0f B/s".format(bps)
    bps < 1024 * 1024 -> "%.1f KB/s".format(bps / 1024)
    else -> "%.1f MB/s".format(bps / (1024 * 1024))
}
