package com.anydown.downloader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.anydown.downloader.domain.Filenames
import com.anydown.downloader.domain.recreator.RecreatorEditing
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.even
import com.anydown.downloader.domain.recreator.RecreatorSampling
import com.anydown.downloader.domain.recreator.ShotMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure on-device orchestrator for Meme Compilation Recreator inside AnyDown.
 *
 * Zero AI, zero network, zero extra native binaries — runs entirely through
 * [ShotMatcher] + [RecreatorFilterBuilder] + AnyDown's bundled [FfmpegRunner].
 */
object RecreatorEngine {

    private const val TAG = "RecreatorEngine"

    private const val LONG_MOVIE_THRESHOLD_SEC = 1200.0
    private const val BOX_W = 480

    /** On each page of the check image: 100 shots on one took 63 MB to show. */
    private const val GRID_SHOTS = 12

    /** A WAV no bigger than this holds no sound. */
    private const val WAV_HEADER_BYTES = 100L

    /** ffmpeg makes a file of 262 bytes out of no frames, and calls it a success. One black frame takes 1,600. */
    private const val NO_FRAMES_BYTES = 800L

    /** The longest side of a photo that has to be converted. More than any video made of it shows. */
    private const val MAX_PHOTO = 4096

    /** An edit to recreate, and the project it becomes. */
    data class Reference(val projectId: String, val name: String, val uri: Uri)

    data class RecreateRequest(
        val jobId: String,
        val refs: List<Reference>,
        val ogUris: List<Uri>,
        val preset: QualityPreset,
        val aspect: OutputAspect = OutputAspect.SQUARE,
        val cropMode: CropMode,
        val audioMode: AudioMode,
        val autoTiming: Boolean = true,
    )

    /** A run's videos, copied in and looked over. */
    class Prepared(
        /** By project. A reference that can't be opened mustn't stop the others. */
        val refs: Map<String, Result<File>>,
        val sources: List<SourceMeta>,
        /** One for the whole run, so the originals are only read through once. */
        val matcher: ShotMatcher,
    )

    data class RecreateResult(
        val plan: EditPlan,
        val outputPath: String,
        val verifyGridPath: String,
        val durationSec: Double,
        val refDurationSec: Double,
    )

    /** On the same storage as the finished video, so it only has to be renamed. */
    private fun unfinishedDir() = File(YtDlpSource.outputDirectory(), "Unfinished/recreate")

    /** What a run that Android killed left there. Not while one is going. */
    fun dropUnfinished() {
        val dir = unfinishedDir()
        dir.deleteRecursively()
        // Fails, as it should, while downloads have something in it.
        dir.parentFile?.delete()
    }

    /** A file that was picked and is no good, said by the name the person knows it by. */
    private class BadFile(message: String, cause: Exception? = null) : IllegalStateException(message, cause)

    /** [read]s the picked file [name], which is what's at fault if that fails. */
    private suspend fun <T> reading(name: String, read: suspend () -> T): T = try {
        read()
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (e is BadFile) throw e
        Log.w(TAG, "can't read a picked file", e)
        throw BadFile("\"$name\" can't be read. It may be damaged, or in a format this phone can't open.", e)
    }

