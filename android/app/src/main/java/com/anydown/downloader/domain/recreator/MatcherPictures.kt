package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.ShotMatcher.Companion.SPREAD
import com.anydown.downloader.domain.recreator.ShotMatcher.Companion.coveredBy
import com.anydown.downloader.domain.recreator.ShotMatcher.Companion.dot
import com.anydown.downloader.domain.recreator.ShotMatcher.Placement
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

// What [ShotMatcher] compares pictures with. None of it knows about shots or time.

/** Brightness only. Colour is the first thing an edit changes. */
internal class Plane(val w: Int, val h: Int, val v: FloatArray) {

    /** Averages rather than skips pixels, so detail doesn't turn into noise. */
    fun resized(tw: Int, th: Int): Plane {
        if (tw == w && th == h) return this
        val sums = Sums(this)
        val out = FloatArray(tw * th)
        for (y in 0 until th) for (x in 0 until tw) {
            out[y * tw + x] = sums.mean(x * w / tw.toDouble(), y * h / th.toDouble(), (x + 1) * w / tw.toDouble(), (y + 1) * h / th.toDouble())
        }
        return Plane(tw, th, out)
    }

    companion object {
        fun of(f: RgbFrame) = Plane(f.width, f.height, FloatArray(f.width * f.height) { i ->
            0.299f * (f.data[i * 3].toInt() and 0xFF) + 0.587f * (f.data[i * 3 + 1].toInt() and 0xFF) +
                0.114f * (f.data[i * 3 + 2].toInt() and 0xFF)
        })
    }
}

/** Running totals, which give the average of any rectangle in constant time. */
internal class Sums(plane: Plane) {
    val w = plane.w
    val h = plane.h
    private val row = w + 1
    private val s = DoubleArray(row * (h + 1)).also { t ->
        for (y in 0 until h) {
            var line = 0.0
            for (x in 0 until w) {
                line += plane.v[y * w + x]
                t[(y + 1) * row + x + 1] = t[y * row + x + 1] + line
            }
        }
    }

    private fun upTo(x: Double, y: Double): Double {
        val cx = x.coerceIn(0.0, w.toDouble())
        val cy = y.coerceIn(0.0, h.toDouble())
        val x0 = min(cx.toInt(), w - 1)
        val y0 = min(cy.toInt(), h - 1)
        val fx = cx - x0
        val fy = cy - y0
        val i = y0 * row + x0
        val a = s[i] + (s[i + 1] - s[i]) * fx
        val b = s[i + row] + (s[i + row + 1] - s[i + row]) * fx
        return a + (b - a) * fy
    }

    fun mean(x0: Double, y0: Double, x1: Double, y1: Double): Float =
        ((upTo(x1, y1) - upTo(x0, y1) - upTo(x1, y0) + upTo(x0, y0)) / max(1e-6, (x1 - x0) * (y1 - y0))).toFloat()
}

/** A small grid laid over the picture, on which references and originals are compared. */
internal class Grid(private val gw: Int, private val gh: Int, private val ar: Double) {

    fun mask(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = BooleanArray(gw * gh) { i ->
            val x0 = i % gw * w / gw
            val x1 = max(x0 + 1, (i % gw + 1) * w / gw)
            val y0 = i / gw * h / gh
            val y1 = max(y0 + 1, (i / gw + 1) * h / gh)
            var covered = 0
            for (y in y0 until y1) for (x in x0 until x1) if (mask[y * w + x]) covered++
            covered * 4 > (x1 - x0) * (y1 - y0)
        }
        return if (out.count { !it } < out.size / 4) BooleanArray(out.size) else out
    }

    fun reference(p: Plane, mask: BooleanArray): FloatArray = normalised(p.resized(gw, gh).v.copyOf(), mask)

    fun original(s: Sums, place: Placement, mask: BooleanArray): FloatArray {
        val bh = min(s.h.toDouble(), s.w / ar) / place.zoom
        val bw = bh * ar
        val x0 = (place.cx * s.w - bw / 2).coerceIn(0.0, max(0.0, s.w - bw))
        val y0 = (place.cy * s.h - bh / 2).coerceIn(0.0, max(0.0, s.h - bh))
        val cw = bw / gw
        val ch = bh / gh
        return normalised(FloatArray(gw * gh) { i ->
            if (mask[i]) 0f else {
                val gx = if (place.flip) gw - 1 - i % gw else i % gw
                s.mean(x0 + gx * cw, y0 + i / gw * ch, x0 + (gx + 1) * cw, y0 + (i / gw + 1) * ch)
            }
        }, mask)
    }

