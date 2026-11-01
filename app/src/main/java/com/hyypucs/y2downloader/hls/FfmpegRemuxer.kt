package com.hyypucs.y2downloader.hls

import android.content.Context
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Stream-copy remux through the bundled ffmpeg binary
 * (jniLibs/arm64-v8a/libffmpeg_exec.so — ffmpeg 6.1.2 release
 * source cross-built in-house with Android NDK r27c / clang 18
 * for arm64-v8a, API 29: a bionic-linked standalone PIE,
 * interpreter /system/bin/linker64, DT_NEEDED only libc/libm/
 * libdl. Minimal stream-copy component set — mpegts/mov
 * demuxers, mp4 muxer, file/pipe protocols, h264/hevc/aac
 * parsers + decoders (decoders are needed so find_stream_info
 * can complete codec parameters for stream copy), the
 * aac_adtstoasc bsf, no external libraries — 2.8 MB total.
 * The x86_64 host build with the identical component set
 * converted muxed-TS and split audio/video-TS samples
 * end-to-end with the audio stream intact, verified
 * 2026-11-01; the arm64 artifact itself was verified by
 * ELF/INTERP inspection, as no qemu-aarch64 is available here.)
 *
 * Build history: the first bundled binary (johnvansickle 7.0.2)
 * segfaulted (rc=139) on real-world MPEG-TS inputs — reproduced
 * with its x86_64 sibling on an actual hoohootv capture, and the
 * 5.1.1/6.0.1 johnvansickle builds died the same way, so the whole
 * family was dropped. Its replacement, the mwader/static-ffmpeg
 * 6.1.1 (Alpine/musl static-PIE), ran under adb shell but died
 * instantly inside the app sandbox with rc=159 (SIGSYS — the
 * app seccomp profile kills the musl/OpenMP syscall patterns),
 * which is why the current binary is bionic-linked instead of
 * musl-static: same libc family the sandbox is built for.
 *
 * Why not MediaMuxer (the legacy [Remuxer]): on B-frame TS sources it
 * wrote forced-monotonic PTS (+1µs clamps) and copied the audio codec
 * config verbatim, which produced mp4s with juddering picture and no
 * sound on real devices. ffmpeg's mp4 muxer rebuilds timestamps from
 * DTS and writes proper AAC config (aac_adtstoasc), the same path the
 * web service uses. The binary ships as a "library" so the installer
 * extracts it into nativeLibraryDir, the one place an app may exec
 * files from under targetSdk 35's W^X rules.
 */
object FfmpegRemuxer {

    private const val LIB_NAME = "libffmpeg_exec.so"
    private const val OUTPUT_TAIL_CHARS = 500

    /**
     * Absolute path of the bundled ffmpeg executable, or null when this
     * device's ABI has no bundled binary (arm64-v8a only) or the file
     * was not extracted — callers then fall back to [Remuxer].
     */
    fun bundledPath(context: Context): String? {
        val f = File(context.applicationInfo.nativeLibraryDir, LIB_NAME)
        return if (f.exists()) f.absolutePath else null
    }

    /**
     * Pure command assembly (no Android APIs beyond [File] paths) so it
     * can be unit-checked off-device. Mirrors the web service's remux:
     * `-c copy` plus faststart; ADTS→ASC conversion for TS-carried AAC.
     * The single-input audio map is optional (`?`) because a video-only
     * stream must not fail the remux.
     */
    fun buildCommand(
        ffmpegPath: String,
        videoFile: File,
        audioFile: File?,
        outFile: File,
    ): List<String> {
        val cmd = mutableListOf(
            ffmpegPath, "-nostdin", "-y",
            "-i", videoFile.absolutePath,
        )
        if (audioFile != null) {
            cmd += listOf("-i", audioFile.absolutePath)
        }
        cmd += listOf("-map", "0:v:0")
        cmd += if (audioFile != null) {
            listOf("-map", "1:a:0")
        } else {
            listOf("-map", "0:a:0?")
        }
        cmd += listOf(
            "-c", "copy",
            "-bsf:a", "aac_adtstoasc",
            "-movflags", "+faststart",
            outFile.absolutePath,
        )
        return cmd
    }

    /**
     * Run ffmpeg to completion. Throws [HlsException] carrying the
     * output tail on any failure, and [CancellationException] (after
     * destroying the process) when [isCanceled] flips.
     */
    fun remux(
        ffmpegPath: String,
        videoFile: File,
        audioFile: File?,
        outFile: File,
        isCanceled: () -> Boolean,
    ) {
        val proc = try {
            ProcessBuilder(buildCommand(ffmpegPath, videoFile, audioFile, outFile))
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            throw HlsException("ffmpeg 실행 실패: ${e.message}")
        }

        // ffmpeg writes progress and diagnostics to stderr; drain it
        // continuously or a full pipe would block the process.
        val tail = StringBuilder()
        val drainer = thread(start = true, isDaemon = true, name = "ffmpeg-drain") {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(tail) {
                        tail.append(line).append('\n')
                        if (tail.length > 8192) {
                            tail.delete(0, tail.length - 8192)
                        }
                    }
                }
            }
        }

        var canceled = false
        while (true) {
            if (isCanceled()) {
                canceled = true
                break
            }
            if (proc.waitFor(200, TimeUnit.MILLISECONDS)) break
        }
        if (canceled) {
            proc.destroy()
            if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                proc.waitFor()
            }
            throw CancellationException("canceled")
        }
        drainer.join(1000)

        fun tailText(): String = synchronized(tail) {
            tail.toString().trim().takeLast(OUTPUT_TAIL_CHARS)
        }
        val rc = proc.exitValue()
        if (rc != 0) {
            throw HlsException("ffmpeg 변환 실패 (rc=$rc): ${tailText()}")
        }
        if (!outFile.exists() || outFile.length() == 0L) {
            throw HlsException("ffmpeg 결과 파일이 비어 있습니다: ${tailText()}")
        }
    }
}
