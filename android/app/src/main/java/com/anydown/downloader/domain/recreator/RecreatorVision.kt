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
 *  - Active-box trimming (strips black/white meme banners & letterbox bars)
 *  - Meme-text ignore mask (static high-edge / low-variance pixels)
 *  - Auto speed (slow-mo / fast-forward), reverse playback & monotonic-DP freeze-frame detection
 *  - Flash and fade detection
 *
 * Finding where a shot came from is [ShotMatcher]'s job, and colour [GradeFit]'s.
 */
object RecreatorVision {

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
     * Build a boolean ignore mask (true = likely static meme text / watermark overlay).
     * Flags pixels that remain consistently high-contrast with low temporal variance.
     */
    fun buildTextIgnoreMask(frames: List<RgbFrame>, maxMaskRatio: Double = 0.40, brightOnly: Boolean = false): BooleanArray {
        val step = max(1, frames.size / 20)
        val finder = CaptionFinder(frames.first().width, frames.first().height, brightOnly)
        frames.filterIndexed { idx, _ -> idx % step == 0 }.take(20).forEach(finder::add)
        return finder.mask(maxMaskRatio)
    }

    /** Finds what [buildTextIgnoreMask] does in frames that come one at a time, so large ones needn't be kept. */
    class CaptionFinder(private val w: Int, private val h: Int, private val brightOnly: Boolean = false) {
        private val sum = FloatArray(w * h)
        private val squares = FloatArray(w * h)
        private val edgeCount = IntArray(w * h)
        private var n = 0

        fun add(f: RgbFrame) {
            val luma = FloatArray(w * h) { f.luma(it % w, it / w) }
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val idx = y * w + x
                    sum[idx] += luma[idx]
                    squares[idx] += luma[idx] * luma[idx]
                    if (x in 1 until (w - 1) && y in 1 until (h - 1)) {
                        val gx = abs(luma[idx + 1] - luma[idx - 1])
                        val gy = abs(luma[idx + w] - luma[idx - w])
                        if (gx + gy > 42f) edgeCount[idx]++
                    }
                }
            }
            n++
        }

        fun mask(maxMaskRatio: Double = 0.40): BooleanArray {
            val size = w * h
            val mask = BooleanArray(size)
            if (n < 4) return mask
            var found = 0
            for (i in 0 until size) {
                val mean = sum[i] / n
                val std = sqrt(max(0f, squares[i] / n - mean * mean))
                val eRatio = edgeCount[i].toFloat() / n
                // Static high-edge outline + extreme bright/dark fill typical of meme text
                if (std < 9.5f && eRatio > 0.72f && (mean > 185f || !brightOnly && mean < 45f)) {
                    mask[i] = true
                    found++
                }
            }
            // Too aggressive — safer to return empty mask
            if (found >= size * maxMaskRatio) return BooleanArray(size)
            // Dilate slightly by 1px to cover anti-aliased outlines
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
            return if (dilated.count { it } <= size * maxMaskRatio) dilated else mask
        }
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
     * The colour changes and edge fades that turn the original into the reference.
     * [ogShotFrames] line up with [refShotFrames] one to one.
     */
    fun detectShotEffects(
        refShotFrames: List<RgbFrame>,
        ogShotFrames: List<RgbFrame>,
        mask: BooleanArray,
        refFps: Double = 6.0,
    ): ShotEffects {
        if (refShotFrames.isEmpty() || ogShotFrames.isEmpty()) return ShotEffects()
        // Away from the ends, where a fade or flash would pass for a grade.
        val last = min(refShotFrames.size, ogShotFrames.size) - 1
        val pairs = (0 until min(5, last + 1)).map { i -> (last * (0.2 + 0.15 * i)).roundToInt() }.distinct()
            .map { refShotFrames[it] to ogShotFrames[it] }
        val fps = refFps.coerceIn(1.0, 60.0)
        return GradeFit.fit(pairs, mask).copy(
            fadeIn = detectEdgeFade(refShotFrames, ogShotFrames, fromStart = true, fps = fps),
            fadeOut = detectEdgeFade(refShotFrames, ogShotFrames, fromStart = false, fps = fps),
        )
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
        fun ogLuma(i: Int) = ogLumas[
            if (ogLumas.size == 1) 0
            else (i.toDouble() * (ogLumas.size - 1) / max(1, refLumas.size - 1)).roundToInt().coerceIn(0, ogLumas.lastIndex),
        ]
        val edgeDiffs = DoubleArray(edgeCount) { i -> refLumas[i] - ogLuma(i) }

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

        // A dark scene has too little light to lose for that, so go by how much of the original's is left.
        val left = refLumas.indices.map { (refLumas[it] + 1) / (ogLuma(it) + 1) }
        val usual = left.drop(left.size / 3).sorted().let { it[it.size / 2] }
        if (left[0] < usual * 0.5 && ogLuma(0) > 5) {
            val k = left.indexOfFirst { it >= usual * 0.9 }
            // Bit by bit, or it's another picture.
            if (k in 3..edgeCount && (1..k).all { (left[it] - left[it - 1]) / usual in -0.05..0.45 }) {
                return FadeSpec("black", round3(min(1.5, k / fps)))
            }
        }
        return FadeSpec()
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
