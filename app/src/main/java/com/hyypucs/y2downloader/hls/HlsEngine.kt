package com.hyypucs.y2downloader.hls

import com.hyypucs.y2downloader.core.CronetHttp
import com.hyypucs.y2downloader.core.Http
import com.hyypucs.y2downloader.core.REMUX_FALLBACK
import com.hyypucs.y2downloader.core.REMUX_FFMPEG
import com.hyypucs.y2downloader.core.StreamInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsException(message: String) : Exception(message)

data class Variant(
    val bandwidth: Long,
    val height: Int,
    val url: String,
    val audioGroup: String?,
    val subtitleGroup: String? = null,
)

data class RawKey(val uri: String?, val ivHex: String?)

data class MediaPlaylist(
    val segments: List<String>,
    val keys: List<RawKey?>,
    val initSegment: String?,
    val totalDuration: Double,
    val endlist: Boolean,
    val mediaSequence: Long,
    /** Per-segment EXTINF durations, parallel to [segments] (0.0 if absent). */
    val durations: List<Double> = emptyList(),
)

private data class SegmentJob(
    val index: Int,
    val url: String,
    val keyBytes: ByteArray?,
    val iv: ByteArray?,
    val outFile: File,
    /** EXTINF duration of this segment, for total-size estimation. */
    val duration: Double = 0.0,
    /** Estimator stream slot: 0 = video, 1 = separate audio rendition. */
    val stream: Int = 0,
)

/**
 * HLS download engine: a Kotlin port of the web service's downloader.
 * Master → variant selection by quality cap → parallel segment
 * download with per-segment resume and AES-128 decryption → TS
 * concatenation → mp4 remux (stream copy, no re-encode).
 */
object HlsEngine {

    // ---------- playlist parsing ----------

