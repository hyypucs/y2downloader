package com.hyypucs.y2downloader.hls

import java.io.File
import java.net.URI

data class SubtitleTrack(
    val groupId: String,
    val name: String,
    val language: String?,
    val isDefault: Boolean,
    val isAutoSelect: Boolean,
    val url: String,
)

data class Cue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

/**
 * Downloads HLS WebVTT subtitle segments, syncs timestamps with
 * X-TIMESTAMP-MAP, and converts them to SRT sidecar format (.srt).
 */
object SubtitleDownloader {

    private const val MAX_SEGMENTS = 5000

    private fun resolve(base: String, ref: String): String =
        runCatching { URI(base).resolve(ref).toString() }.getOrDefault(ref)

    private fun attr(line: String, name: String): String? {
        val m = Regex("""$name=("[^"]*"|[^,]*)""").find(line) ?: return null
        return m.groupValues[1].trim('"')
    }

    /**
     * Parses #EXT-X-MEDIA:TYPE=SUBTITLES tags from master playlist.
     */
    fun parseSubtitles(text: String, base: String): List<SubtitleTrack> {
        val tracks = mutableListOf<SubtitleTrack>()
        for (raw in text.lines()) {
            val ln = raw.trim()
            if (ln.startsWith("#EXT-X-MEDIA:") && attr(ln, "TYPE") == "SUBTITLES") {
                val group = attr(ln, "GROUP-ID") ?: continue
                val uri = attr(ln, "URI") ?: continue
                val name = attr(ln, "NAME") ?: group
                val lang = attr(ln, "LANGUAGE")
                val isDefault = attr(ln, "DEFAULT") == "YES"
                val isAutoSelect = attr(ln, "AUTOSELECT") == "YES"
                tracks.add(
                    SubtitleTrack(
                        groupId = group,
                        name = name,
                        language = lang,
                        isDefault = isDefault,
                        isAutoSelect = isAutoSelect,
                        url = resolve(base, uri),
                    )
                )
            }
        }
        return tracks
    }

    /**
     * Parses time string (HH:MM:SS.mmm or MM:SS.mmm) into milliseconds.
     */
    fun parseTimestampMs(timeStr: String): Long {
        val clean = timeStr.trim().replace(',', '.')
        val parts = clean.split(':')
        var hours = 0L
        val minutes: Long
        val seconds: Double
        if (parts.size == 3) {
            hours = parts[0].toLongOrNull() ?: 0L
            minutes = parts[1].toLongOrNull() ?: 0L
            seconds = parts[2].toDoubleOrNull() ?: 0.0
        } else if (parts.size == 2) {
            minutes = parts[0].toLongOrNull() ?: 0L
            seconds = parts[1].toDoubleOrNull() ?: 0.0
        } else {
            return 0L
        }
        return (hours * 3600_000L) + (minutes * 60_000L) + (seconds * 1000.0).toLong()
    }

    /**
     * Formats milliseconds into SRT time format: HH:mm:ss,SSS
     */
    fun formatSrtTime(ms: Long): String {
        val nonNeg = if (ms < 0) 0L else ms
        val hours = nonNeg / 3600_000L
        val minutes = (nonNeg % 3600_000L) / 60_000L
        val seconds = (nonNeg % 60_000L) / 1000L
        val millis = nonNeg % 1000L
        return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
    }

    /**
     * Extracts MPEGTS and LOCAL timestamps from X-TIMESTAMP-MAP header line.
     * E.g.: X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000
     * Returns sync offset in milliseconds: (mpegTs / 90) - localMs
     */
    fun parseTimestampMapOffset(line: String): Long {
        val mpegMatch = Regex("""MPEGTS:(\d+)""").find(line)
        val localMatch = Regex("""LOCAL:([0-9:.]+)""").find(line)
        if (mpegMatch != null) {
            val mpegTs = mpegMatch.groupValues[1].toLongOrNull() ?: 0L
            val localMs = localMatch?.let { parseTimestampMs(it.groupValues[1]) } ?: 0L
            return (mpegTs / 90L) - localMs
        }
        return 0L
    }

    // Only things that actually look like WebVTT markup: a letter-led
    // tag (<c…>, <v …>, <b>, </i>…) or a karaoke timestamp tag
    // (<00:00:01.000>). A blanket <[^>]*> would eat legitimate text
    // such as "x < 10 and y > 20" or arrows "<- … ->".
    private val TAG_RE = Regex("""<\/?[a-zA-Z][^>]*>|<\d+:\d{2}(?::\d{2})?\.\d{3}>""")

    /**
     * SRT has no inline markup: drop WebVTT tags (cue classes, voices,
     * bold…) and resolve the common HTML entities. Tags are stripped
     * BEFORE unescaping so an escaped "&lt;c&gt;" survives as text.
     */
    private fun cleanCueText(line: String): String =
        TAG_RE.replace(line, "")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .trim()

