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
        }
        return START_STICKY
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
        val info = DownloadCenter.streams[id]
        if (info == null) {
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.FAILED, error = "스트림 정보를 잃었습니다. 다시 시도해 주세요.")
            }
            return
        }
        if (DownloadCenter.isCanceled(id)) return
        if (StorageHelper.freeBytes(this) < 1_500_000_000L) {
            DownloadCenter.update(id) {
                it.copy(phase = TaskPhase.FAILED, error = "저장 공간이 부족합니다 (1.5GB 이상 필요)")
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

    private fun notifyCompleted(displayName: String, uri: Uri) {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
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
