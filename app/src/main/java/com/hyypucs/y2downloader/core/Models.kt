package com.hyypucs.y2downloader.core

/** Lifecycle of one download task, mirroring the web service's states. */
enum class TaskPhase {
    QUEUED,       // created, waiting for extraction
    EXTRACTING,   // page is being probed in the WebView
    DOWNLOADING,  // HLS segments are being downloaded
    CONVERTING,   // segments are being remuxed into an mp4
    COMPLETED,
    FAILED,
    CANCELED,
}

data class DownloadTask(
    val id: String,
    val pageUrl: String,
    /** "best" | "1080" | "720" | "480" */
    val quality: String = "best",
    val title: String = "",
    val phase: TaskPhase = TaskPhase.QUEUED,
    /** 0..1 overall progress (count-based during segment download). */
    val progress: Double = 0.0,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val speedBps: Double = 0.0,
    /** Human-readable extraction detail, e.g. "플레이어 여는 중…". */
    val detail: String = "",
    val streamUrl: String = "",
    val outputName: String = "",
    /**
     * How output.mp4 was remuxed: [REMUX_FFMPEG] or [REMUX_FALLBACK]
     * (legacy MediaMuxer after an ffmpeg failure). Empty until the
     * conversion ran. Surfaced in the UI so a fallback conversion is
     * never mistaken for a clean ffmpeg one.
     */
    val remuxMethod: String = "",
    /** MediaStore content URI of the finished mp4 (COMPLETED only). */
    val outputUri: String = "",
    val error: String = "",
    val createdAt: Long = System.currentTimeMillis(),
) {
    val isActive: Boolean
        get() = phase == TaskPhase.EXTRACTING || phase == TaskPhase.DOWNLOADING ||
            phase == TaskPhase.CONVERTING || phase == TaskPhase.QUEUED
}

/** Remux method tags recorded on [DownloadTask.remuxMethod]. */
const val REMUX_FFMPEG = "ffmpeg"
const val REMUX_FALLBACK = "fallback"

/** A stream located on a page, with everything the downloader needs to fetch it. */
data class StreamInfo(
    val streamUrl: String,
    val title: String,
    val referer: String,
    val cookie: String,
    val userAgent: String,
    val isDash: Boolean = false,
    /** Which extractor stage found it: "direct" | "static" | "webview" | "session" | "x". */
    val via: String = "",
    /**
     * The stream URL is a complete file (a progressive mp4), not a
     * playlist: the service streams it straight to disk — no segment
     * download, no remux. Set by the X extractor for twimg mp4s.
     */
    val directFile: Boolean = false,
)
