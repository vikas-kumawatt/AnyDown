package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin computer vision helpers for Meme Compilation Recreator.
 *
 * Replaces OpenCV + NumPy on Android with zero native dependencies:
 *  - Global & per-shot active-box trimming (strips black/white meme banners & letterbox bars)
 *  - Meme-text ignore mask (static high-edge / low-variance pixels)
 *  - Shot boundary detection
 *  - Flip-invariant, multi-zoom masked color+gray NCC template matching
 *  - Mask-aware color grade, B&W, sepia, tint, vignette, and flash/fade detection
 */
object RecreatorVision {

    data class ShotRange(val startIdx: Int, val endIdx: Int, val startSec: Double, val endSec: Double)

    data class TemplateMatch(
        val score: Float,
        val cxNorm: Double,
        val cyNorm: Double,
        val zoom: Double,
        val flipped: Boolean,
    )

    data class CandidateMatch(
        val sourceId: String,
        val ogCenterSec: Double,
        val cxNorm: Double,
        val cyNorm: Double,
        val zoom: Double,
        val flipped: Boolean,
        val score: Float,
    )

    /** Crop an RgbFrame to [box] (clamped to bounds). */
    fun crop(frame: RgbFrame, box: ActiveBox): RgbFrame {
        val x0 = box.x.coerceIn(0, (frame.width - 1).coerceAtLeast(0))
        val y0 = box.y.coerceIn(0, (frame.height - 1).coerceAtLeast(0))
        val w = box.w.coerceIn(1, (frame.width - x0).coerceAtLeast(1))
        val h = box.h.coerceIn(1, (frame.height - y0).coerceAtLeast(1))
        if (x0 == 0 && y0 == 0 && w == frame.width && h == frame.height) return frame
        val out = ByteArray(w * h * 3)
        val rowBytes = w * 3
        val srcStride = frame.width * 3
        for (y in 0 until h) {
            System.arraycopy(frame.data, (y0 + y) * srcStride + x0 * 3, out, y * rowBytes, rowBytes)
        }
        return RgbFrame(w, h, out)
    }

    /** Bilinear/area-style fast resize for small thumbnails. */
    fun resize(frame: RgbFrame, targetW: Int, targetH: Int): RgbFrame {
        val tw = targetW.coerceAtLeast(1)
        val th = targetH.coerceAtLeast(1)
        if (frame.width == tw && frame.height == th) return frame
        val out = ByteArray(tw * th * 3)
        val xRatio = frame.width.toFloat() / tw
        val yRatio = frame.height.toFloat() / th
        for (ty in 0 until th) {
            val sy = min(frame.height - 1, (ty * yRatio).toInt())
            val srcRow = sy * frame.width * 3
            val dstRow = ty * tw * 3
            for (tx in 0 until tw) {
                val sx = min(frame.width - 1, (tx * xRatio).toInt())
                val si = srcRow + sx * 3
                val di = dstRow + tx * 3
                out[di] = frame.data[si]
                out[di + 1] = frame.data[si + 1]
                out[di + 2] = frame.data[si + 2]
            }
        }
        return RgbFrame(tw, th, out)
    }

    fun flipHorizontal(frame: RgbFrame): RgbFrame {
        val out = ByteArray(frame.data.size)
        val w = frame.width
        val h = frame.height
        for (y in 0 until h) {
            val row = y * w * 3
            for (x in 0 until w) {
                val si = row + x * 3
                val di = row + (w - 1 - x) * 3
                out[di] = frame.data[si]
                out[di + 1] = frame.data[si + 1]
                out[di + 2] = frame.data[si + 2]
            }
        }
        return RgbFrame(w, h, out)
    }

