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
 * unchanged. No resume: a failed attempt starts over (these files
 * are small next to HLS titles, and a stale partial must never be
 * mistaken for a whole file).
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
        if (part.exists()) part.delete()
        if (out.exists()) out.delete()
        try {
            Http.client.newCall(Http.request(info.streamUrl, info)).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw HlsException("파일을 열 수 없습니다 (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw HlsException("빈 응답이 왔습니다")
                val total = body.contentLength()
                var read = 0L
                var bps = 0.0
                var lastAt = System.currentTimeMillis()
                var lastBytes = 0L
                part.outputStream().buffered().use { sink ->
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
        } catch (e: CancellationException) {
            part.delete()
            throw e
        } catch (e: HlsException) {
            part.delete()
            throw e
        } catch (e: IOException) {
            part.delete()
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
