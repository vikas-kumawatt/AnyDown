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
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.even
import com.anydown.downloader.domain.recreator.RecreatorVision
import kotlinx.coroutines.Dispatchers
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

    data class RecreateRequest(
        val jobId: String,
        val refUri: Uri,
        val ogUris: List<Uri>,
        val preset: QualityPreset,
        val cropMode: CropMode,
        val audioMode: AudioMode,
    )

    data class RecreateResult(
        val plan: EditPlan,
        val outputPath: String,
        val verifyGridPath: String,
        val durationSec: Double,
        val refDurationSec: Double,
    )

    fun workDir(context: Context): File =
        File(context.cacheDir, "recreator").apply { mkdirs() }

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

    suspend fun runFullPipeline(
        context: Context,
        req: RecreateRequest,
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): RecreateResult {
        val root = workDir(context)
        val inputsDir = File(root, "inputs").apply { mkdirs() }
        val segDir = File(root, "segments").apply {
            deleteRecursively()
            mkdirs()
        }

        onProgress(2f, "Preparing videos…", "[1/5] Preparing reference and OG video(s)…")
        val refLocal = copyUriToWork(context, req.refUri, File(inputsDir, "ref_input.mp4"))
        val refMeta = FfmpegRunner.probeVideo(context, req.jobId, refLocal.absolutePath)
        onProgress(6f, "Probed reference", "      Reference: ${refMeta.width}x${refMeta.height}, ${"%.2f".format(refMeta.durationSec)}s, audio=${refMeta.audioCodec.ifBlank { "none" }}")

        val sources = mutableListOf<SourceMeta>()
        req.ogUris.forEachIndexed { idx, uri ->
            val name = queryDisplayName(context, uri, "og_$idx.mp4")
            val ext = name.substringAfterLast('.', "mp4").lowercase().take(5)
            val local = copyUriToWork(context, uri, File(inputsDir, "og_${idx}.$ext"))
            val meta = FfmpegRunner.probeVideo(context, req.jobId, local.absolutePath)
            // Detect OG letterbox/pillarbox bars from sparse samples
            val abW = 128
            val abH = even((meta.height * abW / meta.width.toDouble()).roundToInt()).coerceAtLeast(32)
            val abFps = (12.0 / meta.durationSec.coerceAtLeast(1.0)).coerceIn(0.02, 2.0)
            val abSamples = FfmpegRunner.decodeRgbFrames(
                context, req.jobId, local.absolutePath, abW, abH, fps = abFps, maxFrames = 14,
            )
            val ab = RecreatorVision.detectActiveBox(abSamples, meta.width, meta.height)
            sources += SourceMeta(
                id = "og_$idx",
                displayName = name,
                path = local.absolutePath,
                width = meta.width,
                height = meta.height,
                fps = meta.fps,
                durationSec = meta.durationSec,
                hasAudio = meta.hasAudio,
                activeBox = ab,
            )
            onProgress(
                10f + idx * 4f,
                "Probed ${name.take(24)}",
                "      Source og_$idx ($name): ${meta.width}x${meta.height}, ${"%.1f".format(meta.durationSec)}s, active=${ab.w}x${ab.h}",
            )
        }

        // Step 2: Analyze reference (active box, text ignore mask, shot cuts)
        onProgress(20f, "Analyzing reference…", "[2/5] Detecting active box, meme-text mask & cuts…")
        val refSampleH = even((refMeta.height * ANALYSIS_W / refMeta.width.toDouble()).roundToInt()).coerceAtLeast(48)
        val layoutFps = (24.0 / refMeta.durationSec.coerceAtLeast(1.0)).coerceIn(0.5, 4.0)
        val layoutFrames = FfmpegRunner.decodeRgbFrames(
            context, req.jobId, refLocal.absolutePath, ANALYSIS_W, refSampleH, fps = layoutFps, maxFrames = 32,
        )
        val refActiveBox = RecreatorVision.detectActiveBox(layoutFrames, refMeta.width, refMeta.height)
        val cropStr = "crop=${even(refActiveBox.w)}:${even(refActiveBox.h)}:${(refActiveBox.x - refActiveBox.x % 2).coerceAtLeast(0)}:${(refActiveBox.y - refActiveBox.y % 2).coerceAtLeast(0)}"
        val actH = even((refActiveBox.h * ANALYSIS_W / refActiveBox.w.toDouble()).roundToInt()).coerceAtLeast(48)
        val analysisFps = min(6.0, refMeta.fps).coerceAtLeast(3.0)
        val refFrames = FfmpegRunner.decodeRgbFrames(
            context, req.jobId, refLocal.absolutePath,
            outW = ANALYSIS_W, outH = actH,
            fps = analysisFps,
            cropFilter = cropStr,
            maxFrames = 360,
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

        // Step 3: Index OG source frames for fast search (nokey for long movies >= 20 min)
        onProgress(36f, "Indexing OG source(s)…", "[3/5] Indexing OG frames & matching shots…")
        data class IndexedSource(
            val meta: SourceMeta,
            val frames: List<RgbFrame>,
            val times: List<Double>,
            val usedNokey: Boolean,
        )
        val indexedSources = sources.mapIndexed { sIdx, src ->
            val srcAb = src.activeBox ?: ActiveBox.full(src.width, src.height)
            val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
            val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
            val isLong = src.durationSec >= LONG_MOVIE_THRESHOLD_SEC
            val frames = if (isLong) {
                onProgress(
                    38f + sIdx * 8f,
                    "Keyframe scan (${src.displayName.take(18)})…",
                    "      Long movie (>=20m): using fast -skip_frame nokey index for ${src.id}…",
                )
                FfmpegRunner.decodeRgbFrames(
                    context, req.jobId, src.path, SEARCH_W, sH,
                    skipFrame = "nokey", cropFilter = sCrop, maxFrames = 600,
                )
            } else {
                val idxFps = (180.0 / src.durationSec.coerceAtLeast(1.0)).coerceIn(0.5, 2.5)
                FfmpegRunner.decodeRgbFrames(
                    context, req.jobId, src.path, SEARCH_W, sH,
                    fps = idxFps, cropFilter = sCrop, maxFrames = 320,
                )
            }
            val times = List(frames.size) { i ->
                if (frames.size <= 1) 0.0 else src.durationSec * i / (frames.size - 1).toDouble()
            }
            onProgress(46f + sIdx * 4f, "Indexed ${src.id}", "      Indexed ${frames.size} frame(s) for ${src.id} (nokey=$isLong)")
            IndexedSource(src, frames, times, isLong)
        }

        // Step 4: Match each shot & detect effects
        val shots = mutableListOf<ShotPlan>()
        shotRanges.forEachIndexed { i, range ->
            val sFrames = refFrames.subList(range.startIdx.coerceIn(0, refFrames.lastIndex), (range.endIdx + 1).coerceIn(1, refFrames.size))
            val shotBox = RecreatorVision.detectShotActiveBox(sFrames, refActiveBox)
            val croppedShotFrames = if (shotBox != refActiveBox) {
                val relX = ((shotBox.x - refActiveBox.x).toDouble() / refActiveBox.w * ANALYSIS_W).roundToInt()
                val relY = ((shotBox.y - refActiveBox.y).toDouble() / refActiveBox.h * actH).roundToInt()
                val relW = (shotBox.w.toDouble() / refActiveBox.w * ANALYSIS_W).roundToInt()
                val relH = (shotBox.h.toDouble() / refActiveBox.h * actH).roundToInt()
                val relBox = ActiveBox(relX, relY, relW, relH)
                sFrames.map { RecreatorVision.crop(it, relBox) }
            } else sFrames

            val midRef = croppedShotFrames[croppedShotFrames.size / 2]
            val smallRef = RecreatorVision.resize(
                midRef,
                min(64, midRef.width),
                min(64, max(24, (midRef.height * min(64, midRef.width) / max(1, midRef.width)))),
            )

            var bestCand = RecreatorVision.CandidateMatch(sources.first().id, 0.0, 0.5, 0.5, 1.0, false, -1f)
            var bestFrame: RgbFrame? = null
            for (idxSrc in indexedSources) {
                idxSrc.frames.forEachIndexed { fi, ogFr ->
                    val m = RecreatorVision.matchTemplateMultiZoom(
                        refFrame = smallRef,
                        mask = textMask,
                        ogFrame = ogFr,
                        scales = doubleArrayOf(1.0, 0.80, 0.62, 0.48),
                    )
                    if (m.score > bestCand.score) {
                        bestCand = RecreatorVision.CandidateMatch(
                            sourceId = idxSrc.meta.id,
                            ogCenterSec = idxSrc.times[fi],
                            cxNorm = m.cxNorm,
                            cyNorm = m.cyNorm,
                            zoom = m.zoom,
                            flipped = m.flipped,
                            score = m.score,
                        )
                        bestFrame = ogFr
                    }
                }
            }

            // Automatic -skip_frame noref fallback sweep if long movie confidence < 0.58
            var matchMethod = if (indexedSources.any { it.usedNokey }) "nokey_ncc" else "coarse_ncc"
            if (bestCand.score < 0.58f && indexedSources.any { it.usedNokey }) {
                onProgress(
                    52f + 22f * i / max(1, shotRanges.size),
                    "Refining Shot ${i + 1}…",
                    "      Shot $i low keyframe conf (${"%.2f".format(bestCand.score)}); running -skip_frame noref sweep…",
                )
                for (idxSrc in indexedSources.filter { it.usedNokey }) {
                    val srcAb = idxSrc.meta.activeBox ?: ActiveBox.full(idxSrc.meta.width, idxSrc.meta.height)
                    val sH = even((srcAb.h * SEARCH_W / srcAb.w.toDouble()).roundToInt()).coerceAtLeast(36)
                    val sCrop = "crop=${even(srcAb.w)}:${even(srcAb.h)}:${(srcAb.x - srcAb.x % 2).coerceAtLeast(0)}:${(srcAb.y - srcAb.y % 2).coerceAtLeast(0)}"
                    val sweep = FfmpegRunner.decodeRgbFrames(
                        context, req.jobId, idxSrc.meta.path, SEARCH_W, sH,
                        fps = 0.5, skipFrame = "noref", cropFilter = sCrop, maxFrames = 300,
                    )
                    sweep.forEachIndexed { fi, ogFr ->
                        val m = RecreatorVision.matchTemplateMultiZoom(
                            refFrame = smallRef,
                            mask = textMask,
                            ogFrame = ogFr,
                            scales = doubleArrayOf(1.0, 0.80, 0.62, 0.48),
                        )
                        if (m.score > bestCand.score) {
                            val t = if (sweep.size <= 1) 0.0 else idxSrc.meta.durationSec * fi / (sweep.size - 1)
                            bestCand = RecreatorVision.CandidateMatch(
                                idxSrc.meta.id, t, m.cxNorm, m.cyNorm, m.zoom, m.flipped, m.score,
                            )
                            bestFrame = ogFr
                            matchMethod = "noref_sweep_ncc"
                        }
                    }
                }
            }

            val srcMeta = sources.first { it.id == bestCand.sourceId }
            val shotDur = (range.endSec - range.startSec).coerceAtLeast(0.08)
            val ogStart = (bestCand.ogCenterSec - shotDur / 2.0).coerceIn(0.0, (srcMeta.durationSec - 0.1).coerceAtLeast(0.0))
            val ogEnd = (ogStart + shotDur).coerceAtMost(srcMeta.durationSec)
            val ogList = listOfNotNull(bestFrame)
            val effects = RecreatorVision.detectShotEffects(croppedShotFrames, ogList, textMask)
            shots += ShotPlan(
                id = i,
                refStartSec = range.startSec,
                refEndSec = range.endSec,
                sourceId = bestCand.sourceId,
                ogStartSec = ogStart,
                ogEndSec = ogEnd,
                speed = 1.0,
                reverse = false,
                flip = bestCand.flipped,
                crop = CropSpec(bestCand.cxNorm, bestCand.cyNorm, bestCand.zoom.coerceIn(1.0, 2.2)),
                activeBox = shotBox,
                confidence = bestCand.score.toDouble().coerceIn(0.0, 1.0),
                matchMethod = matchMethod,
                effects = effects,
            )
            onProgress(
                52f + 22f * (i + 1) / max(1, shotRanges.size),
                "Matched shot ${i + 1}/${shotRanges.size}",
                "      Shot ${i + 1}/${shotRanges.size}: ${bestCand.sourceId} ${"%.2f".format(ogStart)}-${"%.2f".format(ogEnd)}s flip=${bestCand.flipped} zoom=${"%.2f".format(bestCand.zoom)} conf=${"%.2f".format(bestCand.score)}",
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
                fps = refMeta.fps,
                cropMode = req.cropMode,
                audioMode = req.audioMode,
                crf = req.preset.crf,
                preset = req.preset.x264Preset,
            ),
            shots = shots,
        )
        return renderPlan(context, req.jobId, plan, segDir, root, onProgress)
    }

    suspend fun renderPlan(
        context: Context,
        jobId: String,
        plan: EditPlan,
        segDir: File = File(workDir(context), "segments").apply { deleteRecursively(); mkdirs() },
        root: File = workDir(context),
        onProgress: (percent: Float, stage: String, log: String) -> Unit,
    ): RecreateResult {
        File(root, "edit_plan.json").writeText(plan.toJson().toString(2))
        val sourcesMap = plan.sources.associateBy { it.id }

        onProgress(76f, "Rendering 1:1 clips…", "[5/5] Rendering ${plan.shots.size} clean 1:1 (${plan.render.size}x${plan.render.size}) shot(s)…")
        val segFiles = mutableListOf<File>()
        plan.shots.forEachIndexed { idx, shot ->
            val src = sourcesMap[shot.sourceId] ?: error("Unknown source ${shot.sourceId}")
            val segOut = File(segDir, "seg_${"%03d".format(shot.id)}.mp4")
            val args = RecreatorFilterBuilder.buildShotArgs(src, shot, plan.render, segOut.absolutePath)
            FfmpegRunner.runFfmpeg(context, jobId, args)
            segFiles += segOut
            onProgress(
                76f + 16f * (idx + 1) / max(1, plan.shots.size),
                "Rendered shot ${idx + 1}/${plan.shots.size}",
                "      Rendered shot ${idx + 1}/${plan.shots.size} (${shot.refDurationSec}s)",
            )
        }

        val concatFile = File(segDir, "concat.txt")
        concatFile.writeText(segFiles.joinToString("\n") { "file '${it.absolutePath}'" })
        val videoOnly = File(segDir, "video_concat.mp4")
        FfmpegRunner.runFfmpeg(
            context, jobId,
            listOf("-y", "-hide_banner", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", concatFile.absolutePath, "-c", "copy", videoOnly.absolutePath),
        )

        val outFile = outputFile()
        val muxArgs = RecreatorFilterBuilder.buildMuxArgs(
            videoOnlyPath = videoOnly.absolutePath,
            refPath = plan.refPath,
            refHasAudio = plan.refHasAudio,
            refAudioCodec = plan.refAudioCodec,
            audioMode = plan.render.audioMode,
            outputPath = outFile.absolutePath,
        )
        FfmpegRunner.runFfmpeg(context, jobId, muxArgs)

        MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("video/mp4"), null)

        val gridFile = File(root, "verify_grid.png")
        onProgress(95f, "Building verify grid…", "      Generating verify_grid.png contact sheet…")
        runCatching { generateVerifyGrid(context, jobId, plan, outFile, gridFile) }

        val outMeta = FfmpegRunner.probeVideo(context, jobId, outFile.absolutePath)
        onProgress(100f, "Done", "Saved 1:1 (${outMeta.width}x${outMeta.height}, ${"%.2f".format(outMeta.durationSec)}s) → ${outFile.name}")
        return RecreateResult(
            plan = plan,
            outputPath = outFile.absolutePath,
            verifyGridPath = gridFile.absolutePath,
            durationSec = outMeta.durationSec,
            refDurationSec = plan.refDurationSec,
        )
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
        canvas.drawText("RECREATED 1:1", tile * 2 + 10f, 18f, textPaint)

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
            val tags = buildList {
                if (shot.flip) add("FLIP")
                if (shot.reverse) add("REV")
                if (kotlin.math.abs(shot.speed - 1.0) > 0.04) add("${shot.speed}x")
                if (shot.effects.grayscale) add("B&W")
            }.joinToString(" ").ifBlank { "clean" }
            canvas.drawText(
                "Shot ${shot.id} | OG ${"%.1f".format(shot.ogStartSec)}-${"%.1f".format(shot.ogEndSec)}s | conf=${"%.2f".format(shot.confidence)} | $tags",
                8f,
                yTop + 20f,
                labelPaint,
            )

            val rMid = (shot.refStartSec + shot.refEndSec) / 2.0
            val oMid = (shot.ogStartSec + shot.ogEndSec) / 2.0
            val cMid = outCursor + shot.refDurationSec / 2.0
            outCursor += shot.refDurationSec

            val ogPath = sourcesMap[shot.sourceId]?.path
            listOf(
                FfmpegRunner.decodeSingleFrame(context, jobId, plan.refPath, rMid, tile, tile),
                ogPath?.let { FfmpegRunner.decodeSingleFrame(context, jobId, it, oMid, tile, tile) },
                FfmpegRunner.decodeSingleFrame(context, jobId, outFile.absolutePath, cMid, tile, tile),
            ).forEachIndexed { col, frame ->
                if (frame != null) {
                    val tb = rgbToBitmap(frame)
                    canvas.drawBitmap(tb, (col * tile).toFloat(), (yTop + headH).toFloat(), null)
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
