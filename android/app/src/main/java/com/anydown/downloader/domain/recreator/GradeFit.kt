package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Finds the filter settings that make an original look like the reference.
 *
 * Instead of working settings out from averages, it runs the same sums ffmpeg
 * will and keeps what comes closest. A setting only stays if it earns its place,
 * so an untouched clip is left untouched.
 */
internal object GradeFit {

    private const val CELL = 4

    /** Average colour of a small patch in both, and how far from the centre it is. */
    private class Patch(val ref: DoubleArray, val og: DoubleArray, val radius: Double)

    private enum class Look { AS_IS, GRAY, SEPIA }

    private const val CONTRAST = 0
    private const val BRIGHTNESS = 1
    private const val SATURATION = 2
    private const val GAMMA = 3
    private const val RED = 4
    private const val BLUE = 6
    private const val VIGNETTE = 7

    private val NEUTRAL = doubleArrayOf(1.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0, 0.0)
    private val LOWEST = doubleArrayOf(0.5, -0.45, 0.0, 0.5, 0.65, 0.65, 0.65, 0.0)
    private val HIGHEST = doubleArrayOf(2.2, 0.45, 2.5, 2.0, 1.45, 1.45, 1.45, 0.95)

    fun fit(pairs: List<Pair<RgbFrame, RgbFrame>>, mask: BooleanArray): ShotEffects {
        val patches = pairs.flatMap { (ref, og) -> patches(ref, og, mask) }
        if (patches.size < 24) return ShotEffects()
        val untouched = error(patches, Look.AS_IS, NEUTRAL)
        if (untouched < 0.012) return ShotEffects()

        val fits = Look.entries.map { look -> look to search(patches, look) }
        val plain = fits.first().second
        val plainError = error(patches, Look.AS_IS, plain)
        // With the colour all but gone, it's really one of the other two. Otherwise
        // they have to be clearly closer to be the answer.
        val handicap = if (plain[SATURATION] < 0.15) 1.15 else 0.9
        val (look, values) = fits.drop(1).minBy { (look, v) -> error(patches, look, v) }
            .takeIf { (look, v) -> error(patches, look, v) < plainError * handicap } ?: (Look.AS_IS to plain)
        val fitted = error(patches, look, values)
        // Two copies of one video differ a little anyway. It's only a grade if it
        // accounts for most of the difference.
        if (fitted > untouched * 0.6 || fitted > spread(patches) * 0.6) return ShotEffects()

        // Whatever makes little difference goes back to neutral.
        val allowed = fitted * 1.15 + 0.001
        for (group in listOf(listOf(VIGNETTE), listOf(GAMMA), (RED..BLUE).toList(), listOf(SATURATION), listOf(CONTRAST), listOf(BRIGHTNESS))) {
            val without = values.copyOf()
            group.forEach { without[it] = NEUTRAL[it] }
            val again = search(patches, look, without, group.toSet() + unused(look) + values.indices.filter { values[it] == NEUTRAL[it] })
            if (error(patches, look, again) <= allowed) again.copyInto(values)
        }
        fun at(i: Int) = (values[i] * 1000).roundToInt() / 1000.0
        return ShotEffects(
            grayscale = look == Look.GRAY,
            sepia = look == Look.SEPIA,
            brightness = at(BRIGHTNESS),
            contrast = at(CONTRAST),
            saturation = at(SATURATION),
            gamma = at(GAMMA),
            tintRgb = Triple(at(RED), at(RED + 1), at(BLUE)),
            vignette = at(VIGNETTE),
        )
    }

    /** How far off a single flat colour would be. A fit not well below that shows nothing. */
    private fun spread(patches: List<Patch>): Double {
        val mean = DoubleArray(3) { c -> patches.sumOf { it.ref[c] } / patches.size }
        return sqrt(patches.sumOf { p -> (0..2).sumOf { c -> (p.ref[c] - mean[c]).pow(2) } } / (patches.size * 3))
    }

    /** What has no effect, or isn't applied, alongside a look. */
    private fun unused(look: Look): Set<Int> = when (look) {
        Look.AS_IS -> emptySet()
        Look.GRAY -> setOf(SATURATION, RED, RED + 1, BLUE)
        Look.SEPIA -> setOf(RED, RED + 1, BLUE)
    }

