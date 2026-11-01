package com.hyypucs.y2downloader.core

import com.hyypucs.y2downloader.telegram.TelegramDownloadRef
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory task store shared by the UI and the download service
 * (same stance as the web service: tasks live for the app session,
 * finished files persist in the Downloads folder).
 */
object DownloadCenter {
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks

    /** Stream contexts captured by extraction, keyed by task id. */
    val streams = ConcurrentHashMap<String, StreamInfo>()

    /**
     * Telegram attachments chosen for download, keyed by task id.
     * Telegram tasks carry one of these instead of a [StreamInfo]:
     * the bytes move through TDLib, not through an HTTP fetch.
     */
    val telegramRefs = ConcurrentHashMap<String, TelegramDownloadRef>()

    /** Ids the user canceled; engines check this between segments. */
    val canceled = ConcurrentHashMap.newKeySet<String>()

    fun add(task: DownloadTask) {
        _tasks.update { listOf(task) + it }
    }

    fun get(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    fun update(id: String, transform: (DownloadTask) -> DownloadTask) {
        _tasks.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    fun remove(id: String) {
        _tasks.update { list -> list.filterNot { it.id == id } }
        streams.remove(id)
        telegramRefs.remove(id)
        canceled.remove(id)
    }

    fun requestCancel(id: String) {
        canceled.add(id)
        update(id) {
            if (it.isActive) it.copy(phase = TaskPhase.CANCELED, detail = "", speedBps = 0.0)
            else it
        }
    }

    fun isCanceled(id: String): Boolean = canceled.contains(id)
}
