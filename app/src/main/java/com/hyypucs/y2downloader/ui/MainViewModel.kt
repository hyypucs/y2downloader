package com.hyypucs.y2downloader.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hyypucs.y2downloader.core.CronetHttp
import com.hyypucs.y2downloader.core.DownloadCenter
import com.hyypucs.y2downloader.core.DownloadTask
import com.hyypucs.y2downloader.core.HistoryEntry
import com.hyypucs.y2downloader.core.HistoryStore
import com.hyypucs.y2downloader.core.StorageHelper
import com.hyypucs.y2downloader.core.TaskPhase
import com.hyypucs.y2downloader.core.UrlPolicy
import com.hyypucs.y2downloader.extract.ExtractException
import com.hyypucs.y2downloader.extract.Extractor
import com.hyypucs.y2downloader.service.DownloadService
import com.hyypucs.y2downloader.telegram.TelegramAttachment
import com.hyypucs.y2downloader.telegram.TelegramClient
import com.hyypucs.y2downloader.telegram.TelegramDownloadRef
import com.hyypucs.y2downloader.telegram.TelegramException
import com.hyypucs.y2downloader.telegram.TelegramLinks
import com.hyypucs.y2downloader.telegram.TelegramLoginRequiredException
import com.hyypucs.y2downloader.telegram.TelegramMessageInfo
import com.hyypucs.y2downloader.x.XExtractor
import com.hyypucs.y2downloader.x.XLoginRequiredException
import com.hyypucs.y2downloader.x.XSession
import com.hyypucs.y2downloader.x.XUrls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

class MainViewModel(app: Application) : AndroidViewModel(app) {

    var urlInput by mutableStateOf("")
    var quality by mutableStateOf("best")
    var inputError by mutableStateOf<String?>(null)
    var suggestedUrl by mutableStateOf<String?>(null)

    /** Whether the X login panel is showing (menu or login-required). */
    var showXLogin by mutableStateOf(false)

    /** Whether an X session exists in the WebView cookie store. */
    var xLoggedIn by mutableStateOf(false)

    /** Whether the Telegram panel (keys / login / session) is showing. */
    var showTelegram by mutableStateOf(false)

    /** Telegram authorization state, straight from the client. */
    val telegramAuth: StateFlow<TelegramClient.AuthState> = TelegramClient.authState

    /** Async Telegram notices (parameter errors, dropped sessions). */
    val telegramNotice: StateFlow<String?> = TelegramClient.authNotice

    /** A login-step error from the last submit (wrong code, …). */
    var tgError by mutableStateOf<String?>(null)

    /** True while a login step is in flight. */
    var tgBusy by mutableStateOf(false)

    /** Attachment-picker state for a Telegram message link. */
    var telegramPicker by mutableStateOf<TelegramPickerUi>(TelegramPickerUi.Hidden)
    private var pendingTelegramUrl: String = ""

    val tasks: StateFlow<List<DownloadTask>> = DownloadCenter.tasks

    /** Persisted completed downloads (survives app restarts). */
    val history: StateFlow<List<HistoryEntry>> = HistoryStore.entries

    // WeakReference: the ViewModel outlives the Activity, so a strong
    // reference would pin the destroyed Activity (and its context)
    // after rotation or finish.
    @Volatile
    private var webViewRef: java.lang.ref.WeakReference<WebView>? = null
    private val extractor = Extractor { webViewRef?.get() }
    private val xExtractor = XExtractor()
    private val extractionJobs = mutableMapOf<String, Job>()

    /**
     * The UI has a single WebView, so WebView-based extractions run
     * one at a time; without this, two tasks racing on the shared view
     * overwrote each other's webViewClient/loadUrl and captured each
     * other's streams.
     */
    private val extractionMutex = Mutex()

    init {
        // Chrome network stack for TLS-fingerprint-gated CDNs.
        CronetHttp.init(app)
        HistoryStore.init(app)
        // Restore a stored Telegram session, if any (no-op without keys).
        TelegramClient.init(app)
        refreshXLogin()
        // Reclaim orphaned per-task work dirs left by crashes or
        // force-quits (the service only deletes them on success).
        viewModelScope.launch(Dispatchers.IO) {
            val active = DownloadCenter.tasks.value.map { it.id }.toSet()
            runCatching { StorageHelper.cleanupStaleWorkDirs(getApplication(), active) }
        }
    }

    // ---------------- X session ----------------

    fun refreshXLogin() {
        xLoggedIn = runCatching { XSession.isLoggedIn() }.getOrDefault(false)
    }

    fun openXLogin() {
        refreshXLogin()
        showXLogin = true
    }

    fun closeXLogin() {
        showXLogin = false
        refreshXLogin()
    }

    fun logoutX() {
        XSession.logout()
        refreshXLogin()
    }

