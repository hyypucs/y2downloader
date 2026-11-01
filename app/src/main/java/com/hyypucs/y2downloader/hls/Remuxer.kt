package com.hyypucs.y2downloader.hls

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * Stream-copy remux of (f)MP4/TS segment concatenations into an mp4
 * container using only platform APIs — no re-encoding, so a 2.6GB
 * feature finishes in seconds and stays bit-exact.
 *
 * Fallback only: [FfmpegRemuxer] is the primary path (this muxer
 * forces monotonic PTS and copies audio codec config verbatim, which
 * broke sound/picture smoothness on B-frame TS sources).
 */
object Remuxer {

    private class Side(
        val extractor: MediaExtractor,
        val outTrack: Int,
        val buffer: ByteBuffer,
    ) {
        var size: Int = -1
        var timeUs: Long = 0
        var lastWrittenUs: Long = -1
        val info = android.media.MediaCodec.BufferInfo()

        fun readNext() {
            size = extractor.readSampleData(buffer, 0)
            if (size >= 0) timeUs = extractor.sampleTime
        }
    }

    private fun findTrack(ex: MediaExtractor, prefix: String): Pair<Int, MediaFormat>? {
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i to fmt
        }
        return null
    }

    private fun bufferFor(fmt: MediaFormat): ByteBuffer {
        val maxInput = if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        } else {
            0
        }
        return ByteBuffer.allocate(maxOf(maxInput, 2 * 1024 * 1024))
    }

    /**
     * Remux [videoFile] (plus a separate [audioFile] when the HLS
     * stream carried a distinct audio rendition) into [outFile].
     * When [audioFile] is null, an audio track embedded in
     * [videoFile] is used if present.
     */
    fun remux(videoFile: File, audioFile: File?, outFile: File) {
        val vEx = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
        val (vTrack, vFmt) = findTrack(vEx, "video/")
            ?: throw HlsException("영상 트랙을 찾지 못했습니다 (지원하지 않는 형식일 수 있습니다)")
        vEx.selectTrack(vTrack)

        var aEx: MediaExtractor? = null
        var aFmt: MediaFormat? = null
        if (audioFile != null) {
            val ex = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
            val found = findTrack(ex, "audio/")
            if (found != null) {
                ex.selectTrack(found.first)
                aEx = ex
                aFmt = found.second
            } else {
                ex.release()
            }
        } else {
            val found = findTrack(vEx, "audio/")
            if (found != null) {
                // A MediaExtractor has a single read cursor, so the
                // embedded audio track gets its own extractor instance
                // over the same file.
                val ex = MediaExtractor().apply { setDataSource(videoFile.absolutePath) }
                ex.selectTrack(found.first)
                aEx = ex
                aFmt = found.second
            }
        }

        val muxer = MediaMuxer(
            outFile.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        )
        try {
            val vOut = muxer.addTrack(vFmt)
            val aOut = if (aFmt != null) muxer.addTrack(aFmt) else -1
            muxer.start()

            val vSide = Side(vEx, vOut, bufferFor(vFmt))
            vSide.readNext()
            val aSide = aEx?.let { Side(it, aOut, bufferFor(aFmt!!)).apply { readNext() } }

            // Normalize timestamps: both tracks shift by the earliest
            // first-sample time so the mp4 starts at zero.
            var offset = Long.MAX_VALUE
            if (vSide.size >= 0) offset = minOf(offset, vSide.timeUs)
            if (aSide != null && aSide.size >= 0) offset = minOf(offset, aSide.timeUs)
            if (offset == Long.MAX_VALUE) throw HlsException("샘플이 없는 스트림입니다")
            if (offset < 0) offset = 0

            while (vSide.size >= 0 || (aSide != null && aSide.size >= 0)) {
                val pickVideo = when {
                    aSide == null || aSide.size < 0 -> true
                    vSide.size < 0 -> false
                    else -> vSide.timeUs <= aSide.timeUs
                }
                val side = if (pickVideo) vSide else aSide!!
                var pts = side.timeUs - offset
                if (pts < 0) pts = 0
                if (pts <= side.lastWrittenUs && side.lastWrittenUs >= 0) {
                    pts = side.lastWrittenUs + 1
                }
                side.info.offset = 0
                side.info.size = side.size
                side.info.presentationTimeUs = pts
                side.info.flags = side.extractor.sampleFlags
                side.buffer.position(0)
                side.buffer.limit(side.size)
                muxer.writeSampleData(side.outTrack, side.buffer, side.info)
                side.lastWrittenUs = pts
                side.extractor.advance()
                side.readNext()
            }
            muxer.stop()
        } finally {
            runCatching { muxer.release() }
            vEx.release()
            aEx?.release()
        }
    }
}