    private fun search(patches: List<Patch>, look: Look, from: DoubleArray = NEUTRAL, fixed: Set<Int> = unused(look)): DoubleArray {
        val best = from.copyOf()
        var bestError = error(patches, look, best)
        var step = 0.16
        while (step > 0.004) {
            var moved = false
            for (i in best.indices) {
                if (i in fixed) continue
                for (direction in intArrayOf(1, -1)) {
                    val was = best[i]
                    // A little brightness goes as far as a lot of anything else.
                    best[i] = (was + direction * step * (if (i == BRIGHTNESS) 0.4 else 1.0)).coerceIn(LOWEST[i], HIGHEST[i])
                    val e = error(patches, look, best)
                    if (e < bestError - 1e-6) {
                        bestError = e
                        moved = true
                        break
                    }
                    best[i] = was
                }
            }
            if (!moved) step /= 2
        }
        return best
    }

    private fun error(patches: List<Patch>, look: Look, v: DoubleArray): Double {
        var sum = 0.0
        val out = DoubleArray(3)
        for (p in patches) {
            apply(p.og, p.radius, look, v, out)
            for (c in 0..2) sum += (out[c] - p.ref[c]) * (out[c] - p.ref[c])
        }
        return sqrt(sum / (patches.size * 3))
    }

    /** The same steps, in the same order, as RecreatorFilterBuilder.buildEffectFilters. */
    private fun apply(og: DoubleArray, radius: Double, look: Look, v: DoubleArray, out: DoubleArray) {
        var r = og[0]
        var g = og[1]
        var b = og[2]
        if (look == Look.SEPIA) {
            r = (.393 * og[0] + .769 * og[1] + .189 * og[2]).coerceAtMost(1.0)
            g = (.349 * og[0] + .686 * og[1] + .168 * og[2]).coerceAtMost(1.0)
            b = (.272 * og[0] + .534 * og[1] + .131 * og[2]).coerceAtMost(1.0)
        }
        val y = 0.299 * r + 0.587 * g + 0.114 * b
        // eq works on video levels, where black is 16 and white 235.
        var level = ((16 + 219 * y) / 255 - 0.5) * v[CONTRAST] + 0.5 + v[BRIGHTNESS]
        level = level.coerceIn(0.0, 1.0)
        if (v[GAMMA] != 1.0) level = level.pow(1 / v[GAMMA])
        val luma = (level * 255 - 16) / 219
        val colour = if (look == Look.GRAY) 0.0 else v[SATURATION]
        val dr = (r - y) * colour
        val db = (b - y) * colour
        val edge = if (v[VIGNETTE] > 0) cos(v[VIGNETTE] * radius).pow(4) else 1.0
        out[0] = (luma + dr).coerceIn(0.0, 1.0) * v[RED] * edge
        out[1] = (luma - (0.299 * dr + 0.114 * db) / 0.587).coerceIn(0.0, 1.0) * v[RED + 1] * edge
        out[2] = (luma + db).coerceIn(0.0, 1.0) * v[BLUE] * edge
    }

    /** Averaged over patches, so being a pixel out doesn't look like lost contrast. */
    private fun patches(ref: RgbFrame, ogFrame: RgbFrame, mask: BooleanArray): List<Patch> {
        val out = mutableListOf<Patch>()
        val nx = ref.width / CELL
        val ny = ref.height / CELL
        for (cy in 0 until ny) for (cx in 0 until nx) {
            val covered = (0 until CELL * CELL).any {
                mask.getOrElse((cy * CELL + it / CELL) * ref.width + cx * CELL + it % CELL) { false }
            }
            if (covered) continue
            out += Patch(
                average(ref, cx, cy, nx, ny), average(ogFrame, cx, cy, nx, ny),
                hypot((cx + 0.5) / nx * ref.width - ref.width / 2.0, (cy + 0.5) / ny * ref.height - ref.height / 2.0) /
                    hypot(ref.width / 2.0, ref.height / 2.0),
            )
        }
        val every = max(1, out.size / 260)
        return out.filterIndexed { i, _ -> i % every == 0 }
    }

    private fun average(f: RgbFrame, cx: Int, cy: Int, nx: Int, ny: Int): DoubleArray {
        val sum = DoubleArray(3)
        val xs = cx * f.width / nx until max(cx * f.width / nx + 1, (cx + 1) * f.width / nx)
        val ys = cy * f.height / ny until max(cy * f.height / ny + 1, (cy + 1) * f.height / ny)
        for (y in ys) for (x in xs) {
            sum[0] += f.r(x, y)
            sum[1] += f.g(x, y)
            sum[2] += f.b(x, y)
        }
        val n = xs.count() * ys.count() * 255.0
        return DoubleArray(3) { sum[it] / n }
    }
}
