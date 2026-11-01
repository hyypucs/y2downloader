package com.hyypucs.y2downloader.hls

import kotlin.math.abs

/**
 * Estimates the total byte size of an HLS VOD download. Playlists
 * never declare byte counts, so the total starts as an extrapolation
 * from declared bandwidth (total EXTINF duration × BANDWIDTH / 8)
 * and is progressively replaced by the measured byte rate as
 * segments land: received bytes + remaining duration × (received
 * bytes ÷ received duration).
 *
 * The published value is damped so the UI number does not jump
 * around: changes under 1% are held back, and a downward revision is
 * applied gradually (at most 5% per publish) instead of dropping in
 * one step when the declared bandwidth turns out to overstate the
 * real rate. It also never reports less than the bytes already
 * received.
 */
class SizeEstimator(streams: List<Stream>) {

    /**
     * One rendition (video, or a separate audio playlist).
     * [declaredBandwidth] is bits/sec from EXT-X-STREAM-INF; a
     * separate audio rendition has no declared bandwidth in HLS, so
     * it stays 0 and joins the estimate once its measured rate is
     * known.
     */
    class Stream(
        val totalDuration: Double,
        val declaredBandwidth: Long,
    ) {
        var doneBytes: Long = 0
            private set
        var doneDuration: Double = 0.0
            private set

        fun add(bytes: Long, duration: Double) {
            doneBytes += bytes
            doneDuration += duration
        }

        fun estimate(): Long {
            if (doneBytes > 0 && doneDuration > 0.0) {
                val rate = doneBytes / doneDuration
                val remaining = (totalDuration - doneDuration).coerceAtLeast(0.0)
                return doneBytes + (remaining * rate).toLong()
            }
            if (declaredBandwidth > 0 && totalDuration > 0.0) {
                return (totalDuration * declaredBandwidth / 8.0).toLong()
            }
            return 0L
        }
    }

    private val streams = streams.toList()
    private var published: Long = 0L

    @Synchronized
    fun onSegmentDone(streamIndex: Int, bytes: Long, duration: Double) {
        streams.getOrNull(streamIndex)?.add(bytes, duration)
    }

    /** Current damped total estimate, or 0 while nothing is known. */
    @Synchronized
    fun currentEstimate(): Long {
        val received = streams.sumOf { it.doneBytes }
        val candidate = streams.sumOf { it.estimate() }.coerceAtLeast(received)
        if (candidate <= 0L) return published
        if (published == 0L) {
            published = candidate
            return published
        }
        val change = abs(candidate - published).toDouble() / published
        if (change < 0.01) return published
        published = if (candidate < published) {
            maxOf(candidate, (published * 0.95).toLong())
        } else {
            candidate
        }
        return published
    }
}