    // ---------------- Telegram ----------------

    fun openTelegram() {
        TelegramClient.init(getApplication())
        tgError = null
        showTelegram = true
    }

    fun closeTelegram() {
        showTelegram = false
        TelegramClient.clearNotice()
    }

    fun tgSaveKeys(apiIdText: String, apiHash: String) {
        val apiId = apiIdText.trim().toIntOrNull()
        if (apiId == null || apiId <= 0) {
            tgError = "api_id는 숫자로 입력해 주세요"
            return
        }
        if (apiHash.isBlank()) {
            tgError = "api_hash를 입력해 주세요"
            return
        }
        tgError = null
        TelegramClient.saveApiKeysAndRestart(getApplication(), apiId, apiHash.trim())
    }

    fun tgSubmitPhone(phone: String) = tgAction { TelegramClient.submitPhoneNumber(phone) }

    fun tgSubmitCode(code: String) = tgAction { TelegramClient.submitCode(code) }

    fun tgSubmitPassword(password: String) =
        tgAction { TelegramClient.submitPassword(password) }

    fun tgLogout() {
        TelegramClient.logout()
    }

    /** Restart the auth flow from the phone-number step (e.g. a
     * mistyped number): clears any stale error and closes the
     * client so a fresh one re-enters WaitPhoneNumber. */
    fun restartTelegramAuth() {
        tgError = null
        TelegramClient.restartAuth()
    }