    /**
     * Parses a WebVTT segment into Cue list, applying X-TIMESTAMP-MAP offset if present.
     */
    fun parseVttSegment(body: String): List<Cue> {
        val lines = body.lines().map { it.trimEnd() }
        var offsetMs = 0L
        val cues = mutableListOf<Cue>()

        val timeRegex = Regex("""^([0-9:.]+)\s+-->\s+([0-9:.]+)(.*)""")
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("X-TIMESTAMP-MAP=")) {
                offsetMs = parseTimestampMapOffset(line)
                i++
                continue
            }
            val match = timeRegex.find(line)
            if (match != null) {
                val start = parseTimestampMs(match.groupValues[1]) + offsetMs
                val end = parseTimestampMs(match.groupValues[2]) + offsetMs
                val textLines = mutableListOf<String>()
                i++
                while (i < lines.size && lines[i].trim().isNotEmpty()) {
                    val cleaned = cleanCueText(lines[i].trim())
                    if (cleaned.isNotEmpty()) textLines.add(cleaned)
                    i++
                }
                cues.add(Cue(start, end, textLines.joinToString("\n")))
            } else {
                i++
            }
        }
        return cues
    }

    /** Raw X-TIMESTAMP-MAP offset of one segment body (0 if absent). */
    fun segmentOffsetMs(body: String): Long {
        for (raw in body.lines()) {
            val ln = raw.trim()
            if (ln.startsWith("X-TIMESTAMP-MAP=")) {
                return parseTimestampMapOffset(ln)
            }
        }
        return 0L
    }

    /**
     * Converts a collection of segment WebVTT bodies into a sorted, synchronized SRT string.
     */
    fun convertSegmentsToSrt(segmentBodies: List<String>): String {
        // The MPEG-TS clock behind X-TIMESTAMP-MAP starts at a nonzero
        // base (900000 = 10 s is conventional) while the remuxed mp4
        // starts at 0 (ffmpeg without -copyts, and the MediaMuxer
        // fallback rebases to the first sample). Applying raw offsets
        // would land every cue late by that base, so normalize all
        // cues against the FIRST segment's raw offset.
        val baseOffset = segmentBodies.firstOrNull()?.let { segmentOffsetMs(it) } ?: 0L
        val allCues = mutableListOf<Cue>()
        for (body in segmentBodies) {
            for (cue in parseVttSegment(body)) {
                allCues.add(
                    Cue(
                        maxOf(0L, cue.startMs - baseOffset),
                        maxOf(0L, cue.endMs - baseOffset),
                        cue.text,
                    )
                )
            }
        }
        val sortedCues = allCues.sortedBy { it.startMs }
        // Segment windows can overlap, and rolling captions repeat the
        // previous cue with an extended window: widen a repeated cue
        // to the union of both windows instead of printing it twice
        // (an exact duplicate is just the degenerate case of that).
        val deduped = mutableListOf<Cue>()
        for (cue in sortedCues) {
            if (cue.text.isEmpty()) continue
            val last = deduped.lastOrNull()
            // Strict overlap only: windows that merely touch
            // (start == previous end) are back-to-back utterances of
            // the same text (e.g. two short "네" replies), not a
            // rolling-caption repeat, and must stay separate.
            if (last != null && last.text == cue.text &&
                cue.startMs < last.endMs && last.startMs < cue.endMs
            ) {
                deduped[deduped.lastIndex] = Cue(
                    minOf(last.startMs, cue.startMs),
                    maxOf(last.endMs, cue.endMs),
                    last.text,
                )
                continue
            }
            deduped.add(cue)
        }
        val sb = StringBuilder()
        var index = 1
        for (cue in deduped) {
            sb.append(index).append("\n")
            sb.append(formatSrtTime(cue.startMs)).append(" --> ").append(formatSrtTime(cue.endMs)).append("\n")
            sb.append(cue.text).append("\n\n")
            index++
        }
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * Downloads all segments for a subtitle track playlist and saves as a synchronized .srt file.
     */
    suspend fun downloadTrackAsSrt(
        track: SubtitleTrack,
        outFile: File,
        fetchText: suspend (String) -> String,
    ): Boolean {
        try {
            val playlistText = fetchText(track.url)
            val bodies = mutableListOf<String>()
            // Dispatch on the document signature at the head of the
            // body (a substring search would misread a VTT whose cue
            // text mentions "#EXTM3U", or an HTML error page whose
            // comments contain "-->").
            val head = playlistText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            if (head.startsWith("WEBVTT")) {
                // The rendition URI points at a WebVTT file itself
                // (legal HLS) rather than a playlist of segments —
                // its own lines are cues, not segment URLs.
                if (!playlistText.contains("-->")) return false
                bodies.add(playlistText)
            } else if (head.startsWith("#EXTM3U")) {
                val segmentUrls = mutableListOf<String>()
                for (ln in playlistText.lines()) {
                    val t = ln.trim()
                    if (t.isNotEmpty() && !t.startsWith("#")) {
                        segmentUrls.add(resolve(track.url, t))
                    }
                }
                if (segmentUrls.isEmpty()) return false
                for (segUrl in segmentUrls.take(MAX_SEGMENTS)) {
                    bodies.add(fetchText(segUrl))
                }
            } else {
                return false
            }
            val srtContent = convertSegmentsToSrt(bodies)
            if (!srtContent.contains("-->")) {
                // Nothing parseable (e.g. AES-encrypted segments, which
                // this path does not decrypt): report failure instead
                // of saving an empty sidecar that looks like success.
                return false
            }
            outFile.writeText(srtContent, Charsets.UTF_8)
            return true
        } catch (e: Exception) {
            android.util.Log.w("SubtitleDownloader", "Failed to download subtitle track: ${track.name}", e)
            return false
        }
    }
}
