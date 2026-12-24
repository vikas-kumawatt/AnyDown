package com.anydown.downloader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.anydown.downloader.domain.Filenames
import com.anydown.downloader.domain.recreator.RecreatorEditing
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.even
import com.anydown.downloader.domain.recreator.RecreatorSampling
import com.anydown.downloader.domain.recreator.RecreatorVision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure on-device orchestrator for Meme Compilation Recreator inside AnyDown.
 *
 * Zero AI, zero network, zero extra native binaries — runs entirely through
 * [RecreatorVision] + [RecreatorFilterBuilder] + AnyDown's bundled [FfmpegRunner].
 */
object RecreatorEngine {

    private const val LONG_MOVIE_THRESHOLD_SEC = 1200.0 // 20+ min uses nokey/noref fast scan
    private const val ANALYSIS_W = 160
    private const val SEARCH_W = 144

    /** A WAV no bigger than this holds no sound. */
    private const val WAV_HEADER_BYTES = 100L

    /**
     * Memory allowed for each set of decoded frames. Several sets are held at
     * once, inside an app heap that can be as small as 256 MB.
     */
    private const val REF_FRAMES_BYTES = 48L * 1024 * 1024
    private const val LONG_INDEX_BYTES = 32L * 1024 * 1024

    data class RecreateRequest(
        val jobId: String,
        val projectId: String,
        val name: String,
        val refUri: Uri,
        val ogUris: List<Uri>,
        val preset: QualityPreset,
        val aspect: OutputAspect = OutputAspect.SQUARE,
        val cropMode: CropMode,
        val audioMode: AudioMode,
        val autoTiming: Boolean = true,
    )

    data class RecreateResult(
        val plan: EditPlan,
        val outputPath: String,
        val verifyGridPath: String,
        val durationSec: Double,
        val refDurationSec: Double,
    )