    private fun tgAction(block: suspend () -> Unit) {
        if (tgBusy) return
        tgBusy = true
        tgError = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: TelegramLoginRequiredException) {
                tgError = "텔레그램 세션이 없어요. 처음부터 다시 로그인해 주세요"
            } catch (e: TelegramException) {
                tgError = e.message
            } catch (e: Exception) {
                tgError = "오류: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                tgBusy = false
            }
        }
    }

    /** Resolve a t.me link into its attachments for the picker. */
    private fun startTelegramResolve(url: String) {
        pendingTelegramUrl = url
        if (!TelegramClient.isReady) {
            // Mirror the X flow: explain via the input error and
            // bring the login panel up right away.
            inputError = "텔레그램 로그인이 먼저 필요해요"
            openTelegram()
            return
        }
        telegramPicker = TelegramPickerUi.Loading
        viewModelScope.launch {
            try {
                val info = TelegramClient.resolveMessage(url) { partialInfo ->
                    // Show target message attachments immediately while siblings load
                    telegramPicker = TelegramPickerUi.Ready(partialInfo)
                }
                telegramPicker = TelegramPickerUi.Ready(info)
            } catch (e: TelegramLoginRequiredException) {
                telegramPicker = TelegramPickerUi.Hidden
                inputError = "텔레그램 로그인이 먼저 필요해요"
                openTelegram()
            } catch (e: TelegramException) {
                telegramPicker = TelegramPickerUi.Failed(e.message ?: "메시지를 읽지 못했어요")
            } catch (e: Exception) {
                telegramPicker = TelegramPickerUi.Failed(
                    "메시지를 읽지 못했어요: ${e.message ?: e.javaClass.simpleName}",
                )
            }
        }
    }

    fun closeTelegramPicker() {
        telegramPicker = TelegramPickerUi.Hidden
    }

    /** The user picked one attachment: create the download task. */
    fun pickTelegramAttachment(info: TelegramMessageInfo, att: TelegramAttachment) {
        pickTelegramAttachments(info, listOf(att))
    }

    /** The user picked several attachments: one download task each. */
    fun pickTelegramAttachments(
        info: TelegramMessageInfo,
        atts: List<TelegramAttachment>,
    ) {
        if (atts.isEmpty()) return
        for (att in atts) {
            val task = DownloadTask(
                id = UUID.randomUUID().toString().replace("-", "").take(12),
                pageUrl = pendingTelegramUrl,
                // Telegram serves the file as-is; there is no quality axis.
                quality = "best",
                title = info.caption.ifEmpty { att.fileName },
            )
            DownloadCenter.add(task)
            DownloadCenter.telegramRefs[task.id] = TelegramDownloadRef(
                chatId = info.chatId,
                messageId = info.messageId,
                fileId = att.fileId,
                fileName = att.fileName,
                mimeType = att.mimeType,
                expectedSize = att.sizeBytes,
            )
            DownloadCenter.update(task.id) {
                it.copy(totalBytes = att.sizeBytes)
            }
            startServiceOrFail(task.id)
        }
        telegramPicker = TelegramPickerUi.Hidden
    }

    fun attachWebView(wv: WebView?) {
        webViewRef = wv?.let { java.lang.ref.WeakReference(it) }
    }

    /**
     * The extraction panel left the composition (task finished or was
     * navigated away). Any extraction still polling that WebView must
     * stop, or it would keep calling into a destroyed view.
     */
    fun onWebViewGone() {
        webViewRef = null
        val running = extractionJobs.filterValues { it.isActive }.keys
        for (id in running) {
            val phase = DownloadCenter.get(id)?.phase
            if (phase == TaskPhase.EXTRACTING) {
                extractionJobs[id]?.cancel()
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.FAILED,
                        error = "추출이 중단됐습니다. 다시 시도해 주세요.",
                        detail = "",
                    )
                }
            }
        }
    }

    // ---------------- input helpers ----------------

    fun pasteFromClipboard(cm: ClipboardManager?) {
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(getApplication())?.toString()
        if (!text.isNullOrBlank()) {
            urlInput = UrlPolicy.extractUrl(text) ?: text.trim()
            inputError = null
        }
    }

    fun checkClipboard(cm: ClipboardManager?) {
        if (urlInput.isNotBlank()) return
        val text = runCatching {
            cm?.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(getApplication())?.toString()
        }.getOrNull()
        suggestedUrl = UrlPolicy.extractUrl(text)
    }

    fun useSuggestion() {
        suggestedUrl?.let {
            urlInput = it
            suggestedUrl = null
            inputError = null
        }
    }

    fun onSharedText(text: String?) {
        val url = UrlPolicy.extractUrl(text) ?: return
        urlInput = url
        createTask()
    }

    // ---------------- task lifecycle ----------------

    fun createTask() {
        val url = UrlPolicy.normalize(urlInput)
        if (url == null) {
            inputError = "올바른 페이지 주소를 입력해 주세요 (http/https만 가능, 내부 네트워크 주소는 불가)"
            return
        }
        inputError = null
        // Telegram message links take their own path: resolve the
        // message first and let the user pick an attachment.
        if (TelegramLinks.isTelegramMessageUrl(url)) {
            urlInput = ""
            startTelegramResolve(url)
            return
        }
        val task = DownloadTask(
            id = UUID.randomUUID().toString().replace("-", "").take(12),
            pageUrl = url,
            quality = quality,
        )
        DownloadCenter.add(task)
        urlInput = ""
        runExtraction(task.id)
    }

    fun retryTask(id: String) {
        DownloadCenter.canceled.remove(id)
        DownloadCenter.update(id) {
            it.copy(phase = TaskPhase.QUEUED, error = "", progress = 0.0, speedBps = 0.0)
        }
        // Telegram tasks have no extraction step — the ref is all
        // the service needs, and it survives the failed attempt.
        if (DownloadCenter.telegramRefs.containsKey(id)) {
            startServiceOrFail(id)
        } else {
            runExtraction(id)
        }
    }

    /** Enqueue the download service, surfacing a background-start refusal. */
    private fun startServiceOrFail(id: String) {
        val started = DownloadService.enqueue(getApplication(), id)
        if (!started) {
            DownloadCenter.update(id) {
                it.copy(
                    phase = TaskPhase.FAILED,
                    error = "앱이 백그라운드에 있어 다운로드를 시작하지 못했습니다. 앱을 연 상태에서 다시 시도해 주세요.",
                )
            }
        }
    }

    fun cancelTask(id: String) {
        extractionJobs[id]?.cancel()
        DownloadCenter.requestCancel(id)
        DownloadService.cancel(getApplication(), id)
    }

    /**
     * Removes the task from the list. The scratch work dir always goes;
     * the exported mp4 in Downloads is only deleted when [deleteFile]
     * is set (the UI asks first for completed tasks). A failed file
     * delete — e.g. the user already removed it — never blocks the
     * record removal.
     */
    fun deleteTask(id: String, deleteFile: Boolean = false) {
        extractionJobs[id]?.cancel()
        val task = DownloadCenter.get(id)
        val outputUri = if (deleteFile) task?.outputUri.orEmpty() else ""
        // The history record for the same export goes with the task,
        // so the download is not listed in two places with one of
        // them dangling (matched by output URI).
        val historyUri = task?.outputUri.orEmpty()
        DownloadCenter.remove(id)
        if (historyUri.isNotEmpty()) HistoryStore.removeByUri(historyUri)
        val dir = StorageHelper.workDir(getApplication(), id)
        viewModelScope.launch {
            if (outputUri.isNotEmpty()) {
                runCatching {
                    getApplication<Application>().contentResolver
                        .delete(Uri.parse(outputUri), null, null)
                }
            }
            runCatching { dir.deleteRecursively() }
        }
    }

    // ---------------- history ----------------

    /**
     * Removes one history record. The exported mp4 is deleted only
     * when [deleteFile] is set; a failed file delete (already gone)
     * never blocks the record removal. The current session's task
     * list is left as-is.
     */
    fun deleteHistory(entry: HistoryEntry, deleteFile: Boolean) {
        HistoryStore.removeById(entry.id)
        if (deleteFile && entry.outputUri.isNotEmpty()) {
            val uri = Uri.parse(entry.outputUri)
            viewModelScope.launch {
                runCatching {
                    getApplication<Application>().contentResolver.delete(uri, null, null)
                }
            }
        }
    }

    /**
     * "다시 받기": queue a fresh download of a history item's page
     * with its original quality. Works even when the exported file
     * was deleted — everything needed (page URL + quality) is in
     * the record itself.
     */
    fun redownload(entry: HistoryEntry) {
        // A Telegram entry re-runs the resolve-and-pick flow: the
        // file id behind a message can change, and the picker is
        // what creates the task (same as a fresh Telegram link).
        if (TelegramLinks.isTelegramMessageUrl(entry.pageUrl)) {
            startTelegramResolve(entry.pageUrl)
            return
        }
        val task = DownloadTask(
            id = UUID.randomUUID().toString().replace("-", "").take(12),
            pageUrl = entry.pageUrl,
            quality = entry.quality,
        )
        DownloadCenter.add(task)
        runExtraction(task.id)
    }

    private fun runExtraction(id: String) {
        extractionJobs[id] = viewModelScope.launch {
            val task = DownloadCenter.get(id) ?: return@launch
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.EXTRACTING, detail = "페이지 확인 중…")
            }
            try {
                // X post links take their own path (GraphQL with the
                // in-app login session, no WebView extraction); every
                // other page goes through the regular stages. The
                // extraction panel (and its WebView) appears in the UI
                // as soon as the phase flips — give it a moment to
                // attach before the WebView stage needs it. The static
                // stage runs first anyway.
                val info = if (XUrls.isTweetUrl(task.pageUrl)) {
                    xExtractor.extract(task.pageUrl, task.quality) { phaseText ->
                        DownloadCenter.update(id) { it.copy(detail = phaseText) }
                    }
                } else {
                    // Serialized on the single shared WebView; waiting
                    // tasks say so instead of looking stuck.
                    DownloadCenter.update(id) {
                        it.copy(detail = "앞의 추출이 끝나면 시작합니다")
                    }
                    extractionMutex.withLock {
                        // A task canceled while waiting must not start
                        // extracting once it acquires the lock.
                        if (DownloadCenter.isCanceled(id)) {
                            throw CancellationException("canceled")
                        }
                        extractor.extract(task.pageUrl) { phaseText ->
                            DownloadCenter.update(id) { it.copy(detail = phaseText) }
                        }
                    }
                }
                if (DownloadCenter.isCanceled(id)) return@launch
                DownloadCenter.streams[id] = info
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.QUEUED,
                        detail = "",
                        title = info.title.ifEmpty { it.title },
                        streamUrl = info.streamUrl,
                    )
                }
                // On Android 12+, starting a foreground service while
                // the app sits in the background throws; turn that
                // into a readable failure instead of a crash.
                startServiceOrFail(id)
            } catch (e: CancellationException) {
                // CANCELED phase was set by cancelTask.
            } catch (e: XLoginRequiredException) {
                if (!DownloadCenter.isCanceled(id)) {
                    DownloadCenter.update(id) {
                        it.copy(phase = TaskPhase.FAILED, error = e.message ?: "X 로그인이 필요합니다", detail = "")
                    }
                    // Bring the login panel up right away so one tap
                    // on 재시도 after logging in finishes the flow.
                    showXLogin = true
                }
            } catch (e: ExtractException) {
                if (!DownloadCenter.isCanceled(id)) {
                    DownloadCenter.update(id) {
                        it.copy(phase = TaskPhase.FAILED, error = e.message ?: "추출 실패", detail = "")
                    }
                }
            } catch (e: Exception) {
                if (!DownloadCenter.isCanceled(id)) {
                    DownloadCenter.update(id) {
                        it.copy(
                            phase = TaskPhase.FAILED,
                            error = "추출 실패: ${e.message ?: e.javaClass.simpleName}",
                            detail = "",
                        )
                    }
                }
            } finally {
                extractionJobs.remove(id)
            }
        }
    }

    /** Wait briefly until the UI's WebView is attached (used by Extractor via provider retries). */
    suspend fun awaitWebView(): WebView? {
        repeat(30) {
            webViewRef?.get()?.let { return it }
            delay(100)
        }
        return webViewRef?.get()
    }
}

/** Attachment-picker state for one Telegram message link. */
sealed interface TelegramPickerUi {
    data object Hidden : TelegramPickerUi
    data object Loading : TelegramPickerUi
    data class Ready(val info: TelegramMessageInfo) : TelegramPickerUi
    data class Failed(val message: String) : TelegramPickerUi
}
