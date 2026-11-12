package com.hyypucs.y2downloader.core

import com.hyypucs.y2downloader.hls.HlsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Streams a complete media file (a progressive mp4) straight to
 * disk — the counterpart of the HLS engine for direct-file streams
 * (X/twimg videos). Progress follows the HlsEngine callback shape:
 * (done, total, bytes, bps, totalBytes) with done/total in permille
 * of the Content-Length, so the service's progress UI works
 * unchanged. Resume: a leftover .part file is continued with a Range
 * request when the server answers 206 (a 200 restarts from zero);
 * the .part is only renamed to the final name once complete, so a
 * partial is never mistaken for a whole file.
 */
object DirectDownloader {

    suspend fun download(
        info: StreamInfo,
        workDir: File,
        isCanceled: () -> Boolean,
        onProgress: (Int, Int, Long, Double, Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val part = File(workDir, "download.part")
        val out = File(workDir, "video.mp4")
        if (out.exists()) out.delete()
        // Keep a previous partial file and ask for the remaining range.
        val resumeFrom = if (part.exists()) part.length() else 0L
        try {
            val request = Http.request(info.streamUrl, info).newBuilder().apply {
                if (resumeFrom > 0) header("Range", "bytes=$resumeFrom-")
            }.build()
            Http.client.newCall(request).execute().use { resp ->
                if (resumeFrom > 0 && resp.code == 416) {
                    // The saved .part already reaches the end the
                    // server knows (a previous run fetched it whole
                    // but died before the rename). Keeping it would
                    // fail every retry the same way, so drop it; the
                    // next attempt starts clean.
                    part.delete()
                    throw HlsException("이어받을 구간이 없어 처음부터 다시 받아야 합니다")
                }
                if (!resp.isSuccessful) {
                    throw HlsException("파일을 열 수 없습니다 (HTTP ${resp.code})")
                }
                val appending = resumeFrom > 0 && resp.code == 206
                if (resumeFrom > 0 && !appending) {
                    // The server ignored Range: restart from scratch.
                    part.delete()
                }
                val body = resp.body ?: throw HlsException("빈 응답이 왔습니다")
                val len = body.contentLength()
                // A 206 without Content-Length (chunked) has no known
                // total; progress then reports bytes only.
                val total = when {
                    appending && len >= 0 -> resumeFrom + len
                    appending -> -1L
                    else -> len
                }
                // Storage guard on the bytes still to be written: the
                // resumed prefix already occupies its share of disk,
                // so it must not be charged against free space again.
                val remaining = if (appending) len else total
                if (remaining > 0) {
                    val needed = remaining + 256L * 1024 * 1024
                    val free = android.os.StatFs(workDir.absolutePath).availableBytes
                    if (free < needed) {
                        throw HlsException(
                            "저장 공간이 부족합니다 (약 %.1fGB 필요)".format(needed / 1e9),
                        )
                    }
                }
                var read = if (appending) resumeFrom else 0L
                var bps = 0.0
                var lastAt = System.currentTimeMillis()
                var lastBytes = 0L
                java.io.FileOutputStream(part, appending).buffered().use { sink ->
                    body.byteStream().use { ins ->
                        val buf = ByteArray(256 * 1024)
                        while (true) {
                            if (isCanceled()) throw CancellationException("canceled")
                            val n = ins.read(buf)
                            if (n < 0) break
                            sink.write(buf, 0, n)
                            read += n
                            val now = System.currentTimeMillis()
                            if (now - lastAt >= 250) {
                                val dt = (now - lastAt) / 1000.0
                                if (dt > 0) {
                                    bps = 0.6 * bps + 0.4 * ((read - lastBytes) / dt)
                                }
                                lastAt = now
                                lastBytes = read
                                report(onProgress, read, total, bps, final = false)
                            }
                        }
                    }
                }
                if (total > 0 && read != total) {
                    throw HlsException("전송이 중간에 끊겼습니다 ($read/$total bytes)")
                }
                report(onProgress, read, total, bps, final = true)
            }
        // The .part file is kept on failure/cancel so the next
        // attempt resumes from it via the Range request above.
        } catch (e: CancellationException) {
            throw e
        } catch (e: HlsException) {
            throw e
        } catch (e: IOException) {
            throw HlsException("다운로드 실패: ${e.message ?: "네트워크 오류"}")
        }
        if (!part.renameTo(out)) {
            part.copyTo(out, overwrite = true)
            part.delete()
        }
        out
    }

    /**
     * Permille progress while streaming (never a full 1000 until the
     * stream actually closed, so the UI does not flash "변환 중"
     * for a file that needs no conversion); unknown length reports
     * bytes only (done/total 0).
     */
    private fun report(
        onProgress: (Int, Int, Long, Double, Long) -> Unit,
        read: Long,
        total: Long,
        bps: Double,
        final: Boolean,
    ) {
        if (total > 0) {
            val permille = (read * 1000 / total).toInt()
            onProgress(
                if (final) 1000 else minOf(permille, 999),
                1000, read, bps, total,
            )
        } else {
            onProgress(0, 0, read, bps, 0)
        }
    }
}