    private fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
        if (uri.scheme == "file") return uri.lastPathSegment ?: fallback
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
    }

    private suspend fun copyUriToWork(
        context: Context,
        uri: Uri,
        dest: File,
        onCopied: (bytes: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            if (f.isFile) return@withContext f
        }
        context.contentResolver.openInputStream(uri)?.use { input -> copy(input, dest, onCopied) }
            ?: throw IOException("Nothing there to open")
        dest
    }

    private suspend fun copyPicked(
        context: Context, uri: Uri, name: String, dest: File, onCopied: (bytes: Int) -> Unit,
    ): File = try {
        copyUriToWork(context, uri, dest, onCopied)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Log.w(TAG, "can't copy a picked file", e)
        throw BadFile("\"$name\" couldn't be copied (${e.message ?: "no reason given"}). It may have been moved or deleted.", e)
    }

    /**
     * Stops as soon as the job is cancelled. A film takes minutes to copy, and one
     * kept in the cloud can leave a read waiting for just as long, so [input] is
     * closed under it. What was copied goes too.
     */
    internal suspend fun copy(input: InputStream, dest: File, onCopied: (bytes: Int) -> Unit) = coroutineScope {
        val closer = launch(Dispatchers.IO) {
            try {
                awaitCancellation()
            } finally {
                runCatching { input.close() }
            }
        }
        try {
            FileOutputStream(dest).use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    onCopied(read)
                }
            }
            ensureActive()
        } catch (e: Exception) {
            dest.delete()
            // Being closed looks like a read error.
            ensureActive()
            throw e
        } finally {
            closer.cancel()
        }
    }

    /**
     * Says so up front, rather than failing most of the way through a copy.
     * Returns how much there is to copy, as far as is known.
     */
    private fun checkSpace(context: Context, uris: List<Uri>, dir: File): Long {
        val needed = uris.filter { it.scheme != "file" }.sumOf { uri ->
            runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                }
            }.getOrNull() ?: 0L
        }
        // Room for the rendered shots and the finished video as well.
        val wanted = needed + 200L * 1024 * 1024
        if (dir.usableSpace < wanted) {
            throw IllegalStateException(
                "Not enough free space. This needs about ${Filenames.formatBytes(wanted)}, and " +
                    "${Filenames.formatBytes(dir.usableSpace) ?: "nothing"} is free. " +
                    "Deleting saved projects below may help.",
            )
        }
        return needed
    }

    private fun resolveSourceExtension(context: Context, uri: Uri, displayName: String, mime: String): String {
        val fromName = displayName.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(5)
        if (fromName.isNotEmpty()) return fromName
        val fromMime = if (mime.isNotBlank()) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase()?.take(5)
        } else null
        if (!fromMime.isNullOrBlank()) return fromMime
        return if (mime.startsWith("image/")) "jpg" else "mp4"
    }

    private fun isImageSource(ext: String, mime: String, meta: VideoMeta): Boolean {
        if (RecreatorModels.isImageExtension(ext)) return true
        if (mime.startsWith("image/") && !mime.contains("gif")) return true
        return meta.durationSec <= 0.1 && meta.videoCodec.lowercase() in setOf("mjpeg", "png", "webp", "bmp", "heif", "av1")
    }

    /**
     * Copies in everything a run needs. All of it up front: a long run can outlast
     * the permission to read the files that were picked.
     */
    suspend fun prepare(
        context: Context,
        req: RecreateRequest,
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): Prepared {
        RecreatorProjects.cleanUp(context)
        val originalsDir = RecreatorProjects.originals(context, req.jobId)
        val toCopy = checkSpace(context, req.ogUris + req.refs.map { it.uri }, originalsDir)

        onProgress(2f, "Preparing media…", "[1/5] Preparing reference and OG source(s)…")
        var copied = 0L
        var shownPercent = 0
        fun progress() = 2f + shownPercent * 0.08f
        val onCopied = { bytes: Int ->
            copied += bytes
            val percent = if (toCopy > 0) (copied * 100 / toCopy).toInt().coerceAtMost(100) else 0
            // The log is short, and every line of it is kept for a reason.
            if (percent > shownPercent) {
                shownPercent = percent
                onProgress(progress(), "Copying videos… $percent%", "")
            }
        }
        val refs = req.refs.associate { ref ->
            ref.projectId to try {
                val dest = File(RecreatorProjects.inputs(context, ref.projectId), "ref_input.mp4")
                Result.success(copyPicked(context, ref.uri, ref.name, dest, onCopied))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Result.failure(e)
            }
        }

        val sources = mutableListOf<SourceMeta>()
        req.ogUris.forEachIndexed { idx, uri ->
            val mime = runCatching { context.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
            val name = queryDisplayName(context, uri, if (mime.startsWith("image/")) "og_$idx.jpg" else "og_$idx.mp4")
            val ext = resolveSourceExtension(context, uri, name, mime)
            var local = copyPicked(context, uri, name, File(originalsDir, "og_${idx}.$ext"), onCopied)
            var probed = reading(name) { FfmpegRunner.probeVideo(context, req.jobId, local.absolutePath) }
            val isImg = isImageSource(ext, mime, probed)
            // Whatever it's called. Other photos aren't in either.
            if (isImg && probed.videoCodec in setOf("av1", "hevc")) {
                local = asPng(context, req.jobId, local, name)
                probed = reading(name) { FfmpegRunner.probeVideo(context, req.jobId, local.absolutePath) }
            }
            val shown = if (isImg) FfmpegRunner.photoSize(context, req.jobId, local.absolutePath) else null
            val meta = if (shown != null) probed.copy(width = shown.first, height = shown.second) else probed
            val ab = if (isImg) {
                ActiveBox.full(meta.width, meta.height)
            } else {
                // Enough to tell black bars from a dark scene.
                val sampleH = even((meta.height * BOX_W / meta.width.toDouble()).roundToInt()).coerceAtLeast(32)
                val samples = mutableListOf<RgbFrame>()
                reading(name) {
                    FfmpegRunner.readFrames(
                        context, req.jobId, local.absolutePath, BOX_W, sampleH,
                        fps = RecreatorSampling.evenFps(meta.pictureSec, 24, maxFps = 2.0),
                        skipFrame = if (meta.pictureSec >= LONG_MOVIE_THRESHOLD_SEC) "nokey" else null,
                        maxFrames = 24,
                    ) { samples += it }
                }
                ShotMatcher.sourceBox(samples, meta.width, meta.height)
            }
            sources += SourceMeta(
                id = "og_$idx",
                displayName = name,
                path = local.absolutePath,
                width = meta.width,
                height = meta.height,
                fps = meta.fps,
                durationSec = if (isImg) 0.0 else meta.pictureSec,
                hasAudio = if (isImg) false else meta.hasAudio,
                activeBox = ab,
                isImage = isImg,
            )
            onProgress(
                progress(),
                "Probed ${name.take(24)}",
                if (isImg) {
                    "      Source og_$idx ($name): ${meta.width}x${meta.height}, still image"
                } else {
                    "      Source og_$idx ($name): ${meta.width}x${meta.height}, ${"%.1f".format(meta.pictureSec)}s, active=${ab.w}x${ab.h}"
                },
            )
        }

        val matcher = ShotMatcher(
            reader = { path, width, height, fps, startSec, durationSec, crop, skipFrame, maxFrames, onFrame ->
                FfmpegRunner.readFrames(
                    context, req.jobId, path, width, height, fps, startSec, durationSec, crop, skipFrame, maxFrames, onFrame,
                )
            },
            log = onProgress,
        )
        return Prepared(refs, sources, matcher)
    }

    /** Works out which part of which source each shot of the meme came from. */
    suspend fun buildPlan(
        context: Context,
        req: RecreateRequest,
        ref: Reference,
        prepared: Prepared,
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): EditPlan {
        val refLocal = prepared.refs.getValue(ref.projectId).getOrThrow()
        val refMeta = reading(ref.name) { FfmpegRunner.probeVideo(context, req.jobId, refLocal.absolutePath) }
        onProgress(18f, "Probed reference", "      Reference: ${refMeta.width}x${refMeta.height}, ${"%.2f".format(refMeta.durationSec)}s, audio=${refMeta.audioCodec.ifBlank { "none" }}")
        // A still has no frame rate of its own.
        val sources = prepared.sources.map { if (it.isImage) it.copy(fps = refMeta.fps) else it }
        val matched = prepared.matcher.match(refMeta, sources, req.autoTiming)

        val plan = EditPlan(
            refPath = refMeta.path,
            refWidth = refMeta.width,
            refHeight = refMeta.height,
            refFps = refMeta.fps,
            refDurationSec = refMeta.durationSec,
            refHasAudio = refMeta.hasAudio,
            refAudioCodec = refMeta.audioCodec,
            refActiveBox = matched.pictureBox,
            textMaskRatio = matched.textMaskRatio,
            sources = sources,
            render = RenderConfig(
                size = req.preset.size,
                aspect = req.aspect,
                fps = refMeta.fps,
                cropMode = req.cropMode,
                audioMode = req.audioMode,
                crf = req.preset.crf,
                preset = req.preset.x264Preset,
            ),
            shots = matched.shots,
        )
        RecreatorProjects.save(context, ref.projectId, plan, name = ref.name)
        return plan
    }

    /**
     * [photo] as a PNG, in its place. ffmpeg can't hold an AVIF or HEIC photo for the
     * length of a shot, as it takes it for a video.
     */
    private suspend fun asPng(context: Context, jobId: String, photo: File, name: String): File {
        val png = File(photo.parentFile, "${photo.nameWithoutExtension}.png")
        val made = withContext(Dispatchers.IO) {
            // Android's own reader knows the grid of tiles that phones save HEIC as.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return@withContext false
            runCatching {
                val picture = ImageDecoder.decodeBitmap(ImageDecoder.createSource(photo)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val over = max(info.size.width, info.size.height) / MAX_PHOTO.toDouble()
                    if (over > 1) decoder.setTargetSize((info.size.width / over).toInt(), (info.size.height / over).toInt())
                }
                png.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }.also { picture.recycle() }
            }.getOrDefault(false)
        }
        if (!made) {
            try {
                FfmpegRunner.runFfmpeg(
                    context, jobId,
                    listOf("-y", "-hide_banner", "-loglevel", "error", "-i", photo.absolutePath, "-frames:v", "1", png.absolutePath),
                )
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                throw BadFile("This phone can't read the photo $name. Save it as a JPG and add that instead.", e)
            }
        }
        photo.delete()
        return png
    }

    private enum class Rendered(val label: String) {
        NEW("Rendered"), UNCHANGED("Unchanged"), NO_PICTURE("The original has no picture there, so black for")
    }

    /** Renders one shot, or finds it already rendered exactly like this. */
    private suspend fun renderShot(
        context: Context,
        jobId: String,
        src: SourceMeta,
        shot: ShotPlan,
        render: RenderConfig,
        frames: Int,
        segDir: File,
    ): Pair<File, Rendered> {
        val freezes = if (shot.freezeSegments.isNotEmpty() && !src.isImage) {
            RecreatorFilterBuilder.buildFreezePlan(shot, src.durationSec)
        } else emptyList()

        fun partArgs(index: Int, out: String) =
            RecreatorFilterBuilder.buildFreezeSubClipArgs(src, shot, render, freezes[index], out)

        fun finalArgs(list: String, out: String) =
            if (freezes.isEmpty()) RecreatorFilterBuilder.buildShotArgs(src, shot, render, out, frames)
            else RecreatorFilterBuilder.buildFreezeConcatArgs(list, shot, render, out, frames)

        val key = RecreatorFilterBuilder.fingerprint(freezes.indices.map { partArgs(it, "") } + listOf(finalArgs("", "")))
        val segment = File(segDir, "seg_$key.mp4")
        val black = File(segDir, "black_$key.mp4")
        if (segment.length() > NO_FRAMES_BYTES) return segment to Rendered.UNCHANGED
        if (black.length() > NO_FRAMES_BYTES) return black to Rendered.NO_PICTURE

        val temps = mutableListOf<File>()
        try {
            val parts = freezes.indices.map { i ->
                File(segDir, "tmp_${key}_$i.mp4").also {
                    temps += it
                    FfmpegRunner.runFfmpeg(context, jobId, partArgs(i, it.absolutePath))
                }
            }.filter { it.length() > NO_FRAMES_BYTES }
            val list = File(segDir, "tmp_$key.txt").also { temps += it }
            if (parts.isNotEmpty()) list.writeText(concatList(parts))
            // Renamed only once complete, or a cancelled render would be reused.
            val part = File(segDir, "tmp_$key.mp4").also { temps += it }
            if (freezes.isEmpty() || parts.isNotEmpty()) {
                FfmpegRunner.runFfmpeg(context, jobId, finalArgs(list.absolutePath, part.absolutePath))
            }
            if (part.length() > NO_FRAMES_BYTES) {
                check(part.renameTo(segment)) { "Could not save a rendered shot." }
            } else {
                // Left out, everything after it would come too early for the sound.
                FfmpegRunner.runFfmpeg(context, jobId, RecreatorFilterBuilder.buildBlankArgs(shot, render, part.absolutePath, frames))
                check(part.renameTo(black)) { "Could not save a rendered shot." }
                return black to Rendered.NO_PICTURE
            }
        } finally {
            temps.forEach { it.delete() }
        }
        return segment to Rendered.NEW
    }

    private fun concatList(files: List<File>): String =
        files.joinToString("\n") { "file '${it.absolutePath}'" }

    /** Each shot's own sound, with silence for shots that have none. */
    private suspend fun renderOgAudio(
        context: Context,
        jobId: String,
        plan: EditPlan,
        sources: Map<String, SourceMeta>,
        durations: List<Double>,
        dir: File,
        onSilent: (index: Int) -> Unit,
    ): File {
        val clips = plan.shots.mapIndexed { i, shot ->
            val out = File(dir, "tmp_audio_$i.wav")
            val args = sources[shot.sourceId]?.let {
                RecreatorFilterBuilder.buildShotAudioArgs(it, shot, durations[i], out.absolutePath)
            }
            val taken = args != null && try {
                FfmpegRunner.runFfmpeg(context, jobId, args)
                out.length() > WAV_HEADER_BYTES
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A cancelled job kills ffmpeg, which looks like any other failure.
                currentCoroutineContext().ensureActive()
                onSilent(i)
                false
            }
            if (!taken) {
                FfmpegRunner.runFfmpeg(
                    context, jobId, RecreatorFilterBuilder.buildSilenceArgs(durations[i], out.absolutePath),
                )
            }
            out
        }
        return File(dir, "tmp_audio.txt").apply { writeText(concatList(clips)) }
    }

    suspend fun renderPlan(
        context: Context,
        jobId: String,
        projectId: String,
        plan: EditPlan,
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): RecreateResult {
        val segDir = RecreatorProjects.segments(context, projectId)
        RecreatorProjects.save(context, projectId, plan)
        // Whatever an interrupted render left half done.
        segDir.listFiles().orEmpty().filter { it.name.startsWith("tmp_") }.forEach { it.delete() }
        val sourcesMap = plan.sources.associateBy { it.id }

        val aspectLabel = plan.render.aspect.label
        onProgress(
            76f,
            "Rendering $aspectLabel clips…",
            "[5/5] Rendering ${plan.shots.size} clean $aspectLabel (${plan.render.outWidth}x${plan.render.outHeight}) shot(s)…",
        )
        val fps = plan.render.fps.coerceIn(12.0, 60.0)
        val frames = RecreatorEditing.frameCounts(plan.shots, fps)
        val segFiles = plan.shots.mapIndexed { idx, shot ->
            val src = sourcesMap[shot.sourceId] ?: error("Unknown source ${shot.sourceId}")
            val (segment, how) = renderShot(context, jobId, src, shot, plan.render, frames[idx], segDir)
            onProgress(
                76f + 16f * (idx + 1) / max(1, plan.shots.size),
                "Rendered shot ${idx + 1}/${plan.shots.size}",
                "      ${how.label} shot ${idx + 1}/${plan.shots.size} (${"%.2f".format(shot.refDurationSec)}s${if (src.isImage) ", image" else if (shot.freezeSegments.isNotEmpty()) ", freeze" else ""})",
            )
            segment
        }
        val inUse = segFiles.map { it.name }.toSet()
        segDir.listFiles().orEmpty().filter { it.name !in inUse }.forEach { it.delete() }

        val concatFile = File(segDir, "tmp_concat.txt")
        concatFile.writeText(concatList(segFiles))
        val videoOnly = File(segDir, "tmp_video.mp4")
        FfmpegRunner.runFfmpeg(
            context, jobId,
            listOf("-y", "-hide_banner", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", concatFile.absolutePath, "-c", "copy", videoOnly.absolutePath),
        )

        // Under another name until it's whole. Killed partway, Android would leave
        // half a video among the finished ones.
        val made = File(unfinishedDir().apply { mkdirs() }, "video.mp4.part")
        val lengthSec = frames.sum() / fps
        val useOgAudio = plan.render.audioMode == AudioMode.OG &&
            plan.shots.any { sourcesMap[it.sourceId]?.hasAudio == true }
        val muxArgs = if (useOgAudio) {
            onProgress(93f, "Adding original audio…", "      Collecting each shot's original audio…")
            val audioList = renderOgAudio(context, jobId, plan, sourcesMap, frames.map { it / fps }, segDir) { i ->
                onProgress(93f, "Adding original audio…", "      No usable audio for shot ${i + 1}; left silent")
            }
            RecreatorFilterBuilder.buildOgAudioMuxArgs(videoOnly.absolutePath, audioList.absolutePath, made.absolutePath, lengthSec)
        } else {
            RecreatorFilterBuilder.buildMuxArgs(
                videoOnlyPath = videoOnly.absolutePath,
                refPath = plan.refPath,
                refHasAudio = plan.refHasAudio,
                refAudioCodec = plan.refAudioCodec,
                audioMode = plan.render.audioMode,
                outputPath = made.absolutePath,
                refRanges = RecreatorEditing.refRanges(plan.shots),
                refDurationSec = plan.refDurationSec,
                lengthSec = lengthSec,
            )
        }
        val outFile = try {
            FfmpegRunner.runFfmpeg(context, jobId, muxArgs)
            val name = Filenames.sanitizeBase(RecreatorProjects.name(context, projectId))
            OutputFiles.save(made, YtDlpSource.outputDirectory(), "$name recreated", extension = "mp4")
        } finally {
            dropUnfinished()
            segDir.listFiles().orEmpty().filter { it.name.startsWith("tmp_") }.forEach { it.delete() }
        }
        RecreatorProjects.save(context, projectId, plan, outputPath = outFile.absolutePath)

        MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("video/mp4"), null)

        val gridFile = RecreatorProjects.verifyGrid(context, projectId)
        // Of the last render. If making the new ones fails, none is better than the wrong ones.
        RecreatorProjects.gridPages(gridFile).forEach { it.delete() }
        onProgress(95f, "Building verify grid…", "      Generating verify_grid.png contact sheet…")
        runCatching {
            var from = 0.0
            plan.shots.chunked(GRID_SHOTS).forEachIndexed { page, shots ->
                generateVerifyGrid(
                    context, jobId, plan, shots, page * GRID_SHOTS, from, outFile, RecreatorProjects.gridPage(gridFile, page + 1),
                )
                from += shots.sumOf { it.refDurationSec }
            }
        }

        // It's saved by now, whatever comes of looking at it.
        val outSec = try {
            FfmpegRunner.probeVideo(context, jobId, outFile.absolutePath).durationSec
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "can't read the finished video", e)
            lengthSec
        }
        onProgress(100f, "Done", "Saved $aspectLabel (${plan.render.outWidth}x${plan.render.outHeight}, ${"%.2f".format(outSec)}s) → ${outFile.name}")
        return RecreateResult(
            plan = plan,
            outputPath = outFile.absolutePath,
            verifyGridPath = gridFile.absolutePath,
            durationSec = outSec,
            refDurationSec = plan.refDurationSec,
        )
    }

    private fun fitInTile(srcW: Int, srcH: Int, tile: Int): Pair<Int, Int> {
        if (srcW <= 0 || srcH <= 0) return tile to tile
        return if (srcW >= srcH) {
            tile to even((tile.toDouble() * srcH / srcW).roundToInt()).coerceIn(16, tile)
        } else {
            even((tile.toDouble() * srcW / srcH).roundToInt()).coerceIn(16, tile) to tile
        }
    }

    private suspend fun generateVerifyGrid(
        context: Context,
        jobId: String,
        plan: EditPlan,
        shots: List<ShotPlan>,
        /** How many shots, and seconds of the finished video, come before [shots]. */
        shotsBefore: Int,
        secondsBefore: Double,
        outFile: File,
        gridFile: File,
    ) {
        val tile = 220
        val headH = 30
        val topH = 26
        val rowH = tile + headH
        val (recW, recH) = fitInTile(plan.render.outWidth, plan.render.outHeight, tile)
        val bmp = Bitmap.createBitmap(tile * 3, topH + rowH * max(1, shots.size), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(12, 12, 15))
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(235, 235, 238)
            textSize = 14f
            typeface = Typeface.MONOSPACE
        }
        canvas.drawText("REF (with text)", 10f, 18f, textPaint)
        canvas.drawText("OG (clean)", tile + 10f, 18f, textPaint)
        canvas.drawText("RECREATED ${plan.render.aspect.label}", tile * 2 + 10f, 18f, textPaint)

        val sourcesMap = plan.sources.associateBy { it.id }
        var outCursor = secondsBefore
        shots.forEachIndexed { i, shot ->
            val yTop = topH + i * rowH
            val barPaint = Paint().apply { color = Color.rgb(24, 24, 30) }
            canvas.drawRect(0f, yTop.toFloat(), (tile * 3).toFloat(), (yTop + headH).toFloat(), barPaint)
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (shot.isGoodMatch) Color.rgb(74, 222, 128) else Color.rgb(251, 191, 36)
                textSize = 13f
                typeface = Typeface.MONOSPACE
            }
            val ogSrc = sourcesMap[shot.sourceId]
            val tags = buildList {
                if (ogSrc?.isImage == true) add("IMG")
                if (shot.flip) add("FLIP")
                if (ogSrc?.isImage != true && shot.reverse) add("REV")
                if (ogSrc?.isImage != true && kotlin.math.abs(shot.speed - 1.0) > 0.04) add("${shot.speed}x")
                if (ogSrc?.isImage != true && shot.freezeSegments.isNotEmpty()) add("FREEZE")
                if (shot.effects.grayscale) add("B&W")
                if (shot.effects.sepia) add("SEPIA")
                if (shot.effects.glitch.isNotEmpty()) add("GLITCH")
                if (shot.effects.fadeIn.type != "none") add("IN:${shot.effects.fadeIn.type}")
                if (shot.effects.fadeOut.type != "none") add("OUT:${shot.effects.fadeOut.type}")
            }.joinToString(" ").ifBlank { "clean" }
            val ogLabel = if (shot.isMissing) "NOT FOUND" else if (shot.isBlank) "BLACK" else if (ogSrc?.isImage == true) "OG IMG" else "OG ${"%.1f".format(shot.ogStartSec)}-${"%.1f".format(shot.ogEndSec)}s"
            canvas.drawText(
                "Shot ${shotsBefore + i + 1} | $ogLabel | conf=${"%.2f".format(shot.confidence)} | $tags",
                8f,
                yTop + 20f,
                labelPaint,
            )

            val rMid = (shot.refStartSec + shot.refEndSec) / 2.0
            val oMid = if (ogSrc?.isImage == true) 0.0 else (shot.ogStartSec + shot.ogEndSec) / 2.0
            val cMid = outCursor + shot.refDurationSec / 2.0
            outCursor += shot.refDurationSec

            val ogPath = ogSrc?.path?.takeUnless { shot.isBlank }
            listOf(
                FfmpegRunner.decodeSingleFrame(context, jobId, plan.refPath, rMid, tile, tile),
                ogPath?.let { FfmpegRunner.decodeSingleFrame(context, jobId, it, oMid, tile, tile) },
                FfmpegRunner.decodeSingleFrame(context, jobId, outFile.absolutePath, cMid, recW, recH),
            ).forEachIndexed { col, frame ->
                if (frame != null) {
                    val tb = rgbToBitmap(frame)
                    val dx = col * tile + (tile - frame.width) / 2f
                    val dy = yTop + headH + (tile - frame.height) / 2f
                    canvas.drawBitmap(tb, dx, dy, null)
                    tb.recycle()
                }
            }
        }
        FileOutputStream(gridFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
        bmp.recycle()
    }

    private fun rgbToBitmap(frame: RgbFrame): Bitmap {
        val pixels = IntArray(frame.width * frame.height)
        val d = frame.data
        for (i in pixels.indices) {
            val r = d[i * 3].toInt() and 0xFF
            val g = d[i * 3 + 1].toInt() and 0xFF
            val b = d[i * 3 + 2].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
    }
}