    /**
     * Detect active picture box in full-resolution coordinates by stripping static
     * dark letterbox/pillarbox bars AND solid white/black meme header banners (even with dark text).
     */
    fun detectActiveBox(
        samples: List<RgbFrame>,
        fullW: Int,
        fullH: Int,
    ): ActiveBox {
        if (samples.size < 3) return ActiveBox.full(fullW, fullH)
        val sw = samples.first().width
        val sh = samples.first().height

        // Measure interior temporal motion so static meme headers are easy to spot
        val yMid0 = (sh * 0.30).toInt()
        val yMid1 = (sh * 0.70).toInt().coerceAtLeast(yMid0 + 1)
        val xMid0 = (sw * 0.25).toInt()
        val xMid1 = (sw * 0.75).toInt().coerceAtLeast(xMid0 + 1)
        var interiorDiffSum = 0.0
        var interiorCount = 0
        for (i in 1 until samples.size) {
            val prev = samples[i - 1]
            val cur = samples[i]
            for (y in yMid0 until yMid1 step 2) {
                for (x in xMid0 until xMid1 step 2) {
                    interiorDiffSum += abs(cur.luma(x, y) - prev.luma(x, y))
                    interiorCount++
                }
            }
        }
        val interiorMad = if (interiorCount > 0) interiorDiffSum / interiorCount else 10.0

        fun isBarRow(y: Int): Boolean {
            var temporalSum = 0.0
            var tempCount = 0
            var darkCount = 0
            var brightCount = 0
            var totalPx = 0
            for (s in samples) {
                for (x in 0 until sw step 2) {
                    val lv = s.luma(x, y)
                    if (lv <= 24f) darkCount++
                    if (lv >= 225f) brightCount++
                    totalPx++
                }
            }
            for (i in 1 until samples.size) {
                val p = samples[i - 1]
                val c = samples[i]
                for (x in 0 until sw step 2) {
                    temporalSum += abs(c.luma(x, y) - p.luma(x, y))
                    tempCount++
                }
            }
            val tempMad = if (tempCount > 0) temporalSum / tempCount else 0.0
            val darkRatio = darkCount.toDouble() / max(1, totalPx)
            val brightRatio = brightCount.toDouble() / max(1, totalPx)
            val isStatic = tempMad <= max(2.2, interiorMad * 0.22)
            return darkRatio >= 0.88 || (isStatic && (brightRatio >= 0.60 || darkRatio >= 0.65))
        }

        fun isBarCol(x: Int, y0: Int, y1: Int): Boolean {
            var darkCount = 0
            var brightCount = 0
            var totalPx = 0
            var temporalSum = 0.0
            var tempCount = 0
            for (s in samples) {
                for (y in y0 until y1 step 2) {
                    val lv = s.luma(x, y)
                    if (lv <= 24f) darkCount++
                    if (lv >= 225f) brightCount++
                    totalPx++
                }
            }
            for (i in 1 until samples.size) {
                val p = samples[i - 1]
                val c = samples[i]
                for (y in y0 until y1 step 2) {
                    temporalSum += abs(c.luma(x, y) - p.luma(x, y))
                    tempCount++
                }
            }
            val tempMad = if (tempCount > 0) temporalSum / tempCount else 0.0
            val darkRatio = darkCount.toDouble() / max(1, totalPx)
            val brightRatio = brightCount.toDouble() / max(1, totalPx)
            val isStatic = tempMad <= max(2.2, interiorMad * 0.22)
            return darkRatio >= 0.88 || (isStatic && (brightRatio >= 0.65 || darkRatio >= 0.65))
        }

        val maxRowTrim = (sh * 0.42).toInt()
        var top = 0
        while (top < maxRowTrim && isBarRow(top)) top++
        var bottom = sh
        while (bottom > sh - maxRowTrim && bottom > top + 16 && isBarRow(bottom - 1)) bottom--

        val maxColTrim = (sw * 0.38).toInt()
        var left = 0
        while (left < maxColTrim && isBarCol(left, top, bottom)) left++
        var right = sw
        while (right > sw - maxColTrim && right > left + 16 && isBarCol(right - 1, top, bottom)) right--

        val x = ((left.toDouble() / sw) * fullW).roundToInt().coerceIn(0, fullW - 16)
        val y = ((top.toDouble() / sh) * fullH).roundToInt().coerceIn(0, fullH - 16)
        val w = (((right - left).toDouble() / sw) * fullW).roundToInt().coerceIn(16, fullW - x)
        val h = (((bottom - top).toDouble() / sh) * fullH).roundToInt().coerceIn(16, fullH - y)
        return ActiveBox(x, y, w, h)
    }