    /** What's left of a [reference] or [original] once the broad light and shade is gone. */
    fun detail(v: FloatArray, mask: BooleanArray): FloatArray {
        val sums = Sums(Plane(gw, gh, v))
        return normalised(FloatArray(v.size) { i ->
            val x = i % gw
            val y = i / gw
            val x0 = max(0, x - 2).toDouble()
            val y0 = max(0, y - 2).toDouble()
            if (mask[i]) 0f else v[i] - sums.mean(x0, y0, min(gw, x + 3).toDouble(), min(gh, y + 3).toDouble())
        }, mask, floor = 0f)
    }

    /** Zero average and unit length, so brightness and contrast changes cancel out. */
    private fun normalised(v: FloatArray, mask: BooleanArray, floor: Float = 4f): FloatArray {
        var sum = 0f
        var n = 0
        for (i in v.indices) if (!mask[i]) { sum += v[i]; n++ }
        val mean = sum / max(1, n)
        var sq = 0f
        for (i in v.indices) {
            v[i] = if (mask[i]) 0f else v[i] - mean
            sq += v[i] * v[i]
        }
        // A floor, so an almost black frame doesn't match on its noise.
        val length = sqrt(max(sq, max(n * floor, 1e-9f)))
        for (i in v.indices) v[i] /= length
        return v
    }

    companion object {
        fun forPicture(w: Int, h: Int): Grid {
            val ar = w.toDouble() / h
            val gh = sqrt(900 / ar).roundToInt().coerceIn(12, 60)
            return Grid((gh * ar).roundToInt().coerceIn(12, 60), gh, ar)
        }
    }
}

/** A reference frame, ready to be tried at different sizes. */
internal class Template(frame: RgbFrame, private val mask: BooleanArray) {
    private val plane = Plane.of(frame)

    class Scaled(val w: Int, val h: Int, val zoom: Double, val offsets: IntArray, val mirrored: IntArray, val values: FloatArray) {
        /** The first this many points are spread over the whole picture. */
        val few = values.size / SPREAD
        val fewMean = (0 until few).sumOf { values[it].toDouble() }.toFloat() / few
        val fewLength = sqrt((0 until few).sumOf { (values[it] - fewMean).toDouble().pow(2) }).toFloat()
    }

    fun at(zoom: Double, fw: Int, fh: Int, points: Int = 420): Scaled? {
        val ar = plane.w.toDouble() / plane.h
        val bh = min(fh.toDouble(), fw / ar) / zoom
        val th = bh.roundToInt().coerceAtMost(fh)
        val tw = (bh * ar).roundToInt().coerceAtMost(fw)
        if (tw < 8 || th < 8) return null
        val small = plane.resized(tw, th)
        val hidden = coveredBy(mask, plane.w, plane.h, tw, th)
        val all = (0 until tw * th).filter { !hidden[it] }.ifEmpty { (0 until tw * th).toList() }
        // An odd stride, so the points used don't line up in columns.
        val stride = max(1, all.size / points).let { if (it > 1 && tw % it == 0) it + 1 else it }
        val used = all.filterIndexed { i, _ -> i % stride == 0 }.let { u -> u.indices.sortedBy { it % SPREAD }.map(u::get) }
        if (used.size < 24) return null
        val mean = used.sumOf { small.v[it].toDouble() }.toFloat() / used.size
        val values = FloatArray(used.size) { small.v[used[it]] - mean }
        val length = sqrt(max(dot(values, values), used.size * 6f))
        for (i in values.indices) values[i] /= length
        return Scaled(
            tw, th, zoom,
            IntArray(used.size) { used[it] / tw * fw + used[it] % tw },
            IntArray(used.size) { used[it] / tw * fw + (tw - 1 - used[it] % tw) },
            values,
        )
    }
}
