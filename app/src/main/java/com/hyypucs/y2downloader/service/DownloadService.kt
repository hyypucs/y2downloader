package com.hyypucs.y2downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.hyypucs.y2downloader.MainActivity
import com.hyypucs.y2downloader.core.CronetHttp
import com.hyypucs.y2downloader.core.DirectDownloader
import com.hyypucs.y2downloader.core.DownloadCenter
import com.hyypucs.y2downloader.core.HistoryEntry
import com.hyypucs.y2downloader.core.HistoryStore
import com.hyypucs.y2downloader.core.StorageHelper
import com.hyypucs.y2downloader.core.TaskPhase
import com.hyypucs.y2downloader.core.Titles
import com.hyypucs.y2downloader.hls.FfmpegRemuxer
import com.hyypucs.y2downloader.hls.HlsEngine
import com.hyypucs.y2downloader.hls.HlsException
import com.hyypucs.y2downloader.telegram.TelegramClient
import com.hyypucs.y2downloader.telegram.TelegramDownloadRef
import com.hyypucs.y2downloader.telegram.TelegramException
import com.hyypucs.y2downloader.telegram.TelegramLoginRequiredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground service that runs the HLS downloads one at a time
 * (extraction happens in the UI layer, which owns the WebView).
 * Segment files stay in the task's work directory until success,
 * so a failed task retries with resume instead of starting over.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = ArrayDeque<String>()
    private val processing = mutableSetOf<String>()
    private var worker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Downloads may run without the UI process having inited it.
        CronetHttp.init(this)
        HistoryStore.init(this)
        // Restore a stored Telegram session, if the user has one.
        TelegramClient.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_ENQUEUE -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                startAsForeground("다운로드 준비 중…")
                synchronized(queue) { if (!queue.contains(id)) queue.addLast(id) }
                ensureWorker()
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_TASK_ID) ?: return START_NOT_STICKY
                synchronized(queue) { queue.removeAll { it == id } }
                DownloadCenter.requestCancel(id)
            }
            else -> {
                // No action (e.g. a restart after the process was
                // killed): the queue and stream contexts lived in
                // memory and are gone, so there is nothing to run.
                // Stop instead of lingering as an idle service.
                if (worker?.isActive != true) stopSelf(startId)
            }
        }
        // Tasks live in memory only (DownloadCenter), so a system
        // restart of this service could never resume them. Do not ask
        // for one: a killed process leaves the failed work dirs on
        // disk, and the user's retry resumes from those segments.
        return START_NOT_STICKY
    }

    /**
     * Android 15 caps dataSync foreground services at 6 hours per
     * day. When the cap is hit the system calls this and expects
     * the service to stop within seconds, or the app is crashed.
     * Fail the running and queued tasks (their segments stay on disk
     * so a later retry resumes) and stop.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout()
    }

    @Deprecated("Android 14 variant; Android 15 calls the two-argument overload")
    override fun onTimeout(startId: Int) {
        handleForegroundTimeout()
    }

    private fun handleForegroundTimeout() {
        val pending = synchronized(queue) {
            val ids = queue.toList()
            queue.clear()
            ids
        } + synchronized(processing) { processing.toList() }
        for (id in pending) {
            DownloadCenter.update(id) {
                if (it.isActive) it.copy(
                    phase = TaskPhase.FAILED,
                    error = "시스템 백그라운드 시간 제한에 걸려 중단됐습니다. 다시 시도하면 이어받습니다.",
                    speedBps = 0.0,
                ) else it
            }
        }
        worker?.cancel()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureWorker() {
        if (worker?.isActive == true) return
        acquireWakeLock()
        worker = scope.launch {
            try {
                while (true) {
                    val id = synchronized(queue) {
                        if (queue.isEmpty()) null else queue.removeFirst()
                    } ?: break
                    // Guard against a duplicate enqueue racing a retry:
                    // two workers on the same work dir would corrupt
                    // each other's segment files.
                    val first = synchronized(processing) { processing.add(id) }
                    if (!first) continue
                    // Renew the wake lock per task: a single 3-hour
                    // lock taken when the worker started would lapse
                    // midway through a long queue.
                    renewWakeLock()
                    try {
                        runTask(id)
                    } finally {
                        synchronized(processing) { processing.remove(id) }
                    }
                }
            } finally {
                // A task enqueued while this worker was draining must
                // not be lost to the stopSelf below: restart instead.
                val hasMore = synchronized(queue) { queue.isNotEmpty() }
                if (hasMore) {
                    worker = null
                    ensureWorker()
                } else {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private suspend fun runTask(id: String) {
        val task = DownloadCenter.get(id) ?: return
        // Telegram tasks move their bytes through TDLib instead of
        // an HTTP fetch; they carry a ref, not a stream.
        val tgRef = DownloadCenter.telegramRefs[id]
        if (tgRef != null) {
            runTelegramTask(id, task, tgRef)
            return
        }
        val info = DownloadCenter.streams[id]
        if (info == null) {
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.FAILED, error = "스트림 정보를 잃었습니다. 다시 시도해 주세요.")
            }
            return
        }
        if (DownloadCenter.isCanceled(id)) return
        // Pre-check only minimal working headroom here; the real
        // guard runs inside the engine once the actual size is known
        // (HLS peaks at ~3x the final mp4, a direct file at ~1x).
        if (StorageHelper.freeBytes(this) < 512L * 1024 * 1024) {
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.FAILED, error = "저장 공간이 부족합니다 (최소 512MB 필요)")
            }
            return
        }
        val workDir = StorageHelper.workDir(this, id)
        DownloadCenter.update(id) {
            it.copy(phase = TaskPhase.DOWNLOADING, detail = "", error = "")
        }
        var lastNotifAt = 0L
        var remuxMethod = ""
        try {
            val onProgress: (Int, Int, Long, Double, Long) -> Unit =
                { done, total, bytes, bps, estTotalBytes ->
                    DownloadCenter.update(id) { t ->
                        t.copy(
                            phase = if (done >= total && total > 0) TaskPhase.CONVERTING
                            else TaskPhase.DOWNLOADING,
                            progress = if (total > 0) done.toDouble() / total else 0.0,
                            downloadedBytes = bytes,
                            totalBytes = if (estTotalBytes > 0) estTotalBytes else t.totalBytes,
                            speedBps = bps,
                        )
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotifAt > 1000) {
                        lastNotifAt = now
                        notifyProgress(task.title, if (total > 0) done * 100 / total else 0)
                    }
                }
            // A direct file (X mp4) streams straight to disk; an HLS
            // stream goes through segment download + remux as before.
            val mp4 = if (info.directFile) {
                DirectDownloader.download(
                    info = info,
                    workDir = workDir,
                    isCanceled = { DownloadCenter.isCanceled(id) },
                    onProgress = onProgress,
                )
            } else {
                HlsEngine.download(
                    info = info,
                    quality = task.quality,
                    workDir = workDir,
                    ffmpegPath = FfmpegRemuxer.bundledPath(this),
                    isCanceled = { DownloadCenter.isCanceled(id) },
                    onProgress = onProgress,
                    onRemuxMethod = { method ->
                        remuxMethod = method
                        DownloadCenter.update(id) { it.copy(remuxMethod = method) }
                    },
                )
            }
            if (DownloadCenter.isCanceled(id)) return
            val base = Titles.fileBaseName(
                DownloadCenter.get(id)?.title?.ifEmpty { info.title } ?: info.title,
                "video_$id",
            )
            val displayName = "$base.mp4"
            val uri = StorageHelper.exportToDownloads(this, mp4, displayName)
            if (uri == null) {
                DownloadCenter.update(id) {
                    it.copy(phase = TaskPhase.FAILED, error = "다운로드 폴더에 저장하지 못했습니다")
                }
                return
            }

            // Export subtitles if downloaded
            val subDir = File(workDir, "subtitles")
            if (subDir.exists() && subDir.isDirectory) {
                subDir.listFiles()?.filter { it.isFile && it.extension == "srt" }?.forEach { subFile ->
                    val subDisplayName = "$base.${subFile.name.substringAfter('_').substringAfter('_')}"
                    StorageHelper.exportToDownloads(this, subFile, subDisplayName, "application/x-subrip")
                }
            }
            DownloadCenter.update(id) {
                it.copy(
                    phase = TaskPhase.COMPLETED,
                    progress = 1.0,
                    speedBps = 0.0,
                    outputName = displayName,
                    outputUri = uri.toString(),
                    downloadedBytes = mp4.length(),
                    totalBytes = mp4.length(),
                )
            }
            // Persist the completion so the history screen can list
            // it after the app (and this in-memory task) is gone.
            HistoryStore.add(
                HistoryEntry(
                    id = id,
                    title = DownloadCenter.get(id)?.title?.ifEmpty { info.title }
                        ?: info.title,
                    pageUrl = task.pageUrl,
                    quality = task.quality,
                    outputName = displayName,
                    outputUri = uri.toString(),
                    sizeBytes = mp4.length(),
                    completedAt = System.currentTimeMillis(),
                    remuxMethod = remuxMethod,
                    source = if (info.via == "x") HistoryStore.SOURCE_X
                    else HistoryStore.SOURCE_WEB,
                ),
            )
            notifyCompleted(displayName, uri)
            workDir.deleteRecursively()
        } catch (e: CancellationException) {
            // Phase was already set to CANCELED by requestCancel.
        } catch (e: HlsException) {
            if (!DownloadCenter.isCanceled(id)) {
                DownloadCenter.update(id) {
                    it.copy(phase = TaskPhase.FAILED, error = e.message ?: "다운로드 실패", speedBps = 0.0)
                }
            }
        } catch (e: Exception) {
            if (!DownloadCenter.isCanceled(id)) {
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.FAILED,
                        error = "다운로드 실패: ${e.message ?: e.javaClass.simpleName}",
                        speedBps = 0.0,
                    )
                }
            }
        }
    }

    /**
     * One Telegram attachment: TDLib downloads it into its own files
     * directory (progress via UpdateFile), then the finished file is
     * exported to Downloads/Y2Downloader like every other source and
     * TDLib's local copy is dropped — the export is the deliverable.
     */
    private suspend fun runTelegramTask(
        id: String,
        task: com.hyypucs.y2downloader.core.DownloadTask,
        ref: TelegramDownloadRef,
    ) {
        if (DownloadCenter.isCanceled(id)) return
        if (!TelegramClient.isReady) {
            DownloadCenter.update(id) {
                it.copy(
                    phase = TaskPhase.FAILED,
                    error = "텔레그램 로그인 세션이 없어요. 텔레그램 메뉴에서 로그인한 뒤 다시 시도해 주세요.",
                )
            }
            return
        }
        // Space guard, matched to where the bytes actually land:
        // the file occupies TDLib storage and is then copied out to
        // Downloads, so peak usage is roughly twice its size.
        val tdFiles = TelegramClient.filesDir(this)
        val free = android.os.StatFs(tdFiles.absolutePath).availableBytes
        val needed = if (ref.expectedSize > 0) {
            ref.expectedSize * 2 + 256L * 1024 * 1024
        } else {
            1_500_000_000L
        }
        if (free < needed) {
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.FAILED, error = "저장 공간이 부족합니다")
            }
            return
        }
        DownloadCenter.update(id) {
            it.copy(phase = TaskPhase.DOWNLOADING, detail = "", error = "")
        }
        var lastNotifAt = 0L
        var lastBytes = 0L
        var lastSampleAt = System.currentTimeMillis()
        var speed = 0.0
        try {
            val done = TelegramClient.downloadFile(
                fileId = ref.fileId,
                isCanceled = { DownloadCenter.isCanceled(id) },
                onProgress = { downloaded, total ->
                    val now = System.currentTimeMillis()
                    val dt = (now - lastSampleAt) / 1000.0
                    if (dt >= 0.4 && downloaded >= lastBytes) {
                        val instant = (downloaded - lastBytes) / dt
                        speed = if (speed == 0.0) instant else speed * 0.6 + instant * 0.4
                        lastBytes = downloaded
                        lastSampleAt = now
                    }
                    DownloadCenter.update(id) { t ->
                        t.copy(
                            phase = TaskPhase.DOWNLOADING,
                            progress = if (total > 0) {
                                (downloaded.toDouble() / total).coerceIn(0.0, 1.0)
                            } else {
                                t.progress
                            },
                            downloadedBytes = downloaded,
                            totalBytes = if (total > 0) total else t.totalBytes,
                            speedBps = speed,
                        )
                    }
                    if (now - lastNotifAt > 1000) {
                        lastNotifAt = now
                        val pct = if (total > 0) (downloaded * 100 / total).toInt() else 0
                        notifyProgress(task.title, pct)
                    }
                },
            )
            if (DownloadCenter.isCanceled(id)) return
            val localPath = done.local?.path.orEmpty()
            val localFile = File(localPath)
            if (localPath.isEmpty() || !localFile.exists()) {
                DownloadCenter.update(id) {
                    it.copy(phase = TaskPhase.FAILED, error = "텔레그램이 받은 파일을 찾지 못했습니다")
                }
                return
            }
            val displayName = telegramDisplayName(task.title, ref)
            val mime = telegramMime(ref, displayName)
            val uri = StorageHelper.exportToDownloads(this, localFile, displayName, mime)
            if (uri == null) {
                DownloadCenter.update(id) {
                    it.copy(phase = TaskPhase.FAILED, error = "다운로드 폴더에 저장하지 못했습니다")
                }
                return
            }
            DownloadCenter.update(id) {
                it.copy(
                    phase = TaskPhase.COMPLETED,
                    progress = 1.0,
                    speedBps = 0.0,
                    outputName = displayName,
                    outputUri = uri.toString(),
                    downloadedBytes = localFile.length(),
                    totalBytes = localFile.length(),
                )
            }
            HistoryStore.add(
                HistoryEntry(
                    id = id,
                    title = task.title.ifEmpty { displayName },
                    pageUrl = task.pageUrl,
                    quality = task.quality,
                    outputName = displayName,
                    outputUri = uri.toString(),
                    sizeBytes = localFile.length(),
                    completedAt = System.currentTimeMillis(),
                    remuxMethod = "",
                    source = HistoryStore.SOURCE_TELEGRAM,
                ),
            )
            notifyCompleted(displayName, uri, mime)
            // The export is the deliverable; free TDLib's copy.
            TelegramClient.deleteLocalFile(ref.fileId)
        } catch (e: CancellationException) {
            // Phase was already set to CANCELED by requestCancel.
        } catch (e: TelegramLoginRequiredException) {
            if (!DownloadCenter.isCanceled(id)) {
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.FAILED,
                        error = "텔레그램 로그인이 풀렸어요. 텔레그램 메뉴에서 다시 로그인해 주세요.",
                        speedBps = 0.0,
                    )
                }
            }
        } catch (e: TelegramException) {
            if (!DownloadCenter.isCanceled(id)) {
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.FAILED,
                        error = "텔레그램 다운로드 실패: ${e.message}",
                        speedBps = 0.0,
                    )
                }
            }
        } catch (e: Exception) {
            if (!DownloadCenter.isCanceled(id)) {
                DownloadCenter.update(id) {
                    it.copy(
                        phase = TaskPhase.FAILED,
                        error = "다운로드 실패: ${e.message ?: e.javaClass.simpleName}",
                        speedBps = 0.0,
                    )
                }
            }
        }
    }

    /** Keep the attachment's own name/extension, made file-safe. */
    private fun telegramDisplayName(taskTitle: String, ref: TelegramDownloadRef): String {
        val raw = ref.fileName.trim()
        val dot = raw.lastIndexOf('.')
        val ext = if (dot > 0) {
            raw.substring(dot + 1).lowercase().filter { it.isLetterOrDigit() }.take(10)
        } else {
            ""
        }
        val baseRaw = if (dot > 0) raw.substring(0, dot) else raw
        val base = Titles.fileBaseName(
            baseRaw.ifEmpty { taskTitle },
            "telegram_${ref.messageId}",
        )
        return if (ext.isNotEmpty()) "$base.$ext" else base
    }

    private fun telegramMime(ref: TelegramDownloadRef, displayName: String): String {
        if (ref.mimeType.isNotBlank()) return ref.mimeType
        val ext = displayName.substringAfterLast('.', "")
        return android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    // ---------------- notifications ----------------

    private fun notificationManager(): NotificationManager =
        getSystemService(NotificationManager::class.java)

    private fun ensureChannels() {
        val nm = notificationManager()
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "다운로드 진행", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "다운로드 완료", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    private fun baseNotification(title: String, text: String): Notification.Builder {
        ensureChannels()
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
    }

    private fun startAsForeground(text: String) {
        val notif = baseNotification("Y2 Downloader", text).build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun notifyProgress(title: String, percent: Int) {
        val notif = baseNotification("Y2 Downloader", "받는 중: $title")
            .setProgress(100, percent, false)
            .build()
        notificationManager().notify(NOTIF_ID, notif)
    }

    private fun notifyCompleted(displayName: String, uri: Uri, mimeType: String = "video/mp4") {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val pending = PendingIntent.getActivity(
            this, displayName.hashCode(), view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(this, CHANNEL_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("다운로드 완료")
            .setContentText(displayName)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        notificationManager().notify(displayName.hashCode(), notif)
    }

    // ---------------- wake lock ----------------

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "y2downloader:download")
            .apply { acquire(3 * 60 * 60 * 1000L) }
    }

    private fun renewWakeLock() {
        releaseWakeLock()
        acquireWakeLock()
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) runCatching { wakeLock?.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_ENQUEUE = "com.hyypucs.y2downloader.ENQUEUE"
        private const val ACTION_CANCEL = "com.hyypucs.y2downloader.CANCEL"
        private const val EXTRA_TASK_ID = "task_id"
        private const val NOTIF_ID = 1001
        private const val CHANNEL_PROGRESS = "download_progress"
        private const val CHANNEL_DONE = "download_done"

        /** False when the platform refuses the start (app in background, Android 12+). */
        fun enqueue(context: Context, taskId: String): Boolean {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_TASK_ID, taskId)
            }
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                false
            }
        }

        fun cancel(context: Context, taskId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_TASK_ID, taskId)
            }
            runCatching { context.startService(intent) }
        }
    }
}
