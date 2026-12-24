package com.anydown.downloader.data

import android.content.Context
import android.os.Build
import android.util.Log
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Thin subprocess wrapper around the ffmpeg & ffprobe binaries already bundled
 * inside AnyDown via `youtubedl-ffmpeg` (no extra native libraries required).
 */
object FfmpegRunner {

    private const val TAG = "FfmpegRunner"
    private val activeProcs = ConcurrentHashMap<String, Process>()

    private fun packagesDir(context: Context): File =
        File(context.noBackupFilesDir, "youtubedl-android/packages")

    fun ffmpegBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    fun ffprobeBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libffprobe.so")

    private fun buildEnv(context: Context, pb: ProcessBuilder) {
        val env = pb.environment()
        val pkgs = packagesDir(context)
        // Must match YoutubeDL.kt: ffmpeg libs (librubberband, libx265, libzimg,
        // libfontconfig, etc.) link against libc++_shared.so, libandroid-support.so,
        // libexpat.so.1, libandroid-posix-semaphore.so, and libcrypto.so.3 in python/usr/lib.
        val ldPaths = listOf(
            File(pkgs, "python/usr/lib").absolutePath,
            File(pkgs, "ffmpeg/usr/lib").absolutePath,
            File(pkgs, "aria2c/usr/lib").absolutePath,
        ).joinToString(":")
        val existing = env["LD_LIBRARY_PATH"]
        env["LD_LIBRARY_PATH"] = if (existing.isNullOrBlank()) ldPaths else "$ldPaths:$existing"
        env["SSL_CERT_FILE"] = File(pkgs, "python/usr/etc/tls/cert.pem").absolutePath
    }

