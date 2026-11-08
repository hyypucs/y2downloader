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
                    textLines.add(lines[i].trim())
                    i++
                }
                cues.add(Cue(start, end, textLines.joinToString("\n")))
            } else {
                i++
            }
        }
        return cues
    }

    /**
     * Converts a collection of segment WebVTT bodies into a sorted, synchronized SRT string.
     */
    fun convertSegmentsToSrt(segmentBodies: List<String>): String {
        val allCues = mutableListOf<Cue>()
        for (body in segmentBodies) {
            allCues.addAll(parseVttSegment(body))
        }
        val sortedCues = allCues.sortedBy { it.startMs }
        val sb = StringBuilder()
        var index = 1
        for (cue in sortedCues) {
            if (cue.text.isEmpty()) continue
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
            val lines = playlistText.lines().map { it.trim() }
            val segmentUrls = mutableListOf<String>()
            for (ln in lines) {
                if (ln.isNotEmpty() && !ln.startsWith("#")) {
                    segmentUrls.add(resolve(track.url, ln))
                }
            }
            if (segmentUrls.isEmpty()) return false

            val bodies = mutableListOf<String>()
            for (segUrl in segmentUrls) {
                bodies.add(fetchText(segUrl))
            }
            val srtContent = convertSegmentsToSrt(bodies)
            outFile.writeText(srtContent, Charsets.UTF_8)
            return true
        } catch (e: Exception) {
            android.util.Log.w("SubtitleDownloader", "Failed to download subtitle track: ${track.name}", e)
            return false
        }
    }
}
