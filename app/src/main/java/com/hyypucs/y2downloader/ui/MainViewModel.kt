package com.hyypucs.y2downloader.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hyypucs.y2downloader.core.DownloadCenter
import com.hyypucs.y2downloader.core.DownloadTask
import com.hyypucs.y2downloader.core.StorageHelper
import com.hyypucs.y2downloader.core.TaskPhase
import com.hyypucs.y2downloader.core.UrlPolicy
import com.hyypucs.y2downloader.extract.ExtractException
import com.hyypucs.y2downloader.extract.Extractor
import com.hyypucs.y2downloader.service.DownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.UUID

class MainViewModel(app: Application) : AndroidViewModel(app) {

    var urlInput by mutableStateOf("")
    var quality by mutableStateOf("best")
    var inputError by mutableStateOf<String?>(null)
    var suggestedUrl by mutableStateOf<String?>(null)

    val tasks: StateFlow<List<DownloadTask>> = DownloadCenter.tasks

    @Volatile
    private var webView: WebView? = null
    private val extractor = Extractor { webView }
    private val extractionJobs = mutableMapOf<String, Job>()

    fun attachWebView(wv: WebView?) {
        webView = wv
    }

    /**
     * The extraction panel left the composition (task finished or was
     * navigated away). Any extraction still polling that WebView must
     * stop, or it would keep calling into a destroyed view.
     */
    fun onWebViewGone() {
        webView = null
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
        runExtraction(id)
    }

    fun cancelTask(id: String) {
        extractionJobs[id]?.cancel()
        DownloadCenter.requestCancel(id)
        DownloadService.cancel(getApplication(), id)
    }

    fun deleteTask(id: String) {
        extractionJobs[id]?.cancel()
        DownloadCenter.remove(id)
        val dir = StorageHelper.workDir(getApplication(), id)
        viewModelScope.launch { runCatching { dir.deleteRecursively() } }
    }

    private fun runExtraction(id: String) {
        extractionJobs[id] = viewModelScope.launch {
            val task = DownloadCenter.get(id) ?: return@launch
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.EXTRACTING, detail = "페이지 확인 중…")
            }
            try {
                // The extraction panel (and its WebView) appears in the
                // UI as soon as the phase flips — give it a moment to
                // attach before the WebView stage needs it. The static
                // stage runs first anyway.
                val info = extractor.extract(task.pageUrl) { phaseText ->
                    DownloadCenter.update(id) { it.copy(detail = phaseText) }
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
                DownloadService.enqueue(getApplication(), id)
            } catch (e: CancellationException) {
                // CANCELED phase was set by cancelTask.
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
            webView?.let { return it }
            delay(100)
        }
        return webView
    }
}