    /**
     * Per-shot active-box refinement for mixed aspect-ratio reels (e.g. 9:16 + letterboxed 1:1).
     * Returns coordinates in full-resolution reference space relative to [parentBox].
     */
    fun detectShotActiveBox(shotFrames: List<RgbFrame>, parentBox: ActiveBox): ActiveBox {
        if (shotFrames.size < 4) return parentBox
        val sub = detectActiveBox(shotFrames, parentBox.w, parentBox.h)
        // Only trim if bars are meaningful (>= 4% of parent height or width)
        val trimY = sub.y + (parentBox.h - (sub.y + sub.h))
        val trimX = sub.x + (parentBox.w - (sub.x + sub.w))
        val keepY = trimY >= parentBox.h * 0.04
        val keepX = trimX >= parentBox.w * 0.04
        if (!keepY && !keepX) return parentBox
        return ActiveBox(
            x = parentBox.x + if (keepX) sub.x else 0,
            y = parentBox.y + if (keepY) sub.y else 0,
            w = if (keepX) sub.w else parentBox.w,
            h = if (keepY) sub.h else parentBox.h,
        )
    }

    /**
     * Build a boolean ignore mask (true = likely static meme text / watermark overlay).
     * Flags pixels that remain consistently high-contrast with low temporal variance.
     */
    fun buildTextIgnoreMask(frames: List<RgbFrame>, maxMaskRatio: Double = 0.40): BooleanArray {
        val w = frames.first().width
        val h = frames.first().height
        val size = w * h
        val mask = BooleanArray(size)
        if (frames.size < 4) return mask

        val step = max(1, frames.size / 20)
        val chosen = frames.filterIndexed { idx, _ -> idx % step == 0 }.take(20)
        val n = chosen.size

        val meanLuma = FloatArray(size)
        val varLuma = FloatArray(size)
        val edgeCount = IntArray(size)

        for (f in chosen) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = y * w + x
                    val lv = f.luma(x, y)
                    meanLuma[idx] += lv
                }
            }
        }
        for (i in 0 until size) meanLuma[i] /= n

        for (f in chosen) {
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = y * w + x
                    val d = f.luma(x, y) - meanLuma[idx]
                    varLuma[idx] += d * d
                    if (x in 1 until (w - 1) && y in 1 until (h - 1)) {
                        val gx = abs(f.luma(x + 1, y) - f.luma(x - 1, y))
                        val gy = abs(f.luma(x, y + 1) - f.luma(x, y - 1))
                        if (gx + gy > 42f) edgeCount[idx]++
                    }
                }
            }
        }

        val candidates = ArrayList<Int>()
        for (i in 0 until size) {
            val std = sqrt(varLuma[i] / n)
            val eRatio = edgeCount[i].toFloat() / n
            // Static high-edge outline + extreme bright/dark fill typical of meme text
            if (std < 9.5f && eRatio > 0.72f && (meanLuma[i] > 185f || meanLuma[i] < 45f)) {
                mask[i] = true
                candidates += i
            }
        }
        // Dilate slightly by 1px to cover anti-aliased outlines
        if (candidates.size < size * maxMaskRatio) {
            val dilated = mask.copyOf()
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    val idx = y * w + x
                    if (mask[idx]) {
                        dilated[idx - 1] = true
                        dilated[idx + 1] = true
                        dilated[idx - w] = true
                        dilated[idx + w] = true
                    }
                }
            }
            var count = 0
            for (b in dilated) if (b) count++
            return if (count <= size * maxMaskRatio) dilated else mask
        }
        return BooleanArray(size) // Too aggressive — safer to return empty mask
    }

    /** Detect shot cut boundaries using pixel MAD + brightness jump. */
    fun detectShots(
        frames: List<RgbFrame>,
        fps: Double,
        mask: BooleanArray,
        minShotSec: Double = 0.25,
    ): List<ShotRange> {
        if (frames.isEmpty()) return emptyList()
        if (frames.size < 4) {
            return listOf(ShotRange(0, frames.size - 1, 0.0, frames.size / max(1.0, fps)))
        }
        val diffs = DoubleArray(frames.size)
        val w = frames.first().width
        val h = frames.first().height
        for (i in 1 until frames.size) {
            val prev = frames[i - 1]
            val cur = frames[i]
            var sum = 0.0
            var count = 0
            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val idx = y * w + x
                    if (idx < mask.size && mask[idx]) continue
                    sum += abs(cur.r(x, y) - prev.r(x, y)) +
                        abs(cur.g(x, y) - prev.g(x, y)) +
                        abs(cur.b(x, y) - prev.b(x, y))
                    count += 3
                }
            }
            diffs[i] = if (count > 0) sum / count else 0.0
        }

        val sorted = diffs.drop(1).sorted()
        val median = sorted[sorted.size / 2]
        val p90 = sorted[(sorted.size * 0.90).toInt().coerceIn(0, sorted.lastIndex)]
        val threshold = max(24.0, max(median * 3.8, p90 * 1.15))
        val minGap = max(2, (minShotSec * fps).roundToInt())

        val cuts = mutableListOf(0)
        var lastCut = 0
        for (i in 1 until diffs.size) {
            if (diffs[i] >= threshold && (i - lastCut) >= minGap) {
                // Local peak check within +/- 1 frame
                val prevD = diffs[i - 1]
                val nextD = if (i + 1 < diffs.size) diffs[i + 1] else 0.0
                if (diffs[i] >= prevD && diffs[i] >= nextD) {
                    cuts += i
                    lastCut = i
                }
            }
        }
        cuts += frames.size

        val shots = mutableListOf<ShotRange>()
        for (i in 0 until cuts.size - 1) {
            val s = cuts[i]
            val e = (cuts[i + 1] - 1).coerceAtLeast(s)
            val sSec = s / max(1.0, fps)
            val eSec = (e + 1) / max(1.0, fps)
            if (eSec - sSec >= minShotSec * 0.6 || cuts.size == 2) {
                shots += ShotRange(s, e, sSec, eSec)
            } else if (shots.isNotEmpty()) {
                val prev = shots.removeAt(shots.lastIndex)
                shots += prev.copy(endIdx = e, endSec = eSec)
            }
        }
        return shots
    }

    /**
     * Multi-zoom masked color+gray normalized cross-correlation (NCC) template matcher.
     * Matches [refFrame] (with optional [mask] at the same resolution) inside [ogFrame],
     * checking both normal and horizontally flipped orientations.
     */
    fun matchTemplateMultiZoom(
        refFrame: RgbFrame,
        mask: BooleanArray,
        ogFrame: RgbFrame,
        scales: DoubleArray = doubleArrayOf(1.0, 0.80, 0.64, 0.50),
    ): TemplateMatch {
        val ogW = ogFrame.width
        val ogH = ogFrame.height
        val ar = refFrame.width.toDouble() / max(1, refFrame.height)
        val ogFlipped = flipHorizontal(ogFrame)

        var best = TemplateMatch(-1f, 0.5, 0.5, 1.0, false)
        for (sc in scales) {
            val th = (ogH * sc).roundToInt().coerceAtLeast(12)
            val tw = (th * ar).roundToInt().coerceAtLeast(10)
            if (tw > ogW || th > ogH) continue

            val tpl = resize(refFrame, tw, th)
            val tplMask = resizeMask(mask, refFrame.width, refFrame.height, tw, th)

            // Precompute template zero-mean vectors (color + gray) over unmasked pixels
            val tplColor = FloatArray(tw * th * 3)
            val tplGray = FloatArray(tw * th)
            var cMeanR = 0f
            var cMeanG = 0f
            var cMeanB = 0f
            var gMean = 0f
            var valid = 0
            for (i in 0 until tw * th) {
                if (tplMask[i]) continue
                val rv = (tpl.data[i * 3].toInt() and 0xFF).toFloat()
                val gv = (tpl.data[i * 3 + 1].toInt() and 0xFF).toFloat()
                val bv = (tpl.data[i * 3 + 2].toInt() and 0xFF).toFloat()
                cMeanR += rv; cMeanG += gv; cMeanB += bv
                gMean += 0.299f * rv + 0.587f * gv + 0.114f * bv
                valid++
            }
            if (valid < 16) continue
            cMeanR /= valid; cMeanG /= valid; cMeanB /= valid; gMean /= valid

            var cNormSq = 0f
            var gNormSq = 0f
            for (i in 0 until tw * th) {
                if (tplMask[i]) continue
                val rv = (tpl.data[i * 3].toInt() and 0xFF) - cMeanR
                val gv = (tpl.data[i * 3 + 1].toInt() and 0xFF) - cMeanG
                val bv = (tpl.data[i * 3 + 2].toInt() and 0xFF) - cMeanB
                tplColor[i * 3] = rv; tplColor[i * 3 + 1] = gv; tplColor[i * 3 + 2] = bv
                cNormSq += rv * rv + gv * gv + bv * bv
                val lv = 0.299f * rv + 0.587f * gv + 0.114f * bv
                tplGray[i] = lv
                gNormSq += lv * lv
            }
            val cNorm = sqrt(cNormSq.coerceAtLeast(1e-4f))
            val gNorm = sqrt(gNormSq.coerceAtLeast(1e-4f))

            val maxOx = ogW - tw
            val maxOy = ogH - th
            val stepX = max(1, (maxOx / 12).coerceAtLeast(1))
            val stepY = max(1, (maxOy / 10).coerceAtLeast(1))
            val pxStep = if (tw * th > 1600) 2 else 1

            for ((isFlip, src) in listOf(false to ogFrame, true to ogFlipped)) {
                var oy = 0
                while (oy <= maxOy) {
                    var ox = 0
                    while (ox <= maxOx) {
                        var sumR = 0f; var sumG = 0f; var sumB = 0f; var sumL = 0f
                        var cnt = 0
                        var ty = 0
                        while (ty < th) {
                            val sRow = (oy + ty) * ogW * 3
                            var tx = 0
                            while (tx < tw) {
                                val ti = ty * tw + tx
                                if (!tplMask[ti]) {
                                    val si = sRow + (ox + tx) * 3
                                    val rv = (src.data[si].toInt() and 0xFF).toFloat()
                                    val gv = (src.data[si + 1].toInt() and 0xFF).toFloat()
                                    val bv = (src.data[si + 2].toInt() and 0xFF).toFloat()
                                    sumR += rv; sumG += gv; sumB += bv
                                    sumL += 0.299f * rv + 0.587f * gv + 0.114f * bv
                                    cnt++
                                }
                                tx += pxStep
                            }
                            ty += pxStep
                        }
                        if (cnt >= 12) {
                            val mr = sumR / cnt; val mg = sumG / cnt; val mb = sumB / cnt; val ml = sumL / cnt
                            var dotC = 0f; var sNormSqC = 0f
                            var dotG = 0f; var sNormSqG = 0f
                            var tNormSqC = 0f; var tNormSqG = 0f
                            ty = 0
                            while (ty < th) {
                                val sRow = (oy + ty) * ogW * 3
                                var tx = 0
                                while (tx < tw) {
                                    val ti = ty * tw + tx
                                    if (!tplMask[ti]) {
                                        val si = sRow + (ox + tx) * 3
                                        val dr = (src.data[si].toInt() and 0xFF) - mr
                                        val dg = (src.data[si + 1].toInt() and 0xFF) - mg
                                        val db = (src.data[si + 2].toInt() and 0xFF) - mb
                                        val tr = tplColor[ti * 3]
                                        val tg = tplColor[ti * 3 + 1]
                                        val tb = tplColor[ti * 3 + 2]
                                        dotC += dr * tr + dg * tg + db * tb
                                        sNormSqC += dr * dr + dg * dg + db * db
                                        tNormSqC += tr * tr + tg * tg + tb * tb

                                        val dl = (0.299f * dr + 0.587f * dg + 0.114f * db)
                                        val tl = tplGray[ti]
                                        dotG += dl * tl
                                        sNormSqG += dl * dl
                                        tNormSqG += tl * tl
                                    }
                                    tx += pxStep
                                }
                                ty += pxStep
                            }
                            val denomC = sqrt(sNormSqC * tNormSqC).coerceAtLeast(1e-4f)
                            val denomG = sqrt(sNormSqG * tNormSqG).coerceAtLeast(1e-4f)
                            val ncc = (0.55f * (dotC / denomC) + 0.45f * (dotG / denomG))
                                .coerceIn(-1f, 1f)
                            if (ncc > best.score) {
                                val rawCx = (ox + tw / 2.0) / ogW
                                val cy = (oy + th / 2.0) / ogH
                                val cx = if (isFlip) 1.0 - rawCx else rawCx
                                best = TemplateMatch(ncc, cx, cy, 1.0 / sc, isFlip)
                            }
                        }
                        ox += stepX
                    }
                    oy += stepY
                }
            }
            // Keep Kotlin unused-warning clean
            if (cNorm < 0f || gNorm < 0f) break
        }
        return best
    }

    /**
     * Detect color grade, B&W, sepia, tint (after contrast adjustment), vignette, and
     * flash-white / fade-black edge transitions comparing a ref shot against matched OG frames.
     */
    fun detectShotEffects(
        refShotFrames: List<RgbFrame>,
        ogShotFrames: List<RgbFrame>,
        mask: BooleanArray,
    ): ShotEffects {
        if (refShotFrames.isEmpty() || ogShotFrames.isEmpty()) return ShotEffects()

        val w = refShotFrames.first().width
        val h = refShotFrames.first().height
        val count = min(5, min(refShotFrames.size, ogShotFrames.size))
        val sampleIdxs = (0 until count).map { i ->
            (i.toDouble() * (refShotFrames.size - 1) / max(1, count - 1)).roundToInt()
        }

        var refSatSum = 0.0; var ogSatSum = 0.0
        var refMeanL = 0.0; var ogMeanL = 0.0
        var refVarL = 0.0; var ogVarL = 0.0
        var rSumRef = 0.0; var gSumRef = 0.0; var bSumRef = 0.0
        var rSumOg = 0.0; var gSumOg = 0.0; var bSumOg = 0.0
        var totalPx = 0

        val pairs = sampleIdxs.map { idx ->
            val rf = refShotFrames[idx.coerceIn(0, refShotFrames.lastIndex)]
            val oIdx = (idx.toDouble() * (ogShotFrames.size - 1) / max(1, refShotFrames.size - 1)).roundToInt()
            val of = resize(ogShotFrames[oIdx.coerceIn(0, ogShotFrames.lastIndex)], w, h)
            rf to of
        }

        for ((rf, of) in pairs) {
            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val idx = y * w + x
                    if (idx < mask.size && mask[idx]) continue
                    val rr = rf.r(x, y); val rg = rf.g(x, y); val rb = rf.b(x, y)
                    val or = of.r(x, y); val og = of.g(x, y); val ob = of.b(x, y)
                    refSatSum += max(max(rr, rg), rb) - min(min(rr, rg), rb)
                    ogSatSum += max(max(or, og), ob) - min(min(or, og), ob)
                    refMeanL += rf.luma(x, y)
                    ogMeanL += of.luma(x, y)
                    rSumRef += rr; gSumRef += rg; bSumRef += rb
                    rSumOg += or; gSumOg += og; bSumOg += ob
                    totalPx++
                }
            }
        }
        if (totalPx < 16) return ShotEffects()
        refMeanL /= totalPx; ogMeanL /= totalPx
        val refSat = refSatSum / totalPx
        val ogSat = ogSatSum / totalPx

        for ((rf, of) in pairs) {
            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val idx = y * w + x
                    if (idx < mask.size && mask[idx]) continue
                    val dlR = rf.luma(x, y) - refMeanL
                    val dlO = of.luma(x, y) - ogMeanL
                    refVarL += dlR * dlR
                    ogVarL += dlO * dlO
                }
            }
        }
        val refStd = sqrt(refVarL / totalPx)
        val ogStd = sqrt(ogVarL / totalPx)

        val grayscale = refSat < 6.0 && ogSat > 12.0
        val contrast = if (ogStd > 4.0) (refStd / ogStd).coerceIn(0.55, 1.80) else 1.0
        val cleanContrast = if (abs(contrast - 1.0) > 0.08) contrast else 1.0
        val brightness = ((refMeanL - ogMeanL) / 255.0).coerceIn(-0.45, 0.45)
        val cleanBrightness = if (abs(brightness) > 0.04) brightness else 0.0
        val saturation = if (!grayscale && ogSat > 6.0) (refSat / ogSat).coerceIn(0.25, 2.20) else 1.0
        val cleanSat = if (abs(saturation - 1.0) > 0.12) saturation else 1.0

        // Tint ratios computed AFTER adjusting OG means for brightness/contrast
        val adjOgR = ((rSumOg / totalPx) - ogMeanL) * cleanContrast + ogMeanL + cleanBrightness * 255.0
        val adjOgG = ((gSumOg / totalPx) - ogMeanL) * cleanContrast + ogMeanL + cleanBrightness * 255.0
        val adjOgB = ((bSumOg / totalPx) - ogMeanL) * cleanContrast + ogMeanL + cleanBrightness * 255.0
        val rRef = rSumRef / totalPx; val gRef = gSumRef / totalPx; val bRef = bSumRef / totalPx
        val gRatio = if (adjOgG > 10.0) rRef / adjOgR.coerceAtLeast(10.0) else 1.0
        val rr = if (!grayscale && adjOgR > 12.0) (rRef / adjOgR).coerceIn(0.75, 1.35) else 1.0
        val gg = if (!grayscale && adjOgG > 12.0) (gRef / adjOgG).coerceIn(0.75, 1.35) else 1.0
        val bb = if (!grayscale && adjOgB > 12.0) (bRef / adjOgB).coerceIn(0.75, 1.35) else 1.0
        val normTint = Triple(rr / gg.coerceAtLeast(0.5), 1.0, bb / gg.coerceAtLeast(0.5))
        val cleanTint = if (max(abs(normTint.first - 1.0), abs(normTint.third - 1.0)) > 0.09) {
            normTint
        } else {
            Triple(1.0, 1.0, 1.0)
        }
        val sepia = !grayscale && (rRef > gRef * 1.09 && gRef > bRef * 1.15 && abs(gRatio - 1.0) < 0.8 && refSat < 65.0)

        // Simple vignette check comparing corner vs center luma relative to OG
        val vig = detectVignette(pairs, mask, w, h)

        val fpsEst = max(1.0, refShotFrames.size.toDouble())
        val fadeIn = detectEdgeFade(refShotFrames, fromStart = true, estFps = fpsEst)
        val fadeOut = detectEdgeFade(refShotFrames, fromStart = false, estFps = fpsEst)

        return ShotEffects(
            grayscale = grayscale,
            sepia = sepia,
            brightness = cleanBrightness,
            contrast = cleanContrast,
            saturation = cleanSat,
            tintRgb = cleanTint,
            vignette = vig,
            fadeIn = fadeIn,
            fadeOut = fadeOut,
        )
    }

    private fun detectVignette(
        pairs: List<Pair<RgbFrame, RgbFrame>>,
        mask: BooleanArray,
        w: Int,
        h: Int,
    ): Double {
        var refCenter = 0.0; var refCorner = 0.0; var ogCenter = 0.0; var ogCorner = 0.0
        var cCnt = 0; var kCnt = 0
        for ((rf, of) in pairs) {
            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val idx = y * w + x
                    if (idx < mask.size && mask[idx]) continue
                    val nx = (x.toDouble() / w - 0.5) * 2.0
                    val ny = (y.toDouble() / h - 0.5) * 2.0
                    val r2 = nx * nx + ny * ny
                    if (r2 < 0.25) {
                        refCenter += rf.luma(x, y); ogCenter += of.luma(x, y); cCnt++
                    } else if (r2 > 0.90) {
                        refCorner += rf.luma(x, y); ogCorner += of.luma(x, y); kCnt++
                    }
                }
            }
        }
        if (cCnt < 16 || kCnt < 16) return 0.0
        val refRatio = (refCorner / kCnt) / (refCenter / cCnt).coerceAtLeast(10.0)
        val ogRatio = (ogCorner / kCnt) / (ogCenter / cCnt).coerceAtLeast(10.0)
        val drop = ogRatio - refRatio
        return if (drop > 0.16) (drop * 1.8).coerceIn(0.2, 0.95) else 0.0
    }

    private fun detectEdgeFade(frames: List<RgbFrame>, fromStart: Boolean, estFps: Double): FadeSpec {
        if (frames.size < 4) return FadeSpec()
        val ordered = if (fromStart) frames else frames.reversed()
        val lumas = ordered.map { f ->
            var s = 0.0; var c = 0
            for (y in 0 until f.height step 3) {
                for (x in 0 until f.width step 3) {
                    s += f.luma(x, y); c++
                }
            }
            s / max(1, c)
        }
        val body = lumas.drop(lumas.size / 3).average()
        val edge = lumas.first()
        if (edge > 222.0 && body < 200.0) {
            val durFrames = lumas.takeWhile { it > body + (edge - body) * 0.25 }.size.coerceAtLeast(2)
            return FadeSpec("white", (durFrames / estFps).coerceIn(0.08, 0.6))
        }
        if (edge < 26.0 && body > 50.0) {
            val durFrames = lumas.takeWhile { it < body - (body - edge) * 0.25 }.size.coerceAtLeast(2)
            return FadeSpec("black", (durFrames / estFps).coerceIn(0.08, 0.6))
        }
        return FadeSpec()
    }

    private fun resizeMask(src: BooleanArray, sw: Int, sh: Int, tw: Int, th: Int): BooleanArray {
        val out = BooleanArray(tw * th)
        if (src.isEmpty() || sw <= 0 || sh <= 0) return out
        for (ty in 0 until th) {
            val sy = min(sh - 1, (ty.toFloat() * sh / th).toInt())
            for (tx in 0 until tw) {
                val sx = min(sw - 1, (tx.toFloat() * sw / tw).toInt())
                val idx = sy * sw + sx
                out[ty * tw + tx] = idx < src.size && src[idx]
            }
        }
        return out
    }
}
