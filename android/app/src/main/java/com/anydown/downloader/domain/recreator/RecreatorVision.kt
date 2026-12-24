package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.FreezeSegment
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import kotlin.math.abs
import kotlin.math.hypot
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
 *  - Masked gray+edge descriptors, flip-invariant multi-zoom color+gray NCC template matching
 *  - Auto speed (slow-mo / fast-forward), reverse playback & monotonic-DP freeze-frame detection
 *  - Mask-aware color grade, B&W, HSV sepia, tint, vignette, and flash/fade detection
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
            return listOf(ShotRange(0, frames.size - 1, 0.0, frames.size / max(0.01, fps)))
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
            val sSec = s / max(0.01, fps)
            val eSec = (e + 1) / max(0.01, fps)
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
        // Fit the largest ref-aspect template inside (ogW, ogH) so zoom = 1.0 is NEVER skipped
        // when the reference shot is wider than the OG (e.g. 16:9 / 4:3 ref inside 1:1 / 9:16 OG).
        val baseH = min(ogH.toDouble(), ogW.toDouble() / max(1e-6, ar))
        val baseW = baseH * ar
        val zoomPenalty = 0.045f

        var best = TemplateMatch(-1f, 0.5, 0.5, 1.0, false)
        var bestAdj = -2f
        for (sc in scales) {
            val z = (1.0 / sc.coerceIn(0.25, 1.0)).coerceAtLeast(1.0)
            val tw = (baseW / z).roundToInt().coerceIn(10, ogW)
            val th = (baseH / z).roundToInt().coerceIn(12, ogH)
            if (tw < 10 || th < 12) continue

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
                            // Penalize unnecessary zoom unless score genuinely beats full-frame framing
                            val adj = ncc - zoomPenalty * (z - 1.0).toFloat()
                            if (adj > bestAdj) {
                                bestAdj = adj
                                val rawCx = (ox + tw / 2.0) / ogW
                                val cy = (oy + th / 2.0) / ogH
                                val cx = if (isFlip) 1.0 - rawCx else rawCx
                                best = TemplateMatch(ncc, cx, cy, z, isFlip)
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
     * Compute a zero-mean unit-norm combined grayscale + gradient descriptor.
     * Masked pixels (mask[i] == true) are zeroed out so dot products ignore meme text.
     */
    fun makeDescriptor(
        frame: RgbFrame,
        size: Int = 24,
        mask: BooleanArray? = null,
        weightGray: Float = 0.50f,
        weightEdge: Float = 0.50f,
    ): FloatArray {
        val small = resize(frame, size, size)
        val n = size * size
        val gray = FloatArray(n)
        for (y in 0 until size) {
            for (x in 0 until size) {
                gray[y * size + x] = small.luma(x, y)
            }
        }
        val edge = gradMag(gray, size, size)
        val smMask = if (mask != null && mask.isNotEmpty()) {
            resizeMask(mask, frame.width, frame.height, size, size)
        } else {
            null
        }

        val valid = BooleanArray(n)
        var validCount = 0
        for (i in 0 until n) {
            val keep = smMask == null || !smMask[i]
            valid[i] = keep
            if (keep) validCount++
        }
        if (validCount < max(16, size * 2)) {
            valid.fill(true)
            validCount = n
        }

        var gMean = 0f
        var eMean = 0f
        for (i in 0 until n) {
            if (valid[i]) {
                gMean += gray[i]
                eMean += edge[i]
            }
        }
        gMean /= validCount
        eMean /= validCount

        var gNormSq = 0f
        var eNormSq = 0f
        for (i in 0 until n) {
            if (valid[i]) {
                val gv = gray[i] - gMean
                val ev = edge[i] - eMean
                gray[i] = gv
                edge[i] = ev
                gNormSq += gv * gv
                eNormSq += ev * ev
            } else {
                gray[i] = 0f
                edge[i] = 0f
            }
        }
        val gNorm = sqrt(gNormSq).coerceAtLeast(1e-6f)
        val eNorm = sqrt(eNormSq).coerceAtLeast(1e-6f)
        val wg = sqrt(weightGray)
        val we = sqrt(weightEdge)

        val out = FloatArray(n * 2)
        var totalNormSq = 0f
        for (i in 0 until n) {
            val gv = (gray[i] / gNorm) * wg
            val ev = (edge[i] / eNorm) * we
            out[i] = gv
            out[n + i] = ev
            totalNormSq += gv * gv + ev * ev
        }
        val totalNorm = sqrt(totalNormSq)
        if (totalNorm > 1e-6f) {
            for (i in out.indices) out[i] /= totalNorm
        }
        return out
    }

    fun dot(a: FloatArray, b: FloatArray): Float {
        val len = min(a.size, b.size)
        var s = 0f
        for (i in 0 until len) s += a[i] * b[i]
        return s
    }

    /** Exact masked weighted luminance + gradient NCC similarity between two aligned frames. */
    fun makeMaskedWeightedPair(
        refFrame: RgbFrame,
        ogFrame: RgbFrame,
        mask: BooleanArray? = null,
        size: Int = 32,
    ): Float {
        val rS = resize(refFrame, size, size)
        val oS = resize(ogFrame, size, size)
        val n = size * size
        val rg = FloatArray(n)
        val og = FloatArray(n)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val i = y * size + x
                rg[i] = rS.luma(x, y)
                og[i] = oS.luma(x, y)
            }
        }
        val re = gradMag(rg, size, size)
        val oe = gradMag(og, size, size)
        val smMask = if (mask != null && mask.isNotEmpty()) {
            resizeMask(mask, refFrame.width, refFrame.height, size, size)
        } else null
        val valid = BooleanArray(n)
        var validCount = 0
        for (i in 0 until n) {
            val keep = smMask == null || !smMask[i]
            valid[i] = keep
            if (keep) validCount++
        }
        if (validCount < 24) {
            valid.fill(true)
            validCount = n
        }

        fun ncc(a: FloatArray, b: FloatArray): Float {
            var ma = 0f; var mb = 0f
            for (i in 0 until n) if (valid[i]) { ma += a[i]; mb += b[i] }
            ma /= validCount; mb /= validCount
            var d = 0f; var na = 0f; var nb = 0f
            for (i in 0 until n) if (valid[i]) {
                val av = a[i] - ma; val bv = b[i] - mb
                d += av * bv; na += av * av; nb += bv * bv
            }
            val denom = sqrt(na * nb)
            return if (denom < 1e-6f) 0f else d / denom
        }
        return (0.55f * ncc(rg, og) + 0.45f * ncc(re, oe)).coerceIn(-1f, 1f)
    }

    /** Compute a crop rectangle inside (w, h) matching target aspect ratio and zoom. */
    fun aspectCropBox(
        w: Int,
        h: Int,
        targetAr: Double,
        cxNorm: Double,
        cyNorm: Double,
        zoom: Double = 1.0,
    ): ActiveBox {
        val curAr = w.toDouble() / max(1, h)
        val z = max(1.0, zoom)
        val rawCw: Double
        val rawCh: Double
        if (curAr > targetAr) {
            rawCh = h / z
            rawCw = rawCh * targetAr
        } else {
            rawCw = w / z
            rawCh = rawCw / max(1e-6, targetAr)
        }
        val cw = rawCw.roundToInt().coerceIn(min(16, w), w)
        val ch = rawCh.roundToInt().coerceIn(min(16, h), h)
        val x = (cxNorm * w - cw / 2.0).roundToInt().coerceIn(0, (w - cw).coerceAtLeast(0))
        val y = (cyNorm * h - ch / 2.0).roundToInt().coerceIn(0, (h - ch).coerceAtLeast(0))
        return ActiveBox(x, y, cw, ch)
    }

    /** Pick up to [k] informative (non-flash, non-black, high-texture) anchor frame indices. */
    fun pickInformativeIndices(
        frames: List<RgbFrame>,
        mask: BooleanArray? = null,
        k: Int = 3,
    ): List<Int> {
        if (frames.isEmpty()) return emptyList()
        if (frames.size <= k) return frames.indices.toList()
        val scored = frames.mapIndexed { idx, f ->
            val small = resize(f, 32, 32)
            val smMask = if (mask != null && mask.isNotEmpty()) {
                resizeMask(mask, f.width, f.height, 32, 32)
            } else null
            var sum = 0.0; var sumSq = 0.0; var cnt = 0
            for (y in 0 until 32) {
                for (x in 0 until 32) {
                    val i = y * 32 + x
                    if (smMask != null && smMask[i]) continue
                    val lv = small.luma(x, y).toDouble()
                    sum += lv; sumSq += lv * lv; cnt++
                }
            }
            val mean = if (cnt > 0) sum / cnt else 0.0
            val std = if (cnt > 0) sqrt((sumSq / cnt - mean * mean).coerceAtLeast(0.0)) else 0.0
            // Strongly penalize pure black fade or pure white flash frames
            val usable = if (mean < 14.0 || mean > 242.0 || std < 7.0) 0.0 else std
            idx to usable
        }.sortedByDescending { it.second }

        val picked = mutableListOf<Int>()
        val minGap = max(1, frames.size / max(2, k + 1))
        for ((idx, _) in scored) {
            if (picked.none { abs(it - idx) < minGap }) {
                picked += idx
                if (picked.size >= k) break
            }
        }
        if (picked.size < k) {
            for ((idx, _) in scored) {
                if (idx !in picked) {
                    picked += idx
                    if (picked.size >= k) break
                }
            }
        }
        return picked.sorted()
    }

    data class TimingModel(
        val score: Float,
        val speed: Double,
        val offsetSec: Double,
        val reverse: Boolean,
        val freezeSegments: List<FreezeSegment>,
        val ogStartSec: Double,
        val ogEndSec: Double,
    )

    data class TimingAlignment(
        val speed: Double,
        val reverse: Boolean,
        val freezeSegments: List<FreezeSegment>,
        val ogStartSec: Double,
        val ogEndSec: Double,
        val confidence: Float,
        val rankScore: Float,
    )

    /**
     * Fit best linear timing mapping (og_t = offset + signedSpeed * (r - r0)) and detect
     * piecewise freeze-frame plateaus via monotonic DP.
     * Direct Kotlin port of match_scenes.py::_fit_timing_model().
     */
    fun fitTimingModel(
        simMat: Array<FloatArray>,
        refTimes: DoubleArray,
        ogTimes: DoubleArray,
        usableMask: BooleanArray,
        reverse: Boolean,
        allowStatic: Boolean = true,
        refFrameMotion: DoubleArray? = null,
    ): TimingModel {
        val nRef = simMat.size
        val nOg = if (nRef > 0) simMat[0].size else 0
        if (nRef == 0 || nOg == 0) {
            return TimingModel(-1f, 1.0, 0.0, reverse, emptyList(), 0.0, 0.04)
        }
        val useIdx = refTimes.indices.filter { it < usableMask.size && usableMask[it] }
            .ifEmpty { refTimes.indices.toList() }
        val uCount = useIdx.size
        val r0 = refTimes[0]
        val rT = DoubleArray(uCount) { refTimes[useIdx[it]] }
        val rRel = DoubleArray(uCount) { rT[it] - r0 }
        val ogT0 = ogTimes[0]
        val ogT1 = ogTimes[nOg - 1]
        val dtOg = if (nOg > 1) {
            val diffs = (1 until nOg).map { ogTimes[it] - ogTimes[it - 1] }.sorted()
            diffs[diffs.size / 2]
        } else 0.05
        val dtRef = if (uCount > 1) {
            val diffs = (1 until uCount).map { rT[it] - rT[it - 1] }.sorted()
            diffs[diffs.size / 2]
        } else 0.16

        fun nearestOgIndex(predT: Double): Int {
            var lo = 0
            var hi = nOg - 1
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (ogTimes[mid] < predT) lo = mid + 1 else hi = mid
            }
            val prev = (lo - 1).coerceAtLeast(0)
            return if (abs(ogTimes[prev] - predT) < abs(ogTimes[lo] - predT)) prev else lo
        }

        fun evalLine(offsetSec: Double, signedSpeed: Double): Float {
            var sum = 0.0
            for (k in 0 until uCount) {
                val pred = offsetSec + signedSpeed * rRel[k]
                if (pred < ogT0 - 0.15 || pred > ogT1 + 0.15) {
                    sum += -0.5
                } else {
                    sum += simMat[useIdx[k]][nearestOgIndex(pred)]
                }
            }
            return (sum / uCount).toFloat()
        }

        val argJ = IntArray(uCount)
        val argScores = FloatArray(uCount)
        for (k in 0 until uCount) {
            val row = simMat[useIdx[k]]
            var bj = 0
            var bs = row[0]
            for (j in 1 until nOg) {
                if (row[j] > bs) { bs = row[j]; bj = j }
            }
            argJ[k] = bj
            argScores[k] = bs
        }
        val topOrder = (0 until uCount).sortedByDescending { argScores[it] }

        val baseSpeeds = doubleArrayOf(0.25, 0.35, 0.5, 0.67, 0.75, 0.85, 1.0, 1.15, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0, 4.0)
        val speedGrid = if (allowStatic && !reverse) doubleArrayOf(0.0) + baseSpeeds else baseSpeeds

        var bestScore = -2f
        var bestSpeed = 1.0
        var bestOffset = ogT0
        var oneXScore = -2f
        var oneXOffset = ogT0
        var bestFreezes: List<FreezeSegment> = emptyList()
        var dpOgStart: Double? = null
        var dpOgEnd: Double? = null

        for (spd in speedGrid) {
            val signedSpd = if (reverse) -spd else spd
            val uniqOffsets = mutableListOf<Double>()
            for (k in topOrder) {
                val off = ogTimes[argJ[k]] - signedSpd * rRel[k]
                if (uniqOffsets.none { abs(it - off) < 0.08 }) {
                    uniqOffsets += off
                    if (uniqOffsets.size >= 8) break
                }
            }
            for (off in uniqOffsets) {
                var sc = evalLine(off, signedSpd)
                if (spd == 1.0 && sc > oneXScore) {
                    oneXScore = sc
                    oneXOffset = off
                }
                if (sc > bestScore) {
                    var bOff = off
                    var bS = signedSpd
                    if (spd > 0.0) {
                        val midI = uCount / 2
                        for (ds in doubleArrayOf(-0.1, -0.05, 0.05, 0.1)) {
                            val ts = signedSpd + if (!reverse) ds else -ds
                            if ((!reverse && ts <= 0.05) || (reverse && ts >= -0.05)) continue
                            val midT = bOff + bS * rRel[midI]
                            val newOff = midT - ts * rRel[midI]
                            for (doff in doubleArrayOf(-0.06, -0.03, 0.0, 0.03, 0.06)) {
                                val sc2 = evalLine(newOff + doff, ts)
                                if (sc2 > sc) {
                                    sc = sc2; bOff = newOff + doff; bS = ts
                                }
                            }
                        }
                    }
                    bestScore = sc
                    bestSpeed = abs(bS)
                    bestOffset = bOff
                }
            }
        }

        // Real-world guard: keep 1.0x unless another speed wins by a clear margin (+0.05)
        if (oneXScore > -1f && abs(bestSpeed - 1.0) > 0.08 && bestScore < oneXScore + 0.05f) {
            bestScore = oneXScore
            bestSpeed = 1.0
            bestOffset = oneXOffset
        }

        // Step 2: Check for piecewise freeze frames using monotonic DP
        if (!reverse && uCount >= 6) {
            val dp = Array(uCount) { FloatArray(nOg) { -1e9f } }
            val ptr = Array(uCount) { IntArray(nOg) }
            val firstRow = simMat[useIdx[0]]
            for (j in 0 until nOg) dp[0][j] = firstRow[j]
            val jumpPenalty = 0.015f
            val maxSkip = max(6, ((dtRef / max(0.02, dtOg)) * 4.5).roundToInt()).coerceAtMost(24)
            for (i in 1 until uCount) {
                val curRow = simMat[useIdx[i]]
                val prevDp = dp[i - 1]
                for (j in 0 until nOg) {
                    var bestPrevVal = -1e9f
                    var bestPrevJ = 0
                    val startBack = max(0, j - maxSkip)
                    for (pj in startBack until j) {
                        if (prevDp[pj] > bestPrevVal) {
                            bestPrevVal = prevDp[pj]
                            bestPrevJ = pj
                        }
                    }
                    val stayVal = prevDp[j]
                    if (stayVal >= bestPrevVal - jumpPenalty) {
                        dp[i][j] = stayVal + curRow[j]
                        ptr[i][j] = j
                    } else {
                        dp[i][j] = bestPrevVal - jumpPenalty + curRow[j]
                        ptr[i][j] = bestPrevJ
                    }
                }
            }
            var jEnd = 0
            for (j in 1 until nOg) if (dp[uCount - 1][j] > dp[uCount - 1][jEnd]) jEnd = j
            val pathJ = IntArray(uCount)
            pathJ[uCount - 1] = jEnd
            for (i in uCount - 2 downTo 0) pathJ[i] = ptr[i + 1][pathJ[i + 1]]

            var dpSum = 0.0
            for (i in 0 until uCount) dpSum += simMat[useIdx[i]][pathJ[i]]
            val dpMean = (dpSum / uCount).toFloat()

            if (dpMean > bestScore + 0.07f) {
                val pathOgT = DoubleArray(uCount) { ogTimes[pathJ[it]] }
                val freezes = mutableListOf<FreezeSegment>()
                var i = 0
                val plateauTol = max(0.08, dtOg * 1.5)
                while (i < uCount) {
                    val startI = i
                    val anchorT = pathOgT[i]
                    while (i + 1 < uCount && abs(pathOgT[i + 1] - anchorT) <= plateauTol) {
                        i++
                    }
                    val spanDur = rT[i] - rT[startI]
                    if (spanDur >= 0.35 && (i - startI) >= 2) {
                        // Guard: if we have actual reference pixel motion, confirm the span is genuinely static!
                        val isTrulyStatic = if (refFrameMotion != null && refFrameMotion.isNotEmpty()) {
                            val spanMotions = ((startI + 1)..i).mapNotNull { k ->
                                val rIdx = useIdx[k]
                                if (rIdx in refFrameMotion.indices) refFrameMotion[rIdx] else null
                            }
                            spanMotions.isEmpty() || spanMotions.average() < 2.8
                        } else true
                        if (isTrulyStatic) {
                            freezes += FreezeSegment(
                                refOffsetSec = round4(rT[startI] - r0),
                                ogSec = round4(anchorT),
                                durationSec = round4(spanDur),
                            )
                        }
                    }
                    i++
                }
                if (freezes.isNotEmpty()) {
                    val movingIdx = (0 until uCount).filter { k ->
                        freezes.none { fr ->
                            rRel[k] >= fr.refOffsetSec && rRel[k] <= (fr.refOffsetSec + fr.durationSec)
                        }
                    }
                    val spdEst = if (movingIdx.size >= 2) {
                        val slopes = mutableListOf<Double>()
                        for (m in 1 until movingIdx.size) {
                            val a = movingIdx[m - 1]
                            val b = movingIdx[m]
                            val dr = max(1e-3, rRel[b] - rRel[a])
                            val sl = (pathOgT[b] - pathOgT[a]) / dr
                            if (sl > 0.15) slopes += sl
                        }
                        if (slopes.isNotEmpty()) {
                            val sorted = slopes.sorted()
                            sorted[sorted.size / 2].coerceIn(0.25, 4.0)
                        } else 1.0
                    } else 1.0
                    bestScore = dpMean
                    bestSpeed = round3(spdEst)
                    bestOffset = pathOgT[0] - bestSpeed * rRel[0]
                    bestFreezes = freezes
                    dpOgStart = pathOgT[0]
                    dpOgEnd = pathOgT[uCount - 1]
                }
            }
        }

        // Snap very close to common clean multipliers
        val common = doubleArrayOf(0.25, 0.33, 0.5, 0.67, 0.75, 1.0, 1.25, 1.5, 2.0, 2.5, 3.0, 4.0)
        if (bestSpeed > 0.01) {
            for (c in common) {
                if (abs(bestSpeed - c) < 0.04) {
                    bestSpeed = c
                    break
                }
            }
        }

        val signedFinal = if (reverse) -bestSpeed else bestSpeed
        val shotDur = (refTimes.last() - refTimes.first()) + (1.0 / 30.0)
        val rawStart: Double
        val rawEnd: Double
        if (bestFreezes.isNotEmpty()) {
            rawStart = dpOgStart ?: bestOffset
            rawEnd = dpOgEnd ?: (rawStart + 0.1)
        } else {
            val t0 = bestOffset
            val t1 = bestOffset + signedFinal * shotDur
            rawStart = min(t0, t1)
            rawEnd = max(t0, t1)
        }
        val ogStart = rawStart.coerceIn(0.0, ogT1)
        val ogEnd = rawEnd.coerceIn(ogStart + 0.04, max(ogStart + 0.04, ogT1))
        return TimingModel(
            score = bestScore,
            speed = round3(bestSpeed),
            offsetSec = bestOffset,
            reverse = reverse,
            freezeSegments = bestFreezes,
            ogStartSec = round4(ogStart),
            ogEndSec = round4(ogEnd),
        )
    }

    /**
     * Align a reference shot against a dense window of OG frames to auto-detect
     * speed (slow-mo / fast-forward), reverse playback, and mid-shot freeze holds.
     */
    fun alignShotTiming(
        refFrames: List<RgbFrame>,
        refTimes: DoubleArray,
        ogFrames: List<RgbFrame>,
        ogTimes: DoubleArray,
        mask: BooleanArray?,
        flipped: Boolean,
        cxNorm: Double,
        cyNorm: Double,
        zoom: Double,
    ): TimingAlignment {
        if (refFrames.size < 2 || ogFrames.size < 2) {
            val s = ogTimes.firstOrNull() ?: 0.0
            val e = ogTimes.lastOrNull() ?: (s + 0.1)
            return TimingAlignment(1.0, false, emptyList(), s, e, 0f, 0f)
        }
        val ow = ogFrames.first().width
        val oh = ogFrames.first().height
        val refAr = refFrames.first().width.toDouble() / max(1, refFrames.first().height)
        val box = aspectCropBox(ow, oh, refAr, cxNorm, cyNorm, zoom)

        // Mask out pure black / white flash reference frames
        val usable = BooleanArray(refFrames.size) { i ->
            val sm = resize(refFrames[i], 32, 32)
            var sum = 0.0; var sumSq = 0.0
            for (y in 0 until 32) for (x in 0 until 32) {
                val lv = sm.luma(x, y).toDouble()
                sum += lv; sumSq += lv * lv
            }
            val mean = sum / 1024.0
            val std = sqrt((sumSq / 1024.0 - mean * mean).coerceAtLeast(0.0))
            mean >= 14.0 && mean <= 242.0 && std >= 7.0
        }
        if (usable.count { it } < 2) usable.fill(true)

        val ogCropped = ogFrames.map { fr ->
            val c = crop(fr, box)
            if (flipped) flipHorizontal(c) else c
        }
        val refDescs = refFrames.map { makeDescriptor(it, size = 24, mask = mask) }
        val ogDescs = ogCropped.map { makeDescriptor(it, size = 24, mask = null) }
        val simMat = Array(refFrames.size) { i ->
            val rd = refDescs[i]
            FloatArray(ogFrames.size) { j -> dot(rd, ogDescs[j]) }
        }

        // Compute per-frame reference pixel motion (for both whole-shot and mid-shot freeze guards)
        val refMotion = DoubleArray(refFrames.size)
        val refSm = refFrames.map { resize(it, 32, 32) }
        for (i in 1 until refSm.size) {
            val a = refSm[i - 1]
            val b = refSm[i]
            var d = 0.0
            for (y in 0 until 32) for (x in 0 until 32) d += abs(a.luma(x, y) - b.luma(x, y))
            refMotion[i] = d / 1024.0
        }

        val usableIdx = usable.indices.filter { usable[it] }
        var allowStatic = false
        if (usableIdx.size >= 3) {
            val diffs = (1 until usableIdx.size).map { m -> refMotion[usableIdx[m]] }.sorted()
            val p75 = diffs[(diffs.size * 0.75).toInt().coerceIn(0, diffs.lastIndex)]
            allowStatic = p75 < 2.2
        }

        val fwd = fitTimingModel(simMat, refTimes, ogTimes, usable, reverse = false, allowStatic = allowStatic, refFrameMotion = refMotion)
        val rev = fitTimingModel(simMat, refTimes, ogTimes, usable, reverse = true, allowStatic = false, refFrameMotion = refMotion)

        // Require reverse to beat forward by a clear margin (+0.06) to prevent false reversals
        val best = if (rev.score > fwd.score + 0.06f) rev else fwd

        // Verify exact masked weighted similarity on up to 5 evenly spaced usable frames
        val checkIdx = if (usableIdx.size > 5) {
            (0 until 5).map { k -> usableIdx[(k * (usableIdx.size - 1) / 4.0).roundToInt()] }
        } else usableIdx
        val signedSpd = if (best.reverse) -best.speed else best.speed
        val verScores = checkIdx.map { i ->
            val rOff = refTimes[i] - refTimes[0]
            val jBest = if (best.freezeSegments.isNotEmpty()) {
                val row = simMat[i]
                var bj = 0
                for (j in 1 until row.size) if (row[j] > row[bj]) bj = j
                bj
            } else {
                val predT = best.offsetSec + signedSpd * rOff
                var bj = 0
                var bd = abs(ogTimes[0] - predT)
                for (j in 1 until ogTimes.size) {
                    val d = abs(ogTimes[j] - predT)
                    if (d < bd) { bd = d; bj = j }
                }
                bj
            }
            makeMaskedWeightedPair(refFrames[i], ogCropped[jBest], mask = mask, size = 32)
        }
        val conf = if (verScores.isNotEmpty()) {
            (verScores.average().toFloat()).coerceIn(0f, 1f)
        } else 0f
        return TimingAlignment(
            speed = best.speed,
            reverse = best.reverse,
            freezeSegments = best.freezeSegments,
            ogStartSec = best.ogStartSec,
            ogEndSec = best.ogEndSec,
            confidence = conf,
            rankScore = conf + if (!best.reverse) 0.03f else 0f,
        )
    }

    /**
     * Detect color grade, B&W, HSV sepia, tint (after contrast adjustment), vignette, and
     * flash-white / fade-black edge transitions comparing a ref shot against matched OG frames.
     */
    fun detectShotEffects(
        refShotFrames: List<RgbFrame>,
        ogShotFrames: List<RgbFrame>,
        mask: BooleanArray,
        refFps: Double = 6.0,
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

        val hueList = ArrayList<Double>()
        for ((rf, of) in pairs) {
            for (y in 0 until h step 2) {
                for (x in 0 until w step 2) {
                    val idx = y * w + x
                    if (idx < mask.size && mask[idx]) continue
                    val rr = rf.r(x, y); val rg = rf.g(x, y); val rb = rf.b(x, y)
                    val or = of.r(x, y); val og = of.g(x, y); val ob = of.b(x, y)
                    val mxR = max(max(rr, rg), rb)
                    val mnR = min(min(rr, rg), rb)
                    val deltaR = mxR - mnR
                    refSatSum += deltaR
                    ogSatSum += max(max(or, og), ob) - min(min(or, og), ob)
                    refMeanL += rf.luma(x, y)
                    ogMeanL += of.luma(x, y)
                    rSumRef += rr; gSumRef += rg; bSumRef += rb
                    rSumOg += or; gSumOg += og; bSumOg += ob
                    if (deltaR > 25 && mxR > 0) {
                        val hueDeg = when (mxR) {
                            rr -> 60.0 * (((rg - rb).toDouble() / deltaR + 6.0) % 6.0)
                            rg -> 60.0 * ((rb - rr).toDouble() / deltaR + 2.0)
                            else -> 60.0 * ((rr - rg).toDouble() / deltaR + 4.0)
                        }
                        hueList += hueDeg / 2.0 // OpenCV 0..180 scale
                    }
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
        val contrast = if (ogStd > 4.0) (refStd / ogStd).coerceIn(0.55, 2.20) else 1.0
        val cleanContrast = if (abs(contrast - 1.0) > 0.10) contrast else 1.0
        val brightness = ((refMeanL - ogMeanL) / 255.0).coerceIn(-0.45, 0.45)
        val cleanBrightness = if (abs(brightness) > 0.04) brightness else 0.0
        val saturation = if (!grayscale && ogSat > 6.0) (refSat / ogSat).coerceIn(0.25, 2.20) else 1.0
        val cleanSat = if (abs(saturation - 1.0) > 0.12) saturation else 1.0

        // Tint ratios computed AFTER adjusting OG means for brightness/contrast
        val adjOgR = (((rSumOg / totalPx) / 255.0 - 0.5) * cleanContrast + 0.5 + cleanBrightness).coerceIn(0.0, 1.0) * 255.0
        val adjOgG = (((gSumOg / totalPx) / 255.0 - 0.5) * cleanContrast + 0.5 + cleanBrightness).coerceIn(0.0, 1.0) * 255.0
        val adjOgB = (((bSumOg / totalPx) / 255.0 - 0.5) * cleanContrast + 0.5 + cleanBrightness).coerceIn(0.0, 1.0) * 255.0
        val rRef = rSumRef / totalPx; val gRef = gSumRef / totalPx; val bRef = bSumRef / totalPx
        val oMeanCh = ((adjOgR + adjOgG + adjOgB) / 3.0).coerceAtLeast(10.0)
        val rMeanCh = ((rRef + gRef + bRef) / 3.0).coerceAtLeast(10.0)
        val gR = (rRef / rMeanCh) / (adjOgR / oMeanCh).coerceAtLeast(0.2)
        val gG = (gRef / rMeanCh) / (adjOgG / oMeanCh).coerceAtLeast(0.2)
        val gB = (bRef / rMeanCh) / (adjOgB / oMeanCh).coerceAtLeast(0.2)

        var sepia = false
        if (!grayscale && rRef > gRef * 1.12 && gRef > bRef * 1.18 && (gR / gB.coerceAtLeast(0.1)) > 1.30 && hueList.size > 40) {
            val hMean = hueList.average()
            val hStd = sqrt(hueList.sumOf { (it - hMean) * (it - hMean) } / hueList.size)
            val hSorted = hueList.sorted()
            val hMed = hSorted[hSorted.size / 2]
            sepia = hStd < 14.0 && hMed in 8.0..32.0
        }
        val cleanTint = if (!grayscale && !sepia && max(max(abs(gR - 1.0), abs(gG - 1.0)), abs(gB - 1.0)) > 0.10) {
            Triple(round3(gR.coerceIn(0.65, 1.45)), round3(gG.coerceIn(0.65, 1.45)), round3(gB.coerceIn(0.65, 1.45)))
        } else {
            Triple(1.0, 1.0, 1.0)
        }

        val vig = detectVignette(pairs, mask, w, h)
        val fpsUse = refFps.coerceIn(1.0, 60.0)
        val fadeIn = detectEdgeFade(refShotFrames, ogShotFrames, fromStart = true, fps = fpsUse)
        val fadeOut = detectEdgeFade(refShotFrames, ogShotFrames, fromStart = false, fps = fpsUse)

        return ShotEffects(
            grayscale = grayscale,
            sepia = sepia,
            brightness = round3(cleanBrightness),
            contrast = round3(cleanContrast),
            saturation = round3(cleanSat),
            tintRgb = cleanTint,
            vignette = round3(vig),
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

    private fun frameMeanLuma(f: RgbFrame): Double {
        var s = 0.0; var c = 0
        for (y in 0 until f.height step 3) {
            for (x in 0 until f.width step 3) {
                s += f.luma(x, y); c++
            }
        }
        return s / max(1, c)
    }

    private fun detectEdgeFade(
        refFrames: List<RgbFrame>,
        ogFrames: List<RgbFrame>,
        fromStart: Boolean,
        fps: Double,
    ): FadeSpec {
        if (refFrames.size < 4) return FadeSpec()
        val refOrd = if (fromStart) refFrames else refFrames.reversed()
        val ogOrd = if (fromStart) ogFrames else ogFrames.reversed()
        val refLumas = refOrd.map(::frameMeanLuma)
        val ogLumas = ogOrd.map(::frameMeanLuma)
        val body = refLumas.drop(refLumas.size / 3).average()
        val edgeCount = min(refLumas.size, max(4, (fps * 1.2).roundToInt()))
        val edgeDiffs = DoubleArray(edgeCount) { i ->
            val oi = if (ogLumas.size == 1) 0 else {
                (i.toDouble() * (ogLumas.size - 1) / max(1, refLumas.size - 1)).roundToInt()
                    .coerceIn(0, ogLumas.lastIndex)
            }
            refLumas[i] - ogLumas[oi]
        }

        // White flash: edge noticeably brighter than shot baseline AND matched OG
        val wThr = max(45.0, (255.0 - body) * 0.45)
        if (refLumas[0] > max(205.0, body + 42.0) && edgeDiffs[0] > max(35.0, wThr * 0.65)) {
            var k = 0
            while (k < edgeCount &&
                refLumas[k] > body + max(22.0, (255.0 - body) * 0.20) &&
                edgeDiffs[k] > 20.0
            ) k++
            if (k >= 2) return FadeSpec("white", round3(min(1.0, k / fps)))
        }

        // Black fade: edge noticeably darker than shot baseline AND matched OG
        val bThr = max(28.0, body * 0.42)
        if (refLumas[0] < min(38.0, body - 32.0) && edgeDiffs[0] < -max(28.0, bThr * 0.55)) {
            var k = 0
            while (k < edgeCount &&
                refLumas[k] < body - max(18.0, body * 0.18) &&
                edgeDiffs[k] < -16.0
            ) k++
            if (k >= 2) return FadeSpec("black", round3(min(1.5, k / fps)))
        }
        return FadeSpec()
    }

    private fun gradMag(gray: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val gx = gray[row + x + 1] - gray[row + x - 1]
                val gy = gray[row + w + x] - gray[row - w + x]
                out[row + x] = hypot(gx, gy)
            }
        }
        return out
    }

    private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0
    private fun round4(v: Double): Double = (v * 10000.0).roundToInt() / 10000.0

    internal fun resizeMask(src: BooleanArray, sw: Int, sh: Int, tw: Int, th: Int): BooleanArray {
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
