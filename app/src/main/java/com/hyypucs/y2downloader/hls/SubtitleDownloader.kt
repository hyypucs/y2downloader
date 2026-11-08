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

/**
 * Downloads and converts HLS subtitle playlists (WebVTT segments)
 * into a single unified .vtt subtitle file.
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
     * Combines multiple WebVTT segment bodies into a single clean WebVTT body.
     */
    fun combineVttSegments(segmentBodies: List<String>): String {
        val sb = java.lang.StringBuilder()
        sb.append("WEBVTT\n\n")

        for (body in segmentBodies) {
            val lines = body.lines()
            var skippingHeader = true
            for (line in lines) {
                val trimmed = line.trim()
                if (skippingHeader) {
                    if (trimmed.startsWith("WEBVTT") ||
                        trimmed.startsWith("X-TIMESTAMP-MAP") ||
                        trimmed.isEmpty()
                    ) {
                        continue
                    }
                    skippingHeader = false
                }
                sb.append(line).append("\n")
            }
            if (!sb.endsWith("\n\n")) {
                sb.append("\n")
            }
        }
        return sb.toString().trimEnd() + "\n"
    }

    /**
     * Downloads all segments for a subtitle track playlist and saves as a single .vtt file.
     */
    suspend fun downloadTrack(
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
            val combined = combineVttSegments(bodies)
            outFile.writeText(combined, Charsets.UTF_8)
            return true
        } catch (e: Exception) {
            android.util.Log.w("SubtitleDownloader", "Failed to download subtitle track: ${track.name}", e)
            return false
        }
    }
}
