package com.hyypucs.y2downloader.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One finished download, as persisted in the history database. */
data class HistoryEntry(
    val id: String,
    val title: String,
    val pageUrl: String,
    val quality: String,
    val outputName: String,
    val outputUri: String,
    val sizeBytes: Long,
    val completedAt: Long,
    /** "ffmpeg" | "fallback" | "" (records written before v2). */
    val remuxMethod: String = "",
    /** Where the video came from: "web" | "x" | "telegram" (records before v3 read as "web"). */
    val source: String = "web",
)

/**
 * Completed-download history, persisted in a local SQLite database
 * through the framework's SQLiteOpenHelper (no extra dependencies).
 * Tasks in DownloadCenter live only for the app session; this store
 * is what makes "everything downloaded so far" survive restarts.
 *
 * output_uri is UNIQUE: re-exporting the same file (or a duplicate
 * completion callback) keeps a single record.
 */
object HistoryStore {

    private const val DB_NAME = "y2downloader.db"
    private const val DB_VERSION = 3
    private const val TABLE = "history"

    /**
     * Retention cap: only the newest [MAX_ENTRIES] records are kept.
     * Without a cap the table — and the in-memory copy [refreshLocked]
     * loads in full — grows with every download, forever.
     */
    private const val MAX_ENTRIES = 5000

    /** HistoryEntry.source values. */
    const val SOURCE_WEB = "web"
    const val SOURCE_X = "x"
    const val SOURCE_TELEGRAM = "telegram"

    private class Helper(context: Context) :
        SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE (" +
                    "id TEXT PRIMARY KEY, " +
                    "title TEXT NOT NULL, " +
                    "page_url TEXT NOT NULL, " +
                    "quality TEXT NOT NULL, " +
                    "output_name TEXT NOT NULL, " +
                    "output_uri TEXT NOT NULL UNIQUE, " +
                    "size_bytes INTEGER NOT NULL, " +
                    "completed_at INTEGER NOT NULL, " +
                    "remux_method TEXT NOT NULL DEFAULT '', " +
                    "source TEXT NOT NULL DEFAULT 'web')",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // v2: record how each mp4 was remuxed (ffmpeg vs the
                // MediaMuxer fallback). Rows written by v1 predate the
                // tracking and keep the empty default.
                db.execSQL(
                    "ALTER TABLE $TABLE ADD COLUMN remux_method TEXT NOT NULL DEFAULT ''",
                )
            }
            if (oldVersion < 3) {
                // v3: record where each download came from (web page
                // vs X post). Everything before X support is "web".
                db.execSQL(
                    "ALTER TABLE $TABLE ADD COLUMN source TEXT NOT NULL DEFAULT 'web'",
                )
            }
        }
    }

    @Volatile
    private var helper: Helper? = null

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val entries: StateFlow<List<HistoryEntry>> = _entries

    /** Idempotent. Called from app startup points (ViewModel, service). */
    fun init(context: Context) {
        if (helper != null) return
        synchronized(this) {
            if (helper != null) return
            helper = Helper(context)
            // Trim installs that already grew past the cap, even
            // before the next download lands.
            helper?.writableDatabase?.let { pruneLocked(it) }
            refreshLocked()
        }
    }

    @Synchronized
    fun add(entry: HistoryEntry) {
        val db = helper?.writableDatabase ?: return
        val values = ContentValues().apply {
            put("id", entry.id)
            put("title", entry.title)
            put("page_url", entry.pageUrl)
            put("quality", entry.quality)
            put("output_name", entry.outputName)
            put("output_uri", entry.outputUri)
            put("size_bytes", entry.sizeBytes)
            put("completed_at", entry.completedAt)
            put("remux_method", entry.remuxMethod)
            put("source", entry.source)
        }
        // output_uri conflict → the existing record wins; nothing
        // changed, so pruning and reloading would be wasted work.
        val inserted = db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (inserted == -1L) return
        pruneLocked(db)
        refreshLocked()
    }

    /**
     * Delete every record older than the newest [MAX_ENTRIES], using
     * the same ordering the history screen shows (newest completion
     * first). Callers hold this object's lock.
     */
    private fun pruneLocked(db: SQLiteDatabase) {
        db.execSQL(
            "DELETE FROM $TABLE WHERE rowid NOT IN " +
                "(SELECT rowid FROM $TABLE ORDER BY completed_at DESC, rowid DESC LIMIT $MAX_ENTRIES)",
        )
    }

    @Synchronized
    fun removeById(id: String) {
        val db = helper?.writableDatabase ?: return
        db.delete(TABLE, "id = ?", arrayOf(id))
        refreshLocked()
    }

    @Synchronized
    fun removeByUri(outputUri: String) {
        if (outputUri.isEmpty()) return
        val db = helper?.writableDatabase ?: return
        db.delete(TABLE, "output_uri = ?", arrayOf(outputUri))
        refreshLocked()
    }

    /** Callers hold this object's lock (init block or @Synchronized). */
    private fun refreshLocked() {
        val db = helper?.readableDatabase ?: return
        val list = mutableListOf<HistoryEntry>()
        db.query(
            TABLE,
            arrayOf(
                "id", "title", "page_url", "quality",
                "output_name", "output_uri", "size_bytes", "completed_at",
                "remux_method", "source",
            ),
            null, null, null, null,
            "completed_at DESC, rowid DESC",
            MAX_ENTRIES.toString(),
        ).use { c ->
            while (c.moveToNext()) {
                list += HistoryEntry(
                    id = c.getString(0),
                    title = c.getString(1),
                    pageUrl = c.getString(2),
                    quality = c.getString(3),
                    outputName = c.getString(4),
                    outputUri = c.getString(5),
                    sizeBytes = c.getLong(6),
                    completedAt = c.getLong(7),
                    remuxMethod = c.getString(8) ?: "",
                    source = c.getString(9) ?: SOURCE_WEB,
                )
            }
        }
        _entries.value = list
    }
}