    private fun resolve(base: String, ref: String): String =
        runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)

    private fun attr(line: String, name: String): String? {
        val m = Regex("""$name=("[^"]*"|[^,]*)""").find(line) ?: return null
        return m.groupValues[1].trim('"')
    }

    fun parseMaster(text: String, base: String): Pair<List<Variant>, Map<String, String>> {
        val variants = mutableListOf<Variant>()
        val audioGroups = mutableMapOf<String, String>()
        val lines = text.lines().map { it.trim() }
        for (i in lines.indices) {
            val ln = lines[i]
            if (ln.startsWith("#EXT-X-MEDIA:") && attr(ln, "TYPE") == "AUDIO") {
                val group = attr(ln, "GROUP-ID") ?: continue
                val uri = attr(ln, "URI") ?: continue
                val isDefault = attr(ln, "DEFAULT") == "YES"
                if (isDefault || group !in audioGroups) {
                    audioGroups[group] = resolve(base, uri)
                }
            } else if (ln.startsWith("#EXT-X-STREAM-INF:")) {
                val bw = attr(ln, "BANDWIDTH")?.toLongOrNull() ?: 0L
                val height = attr(ln, "RESOLUTION")
                    ?.substringAfter('x')?.toIntOrNull() ?: 0
                val audio = attr(ln, "AUDIO")
                val subtitles = attr(ln, "SUBTITLES")
                val urlLine = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                if (urlLine != null) {
                    variants.add(Variant(bw, height, resolve(base, urlLine), audio, subtitles))
                }
            }
        }
        return variants to audioGroups
    }

    /** Quality selection — same rules as the web service. */
    fun selectVariant(variants: List<Variant>, quality: String): Variant {
        val best = variants.maxByOrNull { it.bandwidth }!!
        if (quality == "best") return best
        val cap = quality.toIntOrNull() ?: return best
        val withH = variants.filter { it.height > 0 }
        if (withH.isEmpty()) return best
        val under = withH.filter { it.height <= cap }
        return if (under.isNotEmpty()) {
            under.maxWithOrNull(compareBy({ it.height }, { it.bandwidth }))!!
        } else {
            withH.minWithOrNull(compareBy({ it.height }, { -it.bandwidth }))!!
        }
    }

    fun parseMedia(text: String, base: String): MediaPlaylist {
        val segments = mutableListOf<String>()
        val keys = mutableListOf<RawKey?>()
        val durations = mutableListOf<Double>()
        var currentKey: RawKey? = null
        var initSegment: String? = null
        var total = 0.0
        var endlist = false
        var mediaSequence = 0L
        var pendingDuration = 0.0
        for (raw in text.lines()) {
            val ln = raw.trim()
            when {
                ln.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                    mediaSequence = ln.substringAfter(':').trim().toLongOrNull() ?: 0L
                ln.startsWith("#EXT-X-KEY:") -> {
                    currentKey = if (attr(ln, "METHOD") == "AES-128") {
                        RawKey(attr(ln, "URI")?.let { resolve(base, it) }, attr(ln, "IV"))
                    } else {
                        null
                    }
                }
                ln.startsWith("#EXT-X-MAP:") ->
                    initSegment = attr(ln, "URI")?.let { resolve(base, it) }
                ln.startsWith("#EXTINF:") -> {
                    pendingDuration =
                        ln.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                    total += pendingDuration
                }
                ln.startsWith("#EXT-X-ENDLIST") -> endlist = true
                ln.isNotEmpty() && !ln.startsWith("#") -> {
                    segments.add(resolve(base, ln))
                    keys.add(currentKey)
                    durations.add(pendingDuration)
                    pendingDuration = 0.0
                }
            }
        }
        return MediaPlaylist(segments, keys, initSegment, total, endlist, mediaSequence, durations)
    }

    // ---------- HTTP helpers ----------

    private suspend fun fetchBytes(url: String, info: StreamInfo): ByteArray {
        // Session-chain streams sit behind the TLS gate for their
        // whole lifetime — playlist, keys and segments all reset the
        // plain client — so Chrome's stack goes first for them and
        // the plain client is only the fallback.
        if (info.via == "session" && CronetHttp.available()) {
            try {
                return CronetHttp.get(url, CronetHttp.headers(info))
            } catch (e: CronetHttp.HttpStatusException) {
                throw HlsException("HTTP ${e.status}: $url")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Transport-level failure on Chrome's stack too:
                // fall through to the plain client below.
            }
        }
        try {
            return Http.client.newCall(Http.request(url, info)).execute().use { resp ->
                if (!resp.isSuccessful) throw HlsException("HTTP ${resp.code}: $url")
                resp.body?.bytes() ?: throw HlsException("빈 응답: $url")
            }
        } catch (e: java.io.IOException) {
            // Transport-level failure (reset/stall): some CDNs gate on
            // the TLS fingerprint and only let Chrome through — retry
            // once over Chrome's own stack when it is available.
            // Session-chain streams already went Cronet-first above.
            if (info.via == "session" || !CronetHttp.available()) throw e
            try {
                return CronetHttp.get(url, CronetHttp.headers(info))
            } catch (se: CronetHttp.HttpStatusException) {
                throw HlsException("HTTP ${se.status}: $url")
            }
        }
    }

    /**
     * One segment body into [part]. Session-chain streams go over
     * Chrome's stack first (same gate as [fetchBytes]); everything
     * else streams through the plain client, whose transport
     * failures the caller retries over Cronet.
     */
    private suspend fun fetchSegmentToFile(url: String, info: StreamInfo, part: File) {
        if (info.via == "session" && CronetHttp.available()) {
            try {
                CronetHttp.getToFile(url, CronetHttp.headers(info), part)
                return
            } catch (e: CronetHttp.HttpStatusException) {
                throw HlsException("HTTP ${e.status}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Chrome's stack failed at transport level: fall
                // through to the plain client once.
            }
        }
        Http.client.newCall(Http.request(url, info)).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw HlsException("HTTP ${resp.code}")
            }
            val body = resp.body
                ?: throw HlsException("빈 세그먼트")
            part.outputStream().use { out ->
                body.byteStream().copyTo(out, 256 * 1024)
            }
        }
    }

    private suspend fun fetchText(url: String, info: StreamInfo): String =
        fetchBytes(url, info).toString(Charsets.UTF_8)

    // ---------- crypto ----------

    private fun sequenceIv(sequence: Long): ByteArray {
        val iv = ByteArray(16)
        var v = sequence
        for (i in 15 downTo 8) {
            iv[i] = (v and 0xFF).toByte()
            v = v shr 8
        }
        return iv
    }

    private fun parseIv(hex: String): ByteArray {
        val h = hex.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    // ---------- download ----------

    /**
     * Download [info]'s stream into [workDir] and remux to output.mp4.
     * Segment files already present in [workDir] are reused (resume).
     * [onProgress] reports (doneSegments, totalSegments, bytes, bps,
     * estimatedTotalBytes) — the estimate is 0 while unknown.
     */
    suspend fun download(
        info: StreamInfo,
        quality: String,
        workDir: File,
        ffmpegPath: String? = null,
        isCanceled: () -> Boolean,
        onProgress: (Int, Int, Long, Double, Long) -> Unit,
        onRemuxMethod: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        workDir.mkdirs()
        val topText = fetchText(info.streamUrl, info)
        if (!topText.contains("#EXTM3U")) throw HlsException("HLS 재생목록 형식이 아닙니다")

        var videoUrl = info.streamUrl
        var audioUrl: String? = null
        var videoBandwidth = 0L
        var chosenVariant: Variant? = null
        if (topText.contains("#EXT-X-STREAM-INF")) {
            val (variants, audioGroups) = parseMaster(topText, info.streamUrl)
            if (variants.isEmpty()) throw HlsException("재생목록에서 화질 정보를 찾지 못했습니다")
            val chosen = selectVariant(variants, quality)
            chosenVariant = chosen
            videoUrl = chosen.url
            videoBandwidth = chosen.bandwidth
            audioUrl = chosen.audioGroup?.let { audioGroups[it] }
        }

        val videoMedia = parseMedia(
            if (videoUrl == info.streamUrl) topText else fetchText(videoUrl, info), videoUrl,
        )
        if (!videoMedia.endlist) throw HlsException("라이브 스트림은 지원하지 않습니다 (종료된 VOD만 가능)")
        if (videoMedia.segments.isEmpty()) throw HlsException("재생목록에 세그먼트가 없습니다")
        val audioMedia = audioUrl?.let { parseMedia(fetchText(it, info), it) }

        // Total-size estimation: the video rendition extrapolates
        // from its declared BANDWIDTH; a separate audio rendition
        // declares none in HLS and joins via its measured rate.
        val estimator = SizeEstimator(
            listOfNotNull(
                SizeEstimator.Stream(videoMedia.totalDuration, videoBandwidth),
                audioMedia?.let { SizeEstimator.Stream(it.totalDuration, 0L) },
            ),
        )

        // Storage guard on the real need, not a fixed floor: segments,
        // the concatenated .ts files and output.mp4 coexist, so peak
        // usage is ~3x the estimated final size, plus headroom.
        // Segments already on disk from a resumed run count toward
        // that peak, so only the shortfall is still needed.
        val estimatedTotal = estimator.currentEstimate()
        if (estimatedTotal > 0) {
            val free = android.os.StatFs(workDir.absolutePath).availableBytes
            val alreadyOnDisk = workDir.walkTopDown()
                .filter { it.isFile }.sumOf { it.length() }
            val needed = estimatedTotal * 3 + 256L * 1024 * 1024 - alreadyOnDisk
            if (needed > 0 && free < needed) {
                throw HlsException(
                    "저장 공간이 부족합니다 (약 %.1fGB 필요)".format(needed / 1e9),
                )
            }
        }

        // Resolve every referenced key once.
        val keyCache = mutableMapOf<String, ByteArray>()
        for (media in listOfNotNull(videoMedia, audioMedia)) {
            for (k in media.keys) {
                val uri = k?.uri ?: continue
                if (uri !in keyCache) {
                    // Plain endpoints return the raw 16-byte key; some
                    // wrap it in an obfuscated JSON envelope (see L7Key).
                    keyCache[uri] = L7Key.resolveKeyBytes(fetchBytes(uri, info))
                }
            }
        }

        fun jobsFor(media: MediaPlaylist, dirName: String, stream: Int): List<SegmentJob> {
            val dir = File(workDir, dirName).apply { mkdirs() }
            return media.segments.mapIndexed { idx, url ->
                val raw = media.keys.getOrNull(idx)
                SegmentJob(
                    index = idx,
                    url = url,
                    keyBytes = raw?.uri?.let { keyCache[it] },
                    iv = raw?.let { rk ->
                        rk.ivHex?.let { parseIv(it) }
                            ?: sequenceIv(media.mediaSequence + idx)
                    },
                    outFile = File(dir, "%06d.ts".format(idx)),
                    duration = media.durations.getOrElse(idx) { 0.0 },
                    stream = stream,
                )
            }
        }

        val videoJobs = jobsFor(videoMedia, "vseg", 0)
        val audioJobs = audioMedia?.let { jobsFor(it, "aseg", 1) } ?: emptyList()
        val allJobs = videoJobs + audioJobs
        val totalCount = allJobs.size

        var doneCount = 0
        var doneBytes = 0L
        var lastTime = System.nanoTime()
        var lastBytes = 0L
        var speed = 0.0
        val lock = Any()

        fun emitProgress() {
            val now = System.nanoTime()
            val dt = (now - lastTime) / 1e9
            if (dt >= 0.7) {
                speed = (doneBytes - lastBytes) / dt
                lastTime = now
                lastBytes = doneBytes
            }
            onProgress(doneCount, totalCount, doneBytes, speed, estimator.currentEstimate())
        }

        fun noteSegmentDone(job: SegmentJob) {
            doneCount++
            val len = job.outFile.length()
            doneBytes += len
            estimator.onSegmentDone(job.stream, len, job.duration)
            emitProgress()
        }

        // Publish the initial (declared-bandwidth) estimate up front
        // so the UI can show a total before the first segment lands.
        emitProgress()

        // Init segments (fMP4) are stored unencrypted, ahead of the data.
        suspend fun fetchInit(media: MediaPlaylist, name: String): File? {
            val uri = media.initSegment ?: return null
            val f = File(workDir, name)
            if (f.exists() && f.length() > 0) return f
            val tmp = File(f.path + ".tmp")
            try {
                tmp.writeBytes(fetchBytes(uri, info))
                if (!tmp.renameTo(f)) {
                    tmp.copyTo(f, overwrite = true)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            return f
        }
        val videoInit = fetchInit(videoMedia, "vinit.bin")
        val audioInit = audioMedia?.let { fetchInit(it, "ainit.bin") }

        val semaphore = Semaphore(10)
        coroutineScope {
            val deferred = allJobs.map { job ->
                async {
                    semaphore.withPermit {
                        if (isCanceled()) throw CancellationException("canceled")
                        if (job.outFile.exists() && job.outFile.length() > 0) {
                            synchronized(lock) { noteSegmentDone(job) }
                            return@async
                        }
                        var lastError: Exception? = null
                        for (attempt in 1..3) {
                            try {
                                val part = File(job.outFile.path + ".part")
                                try {
                                    fetchSegmentToFile(job.url, info, part)
                                } catch (e: java.io.IOException) {
                                    // Same TLS-gate fallback as fetchBytes:
                                    // segments come from the gated CDN too.
                                    // Session-chain streams already went
                                    // Cronet-first inside fetchSegmentToFile.
                                    if (info.via == "session" || !CronetHttp.available()) {
                                        throw e
                                    }
                                    part.delete()
                                    CronetHttp.getToFile(job.url, CronetHttp.headers(info), part)
                                }
                                var data = part.readBytes()
                                if (job.keyBytes != null && job.iv != null) {
                                    data = decrypt(data, job.keyBytes, job.iv)
                                }
                                // Atomic final write: a crash mid-write
                                // must not leave a truncated segment that
                                // the resume check above (exists && size>0)
                                // would treat as complete, silently
                                // corrupting the remuxed mp4.
                                val tmp = File(job.outFile.path + ".tmp")
                                try {
                                    tmp.outputStream().use { it.write(data) }
                                    if (!tmp.renameTo(job.outFile)) {
                                        job.outFile.outputStream().use { os ->
                                            tmp.inputStream().use { it.copyTo(os) }
                                        }
                                        tmp.delete()
                                    }
                                } finally {
                                    if (tmp.exists()) tmp.delete()
                                }
                                part.delete()
                                lastError = null
                                break
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                lastError = e
                                if (attempt < 3) delay(600L * attempt)
                            }
                        }
                        if (lastError != null) {
                            val streamLabel = if (job.stream == 0) "영상" else "음성"
                            val streamTotal =
                                if (job.stream == 0) videoJobs.size else audioJobs.size
                            throw HlsException(
                                "세그먼트 $streamLabel ${job.index + 1}/$streamTotal 다운로드 실패: " +
                                    (lastError.message ?: "네트워크 오류"),
                            )
                        }
                        synchronized(lock) { noteSegmentDone(job) }
                    }
                }
            }
            deferred.awaitAll()
        }
        if (isCanceled()) throw CancellationException("canceled")

        // Concatenate video (init + segments) and audio.
        fun concat(init: File?, jobs: List<SegmentJob>, out: File): File {
            out.outputStream().use { os ->
                init?.inputStream()?.use { it.copyTo(os, 256 * 1024) }
                for (job in jobs) {
                    job.outFile.inputStream().use { it.copyTo(os, 256 * 1024) }
                }
            }
            return out
        }
        val videoTs = concat(videoInit, videoJobs, File(workDir, "video.ts"))
        val audioTs = if (audioJobs.isNotEmpty()) {
            concat(audioInit, audioJobs, File(workDir, "audio.ts"))
        } else {
            null
        }

        val outMp4 = File(workDir, "output.mp4")
        onRemuxMethod(remux(videoTs, audioTs, outMp4, ffmpegPath, isCanceled))

        // Download subtitles if present in master playlist
        downloadSubtitlesIfPresent(topText, info, chosenVariant, workDir)

        outMp4
    }

    /**
     * ffmpeg (-c copy) first: its mp4 muxer rebuilds timestamps and
     * writes proper AAC codec config, which the MediaMuxer path got
     * wrong on B-frame TS sources. Any ffmpeg failure falls back to
     * the legacy [Remuxer]; the ffmpeg reason stays visible in the
     * log, and in the thrown error when the fallback fails too.
     *
     * Returns which path produced the file ([REMUX_FFMPEG] or
     * [REMUX_FALLBACK]) so the caller can record it on the task —
     * a fallback result must never look identical to a clean one,
     * because the fallback is known to produce silent mp4s.
     */
    private fun remux(
        videoTs: File,
        audioTs: File?,
        outMp4: File,
        ffmpegPath: String?,
        isCanceled: () -> Boolean,
    ): String {
        if (ffmpegPath == null) {
            Remuxer.remux(videoTs, audioTs, outMp4)
            return REMUX_FALLBACK
        }
        try {
            FfmpegRemuxer.remux(ffmpegPath, videoTs, audioTs, outMp4, isCanceled)
            return REMUX_FFMPEG
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(
                "HlsEngine",
                "ffmpeg remux 실패, MediaMuxer로 폴백: ${e.message}",
            )
            outMp4.delete()
            try {
                Remuxer.remux(videoTs, audioTs, outMp4)
            } catch (fallback: Exception) {
                throw HlsException(
                    "변환 실패 — ffmpeg: ${e.message} / 폴백: ${fallback.message}",
                )
            }
            return REMUX_FALLBACK
        }
    }

    private suspend fun downloadSubtitlesIfPresent(
        topText: String,
        info: StreamInfo,
        chosenVariant: Variant?,
        workDir: File,
    ) {
        val allTracks = SubtitleDownloader.parseSubtitles(topText, info.streamUrl)
        if (allTracks.isEmpty()) return
        val targetTracks = if (chosenVariant?.subtitleGroup != null) {
            val matching = allTracks.filter { it.groupId == chosenVariant.subtitleGroup }
            if (matching.isNotEmpty()) matching else allTracks
        } else {
            allTracks
        }
        val subDir = File(workDir, "subtitles").apply { mkdirs() }
        for ((idx, track) in targetTracks.withIndex()) {
            // \w is ASCII-only and mangled non-ASCII track names
            // (e.g. "한국어" -> "___"); keep unicode letters/digits.
            val safeName = (track.language ?: track.name)
                .replace(Regex("""[^\p{L}\p{N}\-_]"""), "_")
                .ifEmpty { "track" }
            val subFile = File(subDir, "sub_${idx}_${safeName}.srt")
            SubtitleDownloader.downloadTrackAsSrt(track, subFile) { url ->
                fetchText(url, info)
            }
        }
    }
}