    private fun outputFile(): File {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "AnyDown",
        ).apply { mkdirs() }
        val stamp = System.currentTimeMillis() / 1000
        return File(dir, "AnyDown_Recreate_$stamp.mp4")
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
    ): File = withContext(Dispatchers.IO) {
        if (uri.scheme == "file" && uri.path != null) {
            val f = File(uri.path!!)
            if (f.isFile) return@withContext f
        }
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output, bufferSize = 256 * 1024) }
        } ?: throw IllegalStateException("Could not open selected video: $uri")
        dest
    }

    /** Says so up front, rather than failing most of the way through a copy. */
    private fun checkSpace(context: Context, uris: List<Uri>, dir: File) {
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

    private fun candidateRankScore(c: RecreatorVision.CandidateMatch): Float =
        c.score - 0.045f * (c.zoom - 1.0).toFloat()

    /**
     * Best match of a shot's [anchors] within each frame, best frame first.
     *
     * This is where most of a recreate goes, and frames don't depend on each
     * other, so it runs on every core.
     */
    private suspend fun scoreFrames(
        frames: List<RgbFrame>,
        times: List<Double>,
        sourceId: String,
        anchors: List<Pair<RgbFrame, BooleanArray>>,
        scales: DoubleArray,
    ): List<RecreatorVision.CandidateMatch> = withContext(Dispatchers.Default) {
        frames.indices.map { fi ->
            async {
                anchors.map { (ref, mask) ->
                    val m = RecreatorVision.matchTemplateMultiZoom(ref, mask, frames[fi], scales)
                    RecreatorVision.CandidateMatch(
                        sourceId, times[fi], m.cxNorm, m.cyNorm, m.zoom, m.flipped, m.score,
                    )
                }.maxByOrNull(::candidateRankScore)
            }
        }.awaitAll().filterNotNull().sortedByDescending(::candidateRankScore)
    }

    /** Works out which part of which source each shot of the meme came from. */
    suspend fun buildPlan(
        context: Context,
        req: RecreateRequest,
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): EditPlan {
        RecreatorProjects.cleanUp(context, openId = req.projectId)
        val inputsDir = RecreatorProjects.inputs(context, req.projectId)
        checkSpace(context, req.ogUris + req.refUri, inputsDir)

        onProgress(2f, "Preparing media…", "[1/5] Preparing reference and OG source(s)…")
        val refLocal = copyUriToWork(context, req.refUri, File(inputsDir, "ref_input.mp4"))
        val refMeta = FfmpegRunner.probeVideo(context, req.jobId, refLocal.absolutePath)
        onProgress(6f, "Probed reference", "      Reference: ${refMeta.width}x${refMeta.height}, ${"%.2f".format(refMeta.durationSec)}s, audio=${refMeta.audioCodec.ifBlank { "none" }}")

        val sources = mutableListOf<SourceMeta>()
        req.ogUris.forEachIndexed { idx, uri ->
            val mime = runCatching { context.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
            val name = queryDisplayName(context, uri, if (mime.startsWith("image/")) "og_$idx.jpg" else "og_$idx.mp4")
            val ext = resolveSourceExtension(context, uri, name, mime)
            val local = copyUriToWork(context, uri, File(inputsDir, "og_${idx}.$ext"))
            val meta = FfmpegRunner.probeVideo(context, req.jobId, local.absolutePath)
            val isImg = isImageSource(ext, mime, meta)
            val ab = if (isImg) {
                ActiveBox.full(meta.width, meta.height)
            } else {
                // Detect OG letterbox/pillarbox bars from sparse samples
                val abW = 128
                val abH = even((meta.height * abW / meta.width.toDouble()).roundToInt()).coerceAtLeast(32)
                val abFps = (12.0 / meta.durationSec.coerceAtLeast(1.0)).coerceIn(0.02, 2.0)
                val abSamples = FfmpegRunner.decodeRgbFrames(
                    context, req.jobId, local.absolutePath, abW, abH, fps = abFps, maxFrames = 14,
                )
                RecreatorVision.detectActiveBox(abSamples, meta.width, meta.height)
            }
            sources += SourceMeta(
                id = "og_$idx",
                displayName = name,
                path = local.absolutePath,
                width = meta.width,
                height = meta.height,
                fps = if (isImg) refMeta.fps else meta.fps,
                durationSec = if (isImg) 0.0 else meta.durationSec,
                hasAudio = if (isImg) false else meta.hasAudio,
                activeBox = ab,
                isImage = isImg,
            )
            onProgress(
                10f + idx * 4f,
                "Probed ${name.take(24)}",
                if (isImg) {
                    "      Source og_$idx ($name): ${meta.width}x${meta.height}, still image"
                } else {
                    "      Source og_$idx ($name): ${meta.width}x${meta.height}, ${"%.1f".format(meta.durationSec)}s, active=${ab.w}x${ab.h}"
                },
            )
        }

        // Step 2: Analyze reference (active box, text ignore mask, shot cuts)
        onProgress(20f, "Analyzing reference…", "[2/5] Detecting active box, meme-text mask & cuts…")
        val refSampleH = even((refMeta.height * ANALYSIS_W / refMeta.width.toDouble()).roundToInt()).coerceAtLeast(48)
        val layoutFps = (24.0 / refMeta.durationSec.coerceAtLeast(1.0)).coerceAtMost(4.0)
        val layoutFrames = FfmpegRunner.decodeRgbFrames(
            context, req.jobId, refLocal.absolutePath, ANALYSIS_W, refSampleH, fps = layoutFps, maxFrames = 32,
        )
        val refActiveBox = RecreatorVision.detectActiveBox(layoutFrames, refMeta.width, refMeta.height)
        val cropStr = "crop=${even(refActiveBox.w)}:${even(refActiveBox.h)}:${(refActiveBox.x - refActiveBox.x % 2).coerceAtLeast(0)}:${(refActiveBox.y - refActiveBox.y % 2).coerceAtLeast(0)}"
        val actH = even((refActiveBox.h * ANALYSIS_W / refActiveBox.w.toDouble()).roundToInt()).coerceAtLeast(48)
        val refBudget = RecreatorSampling.frameBudget(ANALYSIS_W, actH, REF_FRAMES_BYTES, min = 360, max = 900)
        val analysisFps = RecreatorSampling.evenFps(
            refMeta.durationSec, refBudget, maxFps = min(6.0, refMeta.fps).coerceAtLeast(3.0),
        )
        val refFrames = FfmpegRunner.decodeRgbFrames(
            context, req.jobId, refLocal.absolutePath,
            outW = ANALYSIS_W, outH = actH,
            fps = analysisFps,
            cropFilter = cropStr,
            maxFrames = refBudget,
        )
        val effFps = if (refFrames.isNotEmpty()) refFrames.size / refMeta.durationSec.coerceAtLeast(0.1) else analysisFps
        val textMask = RecreatorVision.buildTextIgnoreMask(refFrames)
        val maskRatio = textMask.count { it }.toDouble() / max(1, textMask.size)
        val shotRanges = RecreatorVision.detectShots(refFrames, effFps, textMask, minShotSec = 0.25)
        onProgress(
            32f,
            "Found ${shotRanges.size} shot(s)",
            "      Found ${shotRanges.size} shot(s), active=${refActiveBox.w}x${refActiveBox.h} @ y=${refActiveBox.y}, mask=${"%.1f".format(maskRatio * 100)}%",
        )

        // Step 3: Index OG source frames for fast search (nokey for long movies >= 20 min, 1 frame for images)
        onProgress(36f, "Indexing OG source(s)…", "[3/5] Indexing OG frames & matching shots…")
        data class IndexedSource(
            val meta: SourceMeta,
            val frames: List<RgbFrame>,
            val times: List<Double>,
            val usedNokey: Boolean,
        )
        val longSourceCount = sources.count { !it.isImage && it.durationSec >= LONG_MOVIE_THRESHOLD_SEC }
        fun longBudget(height: Int): Int = RecreatorSampling.frameBudget(
            SEARCH_W, height, LONG_INDEX_BYTES / max(1, longSourceCount), min = 120, max = 900,
        )
        val indexedSources = sources.mapIndexed { sIdx, src ->
            val srcAb = src.activeBox ?: ActiveBox.full(src.width, src.height)
            val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
            val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
            val isLong = !src.isImage && src.durationSec >= LONG_MOVIE_THRESHOLD_SEC
            val idxBudget = if (isLong) longBudget(sH) else 320
            // Clips aim for about 180 frames, at least one every 2 s.
            val idxFps = if (isLong) {
                RecreatorSampling.evenFps(src.durationSec, idxBudget, maxFps = 2.5)
            } else {
                RecreatorSampling.evenFps(
                    src.durationSec, idxBudget, maxFps = (180.0 / src.durationSec.coerceAtLeast(1.0)).coerceIn(0.5, 2.5),
                )
            }
            val frames = when {
                src.isImage -> FfmpegRunner.decodeRgbFrames(
                    context, req.jobId, src.path, SEARCH_W, sH, maxFrames = 1,
                )
                isLong -> {
                    onProgress(
                        38f + sIdx * 8f,
                        "Keyframe scan (${src.displayName.take(18)})…",
                        "      Long movie (>=20m): using fast -skip_frame nokey index for ${src.id}…",
                    )
                    FfmpegRunner.decodeRgbFrames(
                        context, req.jobId, src.path, SEARCH_W, sH,
                        fps = idxFps, skipFrame = "nokey", cropFilter = sCrop, maxFrames = idxBudget,
                    )
                }
                else -> FfmpegRunner.decodeRgbFrames(
                    context, req.jobId, src.path, SEARCH_W, sH,
                    fps = idxFps, cropFilter = sCrop, maxFrames = idxBudget,
                )
            }
            val times = if (src.isImage) List(frames.size) { 0.0 }
            else RecreatorSampling.frameTimes(frames.size, idxFps, startSec = 0.0, durationSec = src.durationSec)
            onProgress(
                46f + sIdx * 4f,
                "Indexed ${src.id}",
                if (src.isImage) "      Indexed still image for ${src.id}" else "      Indexed ${frames.size} frame(s) for ${src.id} (nokey=$isLong)",
            )
            IndexedSource(src, frames, times, isLong)
        }

        // Step 4: Match each shot (coarse top-K -> dense speed/reverse/freeze DP alignment -> effects)
        val shots = mutableListOf<ShotPlan>()
        val topK = 5
        val fineFps = 10.0
        val zoomScales = doubleArrayOf(1.0, 0.83, 0.69, 0.57, 0.48) // zooms ~1.0x .. 2.08x
        val refTimeStep = 1.0 / effFps.coerceAtLeast(0.01)

        // The second look at a long movie decodes all of it, so it happens at most
        // once, and only if some shot needs it. Its samples fall halfway between
        // the index's, which doubles how closely the movie is covered.
        val sweeps = HashMap<String, Pair<List<RgbFrame>, List<Double>>>()
        suspend fun sweepOf(src: SourceMeta): Pair<List<RgbFrame>, List<Double>> {
            sweeps[src.id]?.let { return it }
            val srcAb = src.activeBox ?: ActiveBox.full(src.width, src.height)
            val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
            val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
            val budget = longBudget(sH)
            val fps = RecreatorSampling.evenFps(src.durationSec, budget, maxFps = 2.5)
            val start = 0.5 / fps
            val frames = FfmpegRunner.decodeRgbFrames(
                context, req.jobId, src.path, SEARCH_W, sH,
                fps = fps, startSec = start, skipFrame = "noref", cropFilter = sCrop, maxFrames = budget,
            )
            return (frames to RecreatorSampling.frameTimes(frames.size, fps, start, src.durationSec))
                .also { sweeps[src.id] = it }
        }

        shotRanges.forEachIndexed { i, range ->
            val sStart = range.startIdx.coerceIn(0, refFrames.lastIndex)
            val sEnd = (range.endIdx + 1).coerceIn(sStart + 1, refFrames.size)
            val sFrames = refFrames.subList(sStart, sEnd)
            val shotBox = RecreatorVision.detectShotActiveBox(sFrames, refActiveBox)
            val (croppedShotFrames, shotMask) = if (shotBox != refActiveBox) {
                val relX = ((shotBox.x - refActiveBox.x).toDouble() / refActiveBox.w * ANALYSIS_W).roundToInt().coerceIn(0, ANALYSIS_W - 2)
                val relY = ((shotBox.y - refActiveBox.y).toDouble() / refActiveBox.h * actH).roundToInt().coerceIn(0, actH - 2)
                val relW = (shotBox.w.toDouble() / refActiveBox.w * ANALYSIS_W).roundToInt().coerceIn(2, ANALYSIS_W - relX)
                val relH = (shotBox.h.toDouble() / refActiveBox.h * actH).roundToInt().coerceIn(2, actH - relY)
                val relBox = ActiveBox(relX, relY, relW, relH)
                val slicedMask = BooleanArray(relW * relH)
                for (yy in 0 until relH) {
                    for (xx in 0 until relW) {
                        slicedMask[yy * relW + xx] = textMask[(relY + yy) * ANALYSIS_W + (relX + xx)]
                    }
                }
                sFrames.map { RecreatorVision.crop(it, relBox) } to slicedMask
            } else {
                sFrames to textMask
            }

            // Pick informative (non-flash, non-black) anchor frames for coarse & keyframe matching
            val anchorIdxs = RecreatorVision.pickInformativeIndices(croppedShotFrames, shotMask, k = 3)
            val smallAnchors = anchorIdxs.map { ai ->
                val rf = croppedShotFrames[ai]
                val tw = min(64, rf.width)
                val th = min(64, max(24, (rf.height * tw / max(1, rf.width))))
                RecreatorVision.resize(rf, tw, th) to
                    RecreatorVision.resizeMask(shotMask, rf.width, rf.height, tw, th)
            }

            val shotDur = (range.endSec - range.startSec).coerceAtLeast(0.08)
            val minGap = max(2.0, shotDur * 1.2)
            val allCands = mutableListOf<RecreatorVision.CandidateMatch>()

            for (idxSrc in indexedSources) {
                val scored = scoreFrames(idxSrc.frames, idxSrc.times, idxSrc.meta.id, smallAnchors, zoomScales)
                val picked = mutableListOf<RecreatorVision.CandidateMatch>()
                for (c in scored) {
                    if (idxSrc.meta.isImage || picked.none { kotlin.math.abs(it.ogCenterSec - c.ogCenterSec) < minGap }) {
                        picked += c
                        if (picked.size >= if (idxSrc.meta.isImage) 1 else topK) break
                    }
                }
                allCands += picked
            }
            allCands.sortByDescending(::candidateRankScore)
            val topCands = allCands.take(topK).toMutableList()
            var bestCoarseScore = topCands.firstOrNull()?.score ?: -1f

            // Automatic -skip_frame noref fallback sweep if long movie confidence < 0.58
            var matchMethod = if (indexedSources.any { it.usedNokey }) "nokey_fine_dp" else "coarse_fine_dp"
            if (bestCoarseScore < 0.58f && indexedSources.any { it.usedNokey }) {
                onProgress(
                    50f + 22f * i / max(1, shotRanges.size),
                    "Sweeping shot ${i + 1}…",
                    "      Shot $i low keyframe conf (${"%.2f".format(bestCoarseScore)}); running -skip_frame noref sweep…",
                )
                for (idxSrc in indexedSources.filter { it.usedNokey }) {
                    val (sweep, sweepTimes) = sweepOf(idxSrc.meta)
                    val scored = scoreFrames(sweep, sweepTimes, idxSrc.meta.id, smallAnchors, zoomScales)
                    val picked = mutableListOf<RecreatorVision.CandidateMatch>()
                    for (c in scored) {
                        if (picked.none { kotlin.math.abs(it.ogCenterSec - c.ogCenterSec) < minGap }) {
                            picked += c
                            if (picked.size >= topK) break
                        }
                    }
                    if ((picked.firstOrNull()?.score ?: -1f) > bestCoarseScore) {
                        matchMethod = "noref_fine_dp"
                        bestCoarseScore = picked.first().score
                    }
                    topCands += picked
                }
                topCands.sortByDescending(::candidateRankScore)
            }

            // Refine top candidate windows with dense speed / reverse / freeze-frame DP alignment
            val refTimesArr = DoubleArray(croppedShotFrames.size) { k -> range.startSec + k * refTimeStep }
            val candidatesToRefine = topCands.take(if (indexedSources.any { it.usedNokey }) 3 else topK)
            data class RefinedMatch(
                val cand: RecreatorVision.CandidateMatch,
                val align: RecreatorVision.TimingAlignment,
                val combinedScore: Float,
                val ogAlignedFrames: List<RgbFrame>,
                val cropBox: ActiveBox,
                val isImage: Boolean,
            )
            var bestRefined: RefinedMatch? = null
            val refAr = croppedShotFrames.first().width.toDouble() / max(1, croppedShotFrames.first().height)

            if (req.autoTiming) {
                for (cand in candidatesToRefine) {
                    val srcMeta = sources.first { it.id == cand.sourceId }
                    if (srcMeta.isImage) {
                        val imgFrames = indexedSources.firstOrNull { it.meta.id == cand.sourceId }?.frames.orEmpty()
                        val imgFr = imgFrames.firstOrNull() ?: continue
                        val cropBox = RecreatorVision.aspectCropBox(imgFr.width, imgFr.height, refAr, cand.cxNorm, cand.cyNorm, cand.zoom)
                        val c = RecreatorVision.crop(imgFr, cropBox)
                        val aligned = listOf(if (cand.flipped) RecreatorVision.flipHorizontal(c) else c)
                        val combinedScore = candidateRankScore(cand)
                        if (bestRefined == null || combinedScore > bestRefined.combinedScore) {
                            val imgAlign = RecreatorVision.TimingAlignment(
                                speed = 1.0,
                                reverse = false,
                                freezeSegments = emptyList(),
                                ogStartSec = 0.0,
                                ogEndSec = shotDur,
                                confidence = cand.score,
                                rankScore = combinedScore,
                            )
                            bestRefined = RefinedMatch(cand, imgAlign, combinedScore, aligned, cropBox, isImage = true)
                        }
                        continue
                    }
                    val srcAb = srcMeta.activeBox ?: ActiveBox.full(srcMeta.width, srcMeta.height)
                    val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
                    val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
                    // A keyframe stands in for everything until the next one, so the
                    // real moment can be a few seconds away from where it was indexed.
                    val fromKeyframes = indexedSources.any { it.meta.id == srcMeta.id && it.usedNokey }
                    val pad = max(if (fromKeyframes) 6.0 else 2.0, shotDur * 2.2)
                    val winStart = (cand.ogCenterSec - pad).coerceAtLeast(0.0)
                    val winEnd = (cand.ogCenterSec + pad).coerceAtMost(srcMeta.durationSec)
                    val winDur = (winEnd - winStart).coerceAtLeast(0.2)
                    val winFps = RecreatorSampling.evenFps(winDur, maxFrames = 220, maxFps = fineFps)
                    val ogWin = FfmpegRunner.decodeRgbFrames(
                        context, req.jobId, srcMeta.path, SEARCH_W, sH,
                        fps = winFps, startSec = winStart, durationSec = winDur,
                        cropFilter = sCrop, maxFrames = 220,
                    )
                    if (ogWin.size < 2) continue
                    val ogTimesArr = DoubleArray(ogWin.size) { j -> winStart + j / winFps }

                    // Localize exact crop only if zoom-adjusted template score matches/beats the coarse candidate
                    val (midRef, midMask) = smallAnchors[smallAnchors.size / 2]
                    val midDesc = RecreatorVision.makeDescriptor(midRef, size = 24, mask = midMask)
                    val coarseBox = RecreatorVision.aspectCropBox(SEARCH_W, sH, refAr, cand.cxNorm, cand.cyNorm, cand.zoom)
                    var bestWinIdx = 0
                    var bestRough = -2f
                    ogWin.forEachIndexed { j, fr ->
                        val c = RecreatorVision.crop(fr, coarseBox)
                        val o = if (cand.flipped) RecreatorVision.flipHorizontal(c) else c
                        val d = RecreatorVision.dot(midDesc, RecreatorVision.makeDescriptor(o, size = 24))
                        if (d > bestRough) { bestRough = d; bestWinIdx = j }
                    }
                    val loc = RecreatorVision.matchTemplateMultiZoom(
                        refFrame = midRef,
                        mask = midMask,
                        ogFrame = ogWin[bestWinIdx],
                        scales = zoomScales,
                    )
                    val locAdj = loc.score - 0.045f * (loc.zoom - 1.0).toFloat()
                    val refinedCand = if (locAdj >= candidateRankScore(cand) - 0.02f) {
                        cand.copy(
                            cxNorm = loc.cxNorm,
                            cyNorm = loc.cyNorm,
                            zoom = loc.zoom,
                            flipped = loc.flipped,
                            score = max(cand.score, loc.score),
                        )
                    } else {
                        cand
                    }
                    val align = RecreatorVision.alignShotTiming(
                        refFrames = croppedShotFrames,
                        refTimes = refTimesArr,
                        ogFrames = ogWin,
                        ogTimes = ogTimesArr,
                        mask = shotMask,
                        flipped = refinedCand.flipped,
                        cxNorm = refinedCand.cxNorm,
                        cyNorm = refinedCand.cyNorm,
                        zoom = refinedCand.zoom,
                    )
                    // Keep strong color+gray template weight so wrong-color scenes cannot hijack Candidate #1
                    val combinedScore = 0.55f * candidateRankScore(refinedCand) + 0.45f * align.confidence +
                        if (!align.reverse) 0.02f else 0f
                    if (bestRefined == null || combinedScore > bestRefined.combinedScore) {
                        val cropBox = RecreatorVision.aspectCropBox(SEARCH_W, sH, refAr, refinedCand.cxNorm, refinedCand.cyNorm, refinedCand.zoom)
                        val sIdx0 = ogTimesArr.indexOfFirst { it >= align.ogStartSec - 0.05 }.coerceAtLeast(0)
                        val sIdx1 = ogTimesArr.indexOfLast { it <= align.ogEndSec + 0.05 }.coerceAtLeast(sIdx0)
                        val span = ogWin.subList(sIdx0, (sIdx1 + 1).coerceAtMost(ogWin.size))
                            .map { fr ->
                                val c = RecreatorVision.crop(fr, cropBox)
                                if (refinedCand.flipped) RecreatorVision.flipHorizontal(c) else c
                            }
                        val aligned = if (align.reverse) span.reversed() else span
                        bestRefined = RefinedMatch(refinedCand, align, combinedScore, aligned, cropBox, isImage = false)
                    }
                }
            }

            val finalShot = if (bestRefined != null && (bestRefined.isImage || bestRefined.align.confidence >= 0.45f)) {
                val rc = bestRefined.cand
                val al = bestRefined.align
                val effects = RecreatorVision.detectShotEffects(
                    refShotFrames = croppedShotFrames,
                    ogShotFrames = bestRefined.ogAlignedFrames,
                    mask = shotMask,
                    refFps = effFps,
                )
                ShotPlan(
                    id = i,
                    refStartSec = range.startSec,
                    refEndSec = range.endSec,
                    sourceId = rc.sourceId,
                    ogStartSec = if (bestRefined.isImage) 0.0 else al.ogStartSec,
                    ogEndSec = if (bestRefined.isImage) shotDur else al.ogEndSec,
                    speed = if (bestRefined.isImage) 1.0 else al.speed,
                    reverse = if (bestRefined.isImage) false else al.reverse,
                    flip = rc.flipped,
                    freezeSegments = if (bestRefined.isImage) emptyList() else al.freezeSegments,
                    crop = CropSpec(rc.cxNorm, rc.cyNorm, rc.zoom.coerceIn(1.0, 2.2)),
                    activeBox = shotBox,
                    confidence = if (bestRefined.isImage) rc.score.toDouble().coerceIn(0.0, 1.0)
                    else (0.55 * rc.score + 0.45 * al.confidence).coerceIn(0.0, 1.0),
                    matchMethod = if (bestRefined.isImage) "image_match" else matchMethod,
                    effects = effects,
                )
            } else {
                // Direct color+gray match (v1.8.1 behavior) when autoTiming is off or alignment confidence is weak
                val fallback = topCands.firstOrNull() ?: RecreatorVision.CandidateMatch(sources.first().id, 0.0, 0.5, 0.5, 1.0, false, 0f)
                val srcMeta = sources.first { it.id == fallback.sourceId }
                val ogStart = if (srcMeta.isImage) 0.0 else {
                    (fallback.ogCenterSec - shotDur / 2.0).coerceIn(0.0, (srcMeta.durationSec - 0.1).coerceAtLeast(0.0))
                }
                val ogEnd = if (srcMeta.isImage) shotDur else (ogStart + shotDur).coerceAtMost(srcMeta.durationSec)
                val srcAb = srcMeta.activeBox ?: ActiveBox.full(srcMeta.width, srcMeta.height)
                val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
                val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
                val ogDirect = if (srcMeta.isImage) {
                    FfmpegRunner.decodeRgbFrames(
                        context, req.jobId, srcMeta.path, SEARCH_W, sH, maxFrames = 1,
                    )
                } else {
                    FfmpegRunner.decodeRgbFrames(
                        context, req.jobId, srcMeta.path, SEARCH_W, sH,
                        fps = effFps.coerceIn(2.0, 6.0), startSec = ogStart, durationSec = (ogEnd - ogStart).coerceAtLeast(0.2),
                        cropFilter = sCrop, maxFrames = 60,
                    )
                }
                val cropBox = RecreatorVision.aspectCropBox(SEARCH_W, sH, refAr, fallback.cxNorm, fallback.cyNorm, fallback.zoom)
                val ogAligned = ogDirect.map { fr ->
                    val c = RecreatorVision.crop(fr, cropBox)
                    if (fallback.flipped) RecreatorVision.flipHorizontal(c) else c
                }
                val effects = if (ogAligned.isNotEmpty()) {
                    RecreatorVision.detectShotEffects(croppedShotFrames, ogAligned, shotMask, refFps = effFps)
                } else ShotEffects()
                ShotPlan(
                    id = i,
                    refStartSec = range.startSec,
                    refEndSec = range.endSec,
                    sourceId = fallback.sourceId,
                    ogStartSec = ogStart,
                    ogEndSec = ogEnd,
                    speed = 1.0,
                    reverse = false,
                    flip = fallback.flipped,
                    crop = CropSpec(fallback.cxNorm, fallback.cyNorm, fallback.zoom.coerceIn(1.0, 2.2)),
                    activeBox = shotBox,
                    confidence = fallback.score.toDouble().coerceIn(0.0, 1.0),
                    matchMethod = when {
                        srcMeta.isImage -> "image_match"
                        !req.autoTiming -> "direct_color_ncc"
                        else -> "direct_fallback"
                    },
                    effects = effects,
                )
            }
            shots += finalShot
            onProgress(
                52f + 22f * (i + 1) / max(1, shotRanges.size),
                "Matched shot ${i + 1}/${shotRanges.size}",
                "      Shot ${i + 1}/${shotRanges.size}: ${finalShot.sourceId} ${"%.2f".format(finalShot.ogStartSec)}-${"%.2f".format(finalShot.ogEndSec)}s " +
                    "spd=${finalShot.speed}x z=${"%.2f".format(finalShot.crop.zoom)} flip=${finalShot.flip} rev=${finalShot.reverse} frz=${finalShot.freezeSegments.size} conf=${"%.2f".format(finalShot.confidence)} [${finalShot.matchMethod}]",
            )
        }

        val plan = EditPlan(
            refPath = refMeta.path,
            refWidth = refMeta.width,
            refHeight = refMeta.height,
            refFps = refMeta.fps,
            refDurationSec = refMeta.durationSec,
            refHasAudio = refMeta.hasAudio,
            refAudioCodec = refMeta.audioCodec,
            refActiveBox = refActiveBox,
            textMaskRatio = maskRatio,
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
            shots = shots,
        )
        RecreatorProjects.save(context, req.projectId, plan, name = req.name)
        return plan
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
    ): Pair<File, Boolean> {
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
        if (segment.length() > 0) return segment to true

        val temps = mutableListOf<File>()
        try {
            val parts = freezes.indices.map { i ->
                File(segDir, "tmp_${key}_$i.mp4").also {
                    temps += it
                    FfmpegRunner.runFfmpeg(context, jobId, partArgs(i, it.absolutePath))
                }
            }
            val list = File(segDir, "tmp_$key.txt").also { temps += it }
            if (parts.isNotEmpty()) list.writeText(concatList(parts))
            // Renamed only once complete, or a cancelled render would be reused.
            val part = File(segDir, "tmp_$key.mp4").also { temps += it }
            FfmpegRunner.runFfmpeg(context, jobId, finalArgs(list.absolutePath, part.absolutePath))
            check(part.renameTo(segment)) { "Could not save a rendered shot." }
        } finally {
            temps.forEach { it.delete() }
        }
        return segment to false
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
            val (segment, reused) = renderShot(context, jobId, src, shot, plan.render, frames[idx], segDir)
            onProgress(
                76f + 16f * (idx + 1) / max(1, plan.shots.size),
                "Rendered shot ${idx + 1}/${plan.shots.size}",
                "      ${if (reused) "Unchanged" else "Rendered"} shot ${idx + 1}/${plan.shots.size} (${"%.2f".format(shot.refDurationSec)}s${if (src.isImage) ", image" else if (shot.freezeSegments.isNotEmpty()) ", freeze" else ""})",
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

        val outFile = outputFile()
        val useOgAudio = plan.render.audioMode == AudioMode.OG &&
            plan.shots.any { sourcesMap[it.sourceId]?.hasAudio == true }
        val muxArgs = if (useOgAudio) {
            onProgress(93f, "Adding original audio…", "      Collecting each shot's original audio…")
            val audioList = renderOgAudio(context, jobId, plan, sourcesMap, frames.map { it / fps }, segDir) { i ->
                onProgress(93f, "Adding original audio…", "      No usable audio for shot ${i + 1}; left silent")
            }
            RecreatorFilterBuilder.buildOgAudioMuxArgs(videoOnly.absolutePath, audioList.absolutePath, outFile.absolutePath)
        } else {
            RecreatorFilterBuilder.buildMuxArgs(
                videoOnlyPath = videoOnly.absolutePath,
                refPath = plan.refPath,
                refHasAudio = plan.refHasAudio,
                refAudioCodec = plan.refAudioCodec,
                audioMode = plan.render.audioMode,
                outputPath = outFile.absolutePath,
                refRanges = RecreatorEditing.refRanges(plan.shots),
                refDurationSec = plan.refDurationSec,
            )
        }
        try {
            FfmpegRunner.runFfmpeg(context, jobId, muxArgs)
        } catch (e: Exception) {
            // Cancelled or failed partway: don't leave a broken video in Downloads.
            outFile.delete()
            throw e
        } finally {
            segDir.listFiles().orEmpty().filter { it.name.startsWith("tmp_") }.forEach { it.delete() }
        }
        RecreatorProjects.save(context, projectId, plan, outputPath = outFile.absolutePath)

        MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("video/mp4"), null)

        val gridFile = RecreatorProjects.verifyGrid(context, projectId)
        onProgress(95f, "Building verify grid…", "      Generating verify_grid.png contact sheet…")
        runCatching { generateVerifyGrid(context, jobId, plan, outFile, gridFile) }

        val outMeta = FfmpegRunner.probeVideo(context, jobId, outFile.absolutePath)
        onProgress(100f, "Done", "Saved $aspectLabel (${outMeta.width}x${outMeta.height}, ${"%.2f".format(outMeta.durationSec)}s) → ${outFile.name}")
        return RecreateResult(
            plan = plan,
            outputPath = outFile.absolutePath,
            verifyGridPath = gridFile.absolutePath,
            durationSec = outMeta.durationSec,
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
        outFile: File,
        gridFile: File,
    ) {
        val tile = 220
        val headH = 30
        val topH = 26
        val rowH = tile + headH
        val (recW, recH) = fitInTile(plan.render.outWidth, plan.render.outHeight, tile)
        val bmp = Bitmap.createBitmap(tile * 3, topH + rowH * max(1, plan.shots.size), Bitmap.Config.ARGB_8888)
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
        var outCursor = 0.0
        plan.shots.forEachIndexed { i, shot ->
            val yTop = topH + i * rowH
            val barPaint = Paint().apply { color = Color.rgb(24, 24, 30) }
            canvas.drawRect(0f, yTop.toFloat(), (tile * 3).toFloat(), (yTop + headH).toFloat(), barPaint)
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (shot.confidence >= 0.6) Color.rgb(74, 222, 128) else Color.rgb(251, 191, 36)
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
                if (shot.effects.fadeIn.type != "none") add("IN:${shot.effects.fadeIn.type}")
                if (shot.effects.fadeOut.type != "none") add("OUT:${shot.effects.fadeOut.type}")
            }.joinToString(" ").ifBlank { "clean" }
            val ogLabel = if (ogSrc?.isImage == true) "OG IMG" else "OG ${"%.1f".format(shot.ogStartSec)}-${"%.1f".format(shot.ogEndSec)}s"
            canvas.drawText(
                "Shot ${i + 1} | $ogLabel | conf=${"%.2f".format(shot.confidence)} | $tags",
                8f,
                yTop + 20f,
                labelPaint,
            )

            val rMid = (shot.refStartSec + shot.refEndSec) / 2.0
            val oMid = if (ogSrc?.isImage == true) 0.0 else (shot.ogStartSec + shot.ogEndSec) / 2.0
            val cMid = outCursor + shot.refDurationSec / 2.0
            outCursor += shot.refDurationSec

            val ogPath = ogSrc?.path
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
