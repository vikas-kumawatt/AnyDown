package com.anydown.downloader.data

import android.content.Context
import android.os.Build
import android.util.Log
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Thin subprocess wrapper around the ffmpeg & ffprobe binaries already bundled
 * inside AnyDown via `youtubedl-ffmpeg` (no extra native libraries required).
 */
object FfmpegRunner {

    /** What a file whose length isn't known is said to last, at least. */
    private const val MIN_SEC = 0.04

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

    /** Cancel the coroutine first, or it may only just be starting one. */
    fun cancel(jobId: String) {
        activeProcs.remove(jobId)?.let(::kill)
    }

    private fun kill(proc: Process) {
        // destroyForcibly is API 26+. Before that destroy() already kills outright.
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.destroyForcibly()
            else proc.destroy()
        }
    }

    /** Starts [pb] for [use], known to [cancel] as [jobId]. It never outlives this. */
    internal suspend fun <T> running(jobId: String, pb: ProcessBuilder, use: (Process) -> T): T {
        val proc = pb.start()
        activeProcs[jobId] = proc
        try {
            // Cancelled before it was on record, so nothing has stopped it.
            currentCoroutineContext().ensureActive()
            return use(proc)
        } finally {
            activeProcs.remove(jobId, proc)
            kill(proc)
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
        running(jobId, pb) { proc ->
            val output = StringBuilder()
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
        }
    }

    suspend fun probeVideo(context: Context, jobId: String, path: String): VideoMeta =
        withContext(Dispatchers.IO) {
            val probed = parseProbe(probe(context, jobId, listOf("-print_format", "json", "-show_format", "-show_streams", path)), path)
            if (probed.durationSec > MIN_SEC) return@withContext probed
            // Screen recorders and browsers save as they go, and never come back to fill in the length.
            val length = parseLength(probe(context, jobId, lengthArgs(path))).coerceAtLeast(MIN_SEC)
            probed.copy(durationSec = length, pictureSec = length)
        }

    /** When every frame is, without decoding any. */
    internal fun lengthArgs(path: String) =
        listOf("-select_streams", "v:0", "-show_entries", "packet=pts_time,duration_time", "-of", "csv=p=0", path)

    /** From lines of a frame's time and how long it lasts, which some leave as N/A. */
    internal fun parseLength(csv: String): Double {
        var first = Double.MAX_VALUE
        var end = 0.0
        for (line in csv.lineSequence()) {
            val parts = line.split(',')
            val at = parts[0].trim().toDoubleOrNull() ?: continue
            first = minOf(first, at)
            end = maxOf(end, at + (parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: 0.0))
        }
        return if (end > first) end - first else 0.0
    }

    private suspend fun probe(context: Context, jobId: String, args: List<String>): String =
        withContext(Dispatchers.IO) {
            YtDlpSource.ensureInitialised(context)
            val bin = ffprobeBinary(context)
            if (!bin.exists()) {
                throw IllegalStateException("Bundled ffprobe binary not found at ${bin.absolutePath}")
            }
            val pb = ProcessBuilder(listOf(bin.absolutePath, "-v", "error") + args)
            buildEnv(context, pb)
            pb.redirectErrorStream(false)
            running(jobId, pb) { proc ->
                val stdout = ByteArrayOutputStream()
                val stderr = ByteArrayOutputStream()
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
                stdout.toString("UTF-8")
            }
        }

    /** [json] is what ffprobe prints. The size is the one seen on screen, which is also the one ffmpeg's filters get. */
    internal fun parseProbe(json: String, path: String): VideoMeta {
        val root = JSONObject(json)
        val streams = root.optJSONArray("streams")
        var width = 0
        var height = 0
        var fps = 30.0
        var videoCodec = ""
        var hasAudio = false
        var audioCodec = ""
        var pictureSec = 0.0
        if (streams != null) {
            for (i in 0 until streams.length()) {
                val s = streams.getJSONObject(i)
                when (s.optString("codec_type")) {
                    "video" -> if (width == 0) {
                        width = s.optInt("width", 0)
                        height = s.optInt("height", 0)
                        // Phones film sideways and leave a note saying which way is up.
                        if (isOnItsSide(s)) width = height.also { height = width }
                        videoCodec = s.optString("codec_name", "")
                        pictureSec = seconds(s.optString("duration")) ?: seconds(s.optJSONObject("tags")?.optString("DURATION")) ?: 0.0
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
        val whole = seconds(root.optJSONObject("format")?.optString("duration")) ?: pictureSec
        if (width <= 0 || height <= 0) {
            throw IllegalStateException("There is no picture in it.")
        }
        return VideoMeta(
            path = path,
            width = width,
            height = height,
            fps = fps,
            durationSec = whole.coerceAtLeast(MIN_SEC),
            hasAudio = hasAudio,
            audioCodec = audioCodec,
            videoCodec = videoCodec,
            pictureSec = (if (pictureSec > 0) minOf(pictureSec, whole) else whole).coerceAtLeast(MIN_SEC),
        )
    }

    /** "12.5" or "00:00:12.500000000", as MKV and WebM have it. Null if it's neither, or nothing. */
    private fun seconds(text: String?): Double? = text?.trim()?.split(':')
        ?.fold(0.0 as Double?) { sum, part -> part.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { (sum ?: return null) * 60 + it } }
        ?.takeIf { it > 0 }

    private fun isOnItsSide(stream: JSONObject): Boolean {
        val sideData = stream.optJSONArray("side_data_list")
        val degrees = (0 until (sideData?.length() ?: 0))
            .firstNotNullOfOrNull { i -> sideData?.optJSONObject(i)?.optDouble("rotation")?.takeIf { it.isFinite() } }
            ?: stream.optJSONObject("tags")?.optDouble("rotate")?.takeIf { it.isFinite() }
            ?: return false
        return (degrees / 90).roundToInt() % 2 != 0
    }

    /**
     * A photo's width and height as shown, or null if it can't be read.
     *
     * ffprobe leaves out which way up a photo goes, so this decodes it and looks.
     */
    suspend fun photoSize(context: Context, jobId: String, path: String): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        YtDlpSource.ensureInitialised(context)
        val pb = ProcessBuilder(listOf(ffmpegBinary(context).absolutePath) + photoSizeArgs(path))
        buildEnv(context, pb)
        pb.redirectErrorStream(false)
        running(jobId, pb) { proc ->
            val errors = Thread { runCatching { Output(proc.errorStream).readBytes() } }.apply { start() }
            // The size is written before the picture, which nobody needs.
            val size = Output(proc.inputStream).use { ppmSize(it) }
            errors.join(3_000)
            proc.waitFor()
            size
        }
    }

    internal fun photoSizeArgs(path: String) =
        listOf("-hide_banner", "-loglevel", "error", "-i", path, "-frames:v", "1", "-c:v", "ppm", "-f", "image2pipe", "pipe:1")

    /** The width and height a PPM picture starts with: "P6 640 360 255". */
    internal fun ppmSize(input: InputStream): Pair<Int, Int>? {
        val start = StringBuilder()
        while (start.length < 40) {
            val c = input.read()
            if (c < 0) break
            start.append(c.toChar())
            val words = start.split(Regex("\\s+"))
            if (words.size > 3) {
                val w = words[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
                val h = words[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
                return if (words[0] == "P6") w to h else null
            }
        }
        return null
    }

    /**
     * Decodes frames straight from ffmpeg's stdout and hands them over one by one,
     * so a caller that only needs part of each doesn't have to hold them all.
     *
     * With an [fps], frame `i` is what's on screen at [startSec] + i / fps.
     * [skipFrame] is ffmpeg's -skip_frame: "nokey" or "noref".
     *
     * Throws if ffmpeg failed without a single frame. A damaged file that gives some
     * is still worth using.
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
        val done = running(jobId, pb) { proc -> collectFrames(proc, outW, outH, maxFrames, onFrame) }
        if (done.errors.isNotBlank()) Log.d(TAG, "readFrames stderr: ${done.errors.take(300)}")
        // Stopping kills ffmpeg, which looks like any other failure.
        currentCoroutineContext().ensureActive()
        done.failure(startSec)?.let { throw IOException(it) }
    }

    internal class Decoded(val frames: Int, val exitCode: Int, val errors: String) {
        /** Why there's nothing to show for it, or null if all is well. */
        fun failure(startSec: Double): String? {
            if (frames > 0 || exitCode == 0) return null
            // Some versions of ffmpeg call it an error to be asked for a moment after the end.
            if (startSec > 0 && "before EOF" in errors && !REAL_ERROR.containsMatchIn(errors)) return null
            val said = errors.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return "Couldn't read this video. It may be damaged, or in a format this phone can't open." +
                if (said.isEmpty()) "" else " (${said.take(200)})"
        }
    }

    private val REAL_ERROR = Regex("filter|opening input|no such file", RegexOption.IGNORE_CASE)

    internal fun collectFrames(proc: Process, outW: Int, outH: Int, maxFrames: Int, onFrame: (RgbFrame) -> Unit): Decoded {
        val frameBytes = outW * outH * 3
        var count = 0
        var errors = ""
        val stderrThread = Thread {
            runCatching { errors = Output(proc.errorStream).readBytes().toString(Charsets.UTF_8) }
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
        return Decoded(count, proc.waitFor(), errors)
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
        try {
            readFrames(context, jobId, path, outW, outH, startSec = tSec.coerceAtLeast(0.0)) { frame = it }
        } catch (e: IOException) {
            Log.w(TAG, "no frame at $tSec", e)
        }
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
