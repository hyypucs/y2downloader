package com.hyypucs.y2downloader.core

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.File

object StorageHelper {
    /** Free bytes on the volume that holds the app's working files. */
    fun freeBytes(context: Context): Long {
        val dir = context.getExternalFilesDir(null) ?: context.cacheDir
        return StatFs(dir.absolutePath).availableBytes
    }

    /**
     * Copy a finished mp4 into the public Downloads/Y2Downloader
     * folder through MediaStore (scoped-storage safe, no permission
     * needed). Returns the content URI, or null on failure.
     */
    fun exportToDownloads(context: Context, mp4: File, displayName: String): Uri? =
        exportToDownloads(context, mp4, displayName, "video/mp4")

    /**
     * [exportToDownloads] for an arbitrary finished file (Telegram
     * attachments keep their own type and extension instead of being
     * forced into an mp4 shape).
     */
    fun exportToDownloads(
        context: Context,
        file: File,
        displayName: String,
        mimeType: String,
    ): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Y2Downloader",
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out, 1 shl 20) }
            } ?: return null
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * Delete per-task work dirs that no live task owns and that are
     * older than [olderThanMs]. DownloadCenter is in-memory, so after
     * an app restart every leftover dir is orphaned; in-session, dirs
     * of live tasks are protected by [activeIds], and a FAILED task's
     * dir survives this window so resume keeps working.
     */
    fun cleanupStaleWorkDirs(
        context: Context,
        activeIds: Set<String>,
        olderThanMs: Long = 24 * 3600 * 1000L,
    ) {
        val base = context.getExternalFilesDir("tasks") ?: return
        val now = System.currentTimeMillis()
        base.listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name !in activeIds &&
                now - dir.lastModified() > olderThanMs
            ) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    /** Per-task scratch directory (segments live here until remux). */
    fun workDir(context: Context, taskId: String): File {
        val base = context.getExternalFilesDir("tasks") ?: File(context.cacheDir, "tasks")
        return File(base, taskId).apply { mkdirs() }
    }
}