    fun cancel(jobId: String) {
        activeProcs.remove(jobId)?.let { proc ->
            // destroyForcibly is API 26+. Before that destroy() already kills outright.
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.destroyForcibly()
                else proc.destroy()
            }
        }
    }

    /**
     * What a process prints, up to where it ends.
     *
     * Android closes a process's output from another thread once it exits, and a
     * read that's waiting right then fails instead of ending. What was still to
     * come is kept, so asking again gets it. Stopping a process also ends up here.
     */
    internal class Output(private val source: InputStream) : InputStream() {
        override fun read(): Int = attempt { source.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = attempt { source.read(b, off, len) }
        override fun close() = source.close()

        private fun attempt(read: () -> Int): Int = try {
            read()
        } catch (_: IOException) {
            try {
                read()
            } catch (_: IOException) {
                -1
            }
        }
    }

    suspend fun runFfmpeg(
        context: Context,
        jobId: String,
        args: List<String>,
        onLine: ((String) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        YtDlpSource.ensureInitialised(context)
        val bin = ffmpegBinary(context)
        if (!bin.exists()) {
            throw IllegalStateException("Bundled ffmpeg binary not found at ${bin.absolutePath}")
        }
        val pb = ProcessBuilder(listOf(bin.absolutePath) + args)
        buildEnv(context, pb)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        activeProcs[jobId] = proc
        val output = StringBuilder()
        try {
            Output(proc.inputStream).bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    if (output.length < 16_000) {
                        output.append(line).append('\n')
                    }
                    onLine?.invoke(line)
                }
            }
            val code = proc.waitFor()
            if (code != 0) {
                throw IllegalStateException("ffmpeg exited with code $code: ${output.takeLast(500)}")
            }
            output.toString()
        } finally {
            activeProcs.remove(jobId)
        }
    }

    suspend fun probeVideo(context: Context, jobId: String, path: String): VideoMeta =
        withContext(Dispatchers.IO) {
            YtDlpSource.ensureInitialised(context)
            val bin = ffprobeBinary(context)
            if (!bin.exists()) {
                throw IllegalStateException("Bundled ffprobe binary not found at ${bin.absolutePath}")
            }
            val pb = ProcessBuilder(
                listOf(
                    bin.absolutePath,
                    "-v", "error",
                    "-print_format", "json",
                    "-show_format",
                    "-show_streams",
                    path,
                )
            )
            buildEnv(context, pb)
            pb.redirectErrorStream(false)
            val proc = pb.start()
            activeProcs[jobId] = proc
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            try {
                val errThread = Thread {
                    Output(proc.errorStream).copyTo(stderr)
                }
                errThread.start()
                Output(proc.inputStream).copyTo(stdout)
                errThread.join(5_000)
                val code = proc.waitFor()
                if (code != 0) {
                    throw IllegalStateException("ffprobe failed ($code): ${stderr.toString("UTF-8")}")
                }
            } finally {
                activeProcs.remove(jobId)
            }

            val root = JSONObject(stdout.toString("UTF-8"))
            val streams = root.optJSONArray("streams")
            var width = 0
            var height = 0
            var fps = 30.0
            var videoCodec = ""
            var hasAudio = false
            var audioCodec = ""
            if (streams != null) {
                for (i in 0 until streams.length()) {
                    val s = streams.getJSONObject(i)
                    when (s.optString("codec_type")) {
                        "video" -> if (width == 0) {
                            width = s.optInt("width", 0)
                            height = s.optInt("height", 0)
                            videoCodec = s.optString("codec_name", "")
                            val rRate = s.optString("avg_frame_rate", s.optString("r_frame_rate", "30/1"))
                            fps = parseFraction(rRate).coerceIn(1.0, 120.0)
                        }
                        "audio" -> if (!hasAudio) {
                            hasAudio = true
                            audioCodec = s.optString("codec_name", "")
                        }
                    }
                }
            }
            val rawDur = root.optJSONObject("format")?.optDouble("duration", 0.0) ?: 0.0
            val duration = if (rawDur.isFinite() && rawDur > 0.0) rawDur else 0.0
            if (width <= 0 || height <= 0) {
                throw IllegalStateException("No valid video or image stream found in $path")
            }
            VideoMeta(
                path = path,
                width = width,
                height = height,
                fps = fps,
                durationSec = duration.coerceAtLeast(0.04),
                hasAudio = hasAudio,
                audioCodec = audioCodec,
                videoCodec = videoCodec,
            )
        }

    /**
     * Decodes frames straight from ffmpeg's stdout and hands them over one by one,
     * so a caller that only needs part of each doesn't have to hold them all.
     *
     * With an [fps], frame `i` is what's on screen at [startSec] + i / fps.
     * [skipFrame] is ffmpeg's -skip_frame: "nokey" or "noref".
     */
    suspend fun readFrames(
        context: Context,
        jobId: String,
        path: String,
        outW: Int,
        outH: Int,
        fps: Double = 0.0,
        startSec: Double = 0.0,
        durationSec: Double? = null,
        crop: ActiveBox? = null,
        skipFrame: String? = null,
        maxFrames: Int = 1,
        onFrame: (RgbFrame) -> Unit,
    ) = withContext(Dispatchers.IO) {
        YtDlpSource.ensureInitialised(context)
        val bin = ffmpegBinary(context)
        val args = mutableListOf(bin.absolutePath, "-hide_banner", "-loglevel", "error")
        if (!skipFrame.isNullOrBlank()) {
            args += listOf("-skip_frame", skipFrame)
        }
        if (startSec > 0.0) {
            args += listOf("-ss", "%.4f".format(java.util.Locale.US, startSec))
        }
        args += listOf("-i", path)
        if (durationSec != null && durationSec > 0.0) {
            args += listOf("-t", "%.4f".format(java.util.Locale.US, durationSec))
        }
        val vfParts = mutableListOf<String>()
        if (crop != null) vfParts += "crop=${crop.w}:${crop.h}:${crop.x}:${crop.y}"
        // Rounded to nearest, as it is by default, frames come out up to half a step late.
        if (fps > 0.0) vfParts += "fps=%.6f:start_time=0:round=up".format(java.util.Locale.US, fps)
        // The quicker scalers skip pixels, which turns fine detail into noise.
        vfParts += "scale=$outW:$outH:flags=area"
        args += listOf(
            "-an",
            "-vf", vfParts.joinToString(","),
            "-frames:v", maxFrames.toString(),
            "-f", "rawvideo",
            "-pix_fmt", "rgb24",
            "pipe:1",
        )
        val pb = ProcessBuilder(args)
        buildEnv(context, pb)
        pb.redirectErrorStream(false)
        val proc = pb.start()
        activeProcs[jobId] = proc

        val frameBytes = outW * outH * 3
        var count = 0
        try {
            val stderrThread = Thread {
                runCatching {
                    val err = proc.errorStream.readBytes().toString(Charsets.UTF_8)
                    if (err.isNotBlank()) Log.d(TAG, "readFrames stderr: ${err.take(300)}")
                }
            }
            stderrThread.start()
            BufferedInputStream(Output(proc.inputStream), 64 * 1024).use { input ->
                while (count < maxFrames) {
                    val buf = ByteArray(frameBytes)
                    var read = 0
                    while (read < frameBytes) {
                        val n = input.read(buf, read, frameBytes - read)
                        if (n <= 0) break
                        read += n
                    }
                    if (read < frameBytes) break
                    onFrame(RgbFrame(outW, outH, buf))
                    count++
                }
            }
            stderrThread.join(3_000)
            proc.waitFor()
        } finally {
            activeProcs.remove(jobId)
        }
    }

    /** Decode a single frame at [tSec] into an RGB24 buffer (used for verify_grid.png). */
    suspend fun decodeSingleFrame(
        context: Context,
        jobId: String,
        path: String,
        tSec: Double,
        outW: Int,
        outH: Int,
    ): RgbFrame? {
        var frame: RgbFrame? = null
        readFrames(context, jobId, path, outW, outH, startSec = tSec.coerceAtLeast(0.0)) { frame = it }
        return frame
    }

    private fun parseFraction(raw: String): Double {
        val parts = raw.split('/')
        if (parts.size == 2) {
            val num = parts[0].toDoubleOrNull() ?: return 30.0
            val den = parts[1].toDoubleOrNull() ?: return 30.0
            if (den > 0.0) return num / den
        }
        return raw.toDoubleOrNull() ?: 30.0
    }
}
