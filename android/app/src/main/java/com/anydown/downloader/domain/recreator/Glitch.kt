package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.GlitchLook
import com.anydown.downloader.domain.recreator.RecreatorModels.Rgb
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Glitch transitions: a few frames between two scenes where the picture goes black,
 * flat-coloured, upside down or torn, differently on every frame.
 *
 * They're in no original, as the edit made them. So the scene before plays on
 * underneath, and what was done to each frame is done to it again. Copying the
 * frames themselves would bring the other edit's captions along.
 */
internal object Glitch {

    private const val MAX_SEC = 1.0

    /** A plain cut is one jump. Two could be a very short clip that just wasn't found. */
    private const val MIN_JUMPS = 4
    private const val JUMP = 0.8
    private const val SAME = 0.25

    /** [shots] with the glitches among those that weren't found filled in. */
    fun fill(
        shots: List<ShotPlan>,
        sources: List<SourceMeta>,
        frames: List<RgbFrame>,
        fps: Double,
        maskAt: (frame: Int) -> BooleanArray,
    ): List<ShotPlan> {
        val out = mutableListOf<ShotPlan>()
        var i = 0
        while (i < shots.size) {
            val before = out.lastOrNull()
            var end = i
            while (end < shots.size && shots[end].isMissing) end++
            val after = shots.getOrNull(end)
            if (end == i || before == null || after == null || shots[end - 1].refEndSec - shots[i].refStartSec > MAX_SEC) {
                end = max(end, i + 1)
                out += shots.subList(i, end)
                i = end
                continue
            }
            val first = (shots[i].refStartSec * fps).roundToInt().coerceIn(1, frames.lastIndex)
            var last = ((after.refStartSec * fps).roundToInt() - 1).coerceIn(first, frames.lastIndex)
            val mask = (first..last).map(maskAt).distinct().reduce { a, b -> BooleanArray(a.size) { a[it] || b[it] } }
            val seen = (first - 1..min(last + 1, frames.lastIndex)).map { Picture(frames[it], mask) }
            // A shot is sometimes only found from a few frames in.
            while (last > first && seen.size > last - first + 2 && seen[last - first + 1].change(seen[last - first + 2]) < SAME) last--
            val looks = read(seen.first(), seen.subList(1, last - first + 2), fps)
            if (looks == null) {
                out += shots.subList(i, end)
            } else {
                val from = shots[i].refStartSec
                val to = if (last == (after.refStartSec * fps).roundToInt() - 1) after.refStartSec else (last + 1) / fps
                val length = (to - from) * before.speed
                val source = sources.first { it.id == before.sourceId }
                // Where the original ends with the scene, its last moments play again.
                val latest = if (source.isImage) before.ogEndSec else max(0.0, source.durationSec - length)
                val start = if (before.reverse) max(0.0, before.ogStartSec - length) else min(before.ogEndSec, latest)
                out += before.copy(
                    refStartSec = from, refEndSec = to,
                    ogStartSec = start, ogEndSec = start + length,
                    freezeSegments = emptyList(),
                    matchMethod = ShotPlan.GLITCH,
                    effects = before.effects.copy(fadeIn = FadeSpec(), fadeOut = FadeSpec(), glitch = looks),
                )
                val early = after.refStartSec - to
                out += if (early <= 0) after else after.startingEarlier(early)
                end++
            }
            i = end
        }
        return out.mapIndexed { id, shot -> shot.copy(id = id) }
    }

    private fun ShotPlan.startingEarlier(sec: Double): ShotPlan = when {
        freezeSegments.isNotEmpty() -> copy(
            refStartSec = refStartSec - sec, ogStartSec = max(0.0, ogStartSec - sec * speed),
            freezeSegments = freezeSegments.map { it.copy(refOffsetSec = it.refOffsetSec + sec) },
        )
        reverse -> copy(refStartSec = refStartSec - sec, ogEndSec = ogEndSec + sec * speed)
        else -> copy(refStartSec = refStartSec - sec, ogStartSec = max(0.0, ogStartSec - sec * speed))
    }

    /** What was done to each of [frames], or null when they aren't a glitch. [before] is the scene as it should look. */
    private fun read(before: Picture, frames: List<Picture>, fps: Double): List<GlitchLook>? {
        val changes = (listOf(before) + frames).zipWithNext { a, b -> a.change(b) }
        if (changes.count { it > JUMP } < MIN_JUMPS) return null
        val looks = mutableListOf<GlitchLook>()
        frames.forEachIndexed { i, frame ->
            val previous = looks.lastOrNull()
            if (previous != null && changes[i] < SAME) {
                looks[looks.lastIndex] = previous.copy(durationSec = previous.durationSec + 1 / fps)
            } else {
                looks += look(before, frame).copy(atSec = i / fps, durationSec = 1 / fps)
            }
        }
        return looks
    }

    private fun look(before: Picture, frame: Picture): GlitchLook {
        val plain = GlitchLook(0.0, 0.0)
        if (frame.lumaAt(0.95) < 30) return plain.copy(light = 0.0)
        if (frame.lumaAt(0.95) - frame.lumaAt(0.05) < 12) return plain.copy(dark = frame.colour, bright = frame.colour)
        val torn = frame.raggedness > before.raggedness * 1.25
        frame.twoColours()?.let { (dark, bright, share) ->
            // The same parts of the picture, as near as brightness tells.
            return plain.copy(dark = dark, bright = bright, split = before.lumaAt(1 - share).roundToInt(), torn = torn)
        }
        val upright = alike(frame.rows, before.rows)
        val turned = alike(frame.rows.reversedArray(), before.rows)
        return plain.copy(
            upsideDown = turned > 0.1 && turned > upright + 0.15, torn = torn,
            light = (frame.mean / max(1.0, before.mean)).coerceIn(0.05, 1.5),
        )
    }

    private fun alike(a: DoubleArray, b: DoubleArray): Double {
        val ma = a.average()
        val mb = b.average()
        var ab = 0.0
        var aa = 1e-6
        var bb = 1e-6
        for (i in a.indices) {
            ab += (a[i] - ma) * (b[i] - mb)
            aa += (a[i] - ma) * (a[i] - ma)
            bb += (b[i] - mb) * (b[i] - mb)
        }
        return ab / sqrt(aa * bb)
    }

    /** One frame, without what [mask] covers. */
    private class Picture(private val frame: RgbFrame, private val mask: BooleanArray) {
        private val w = frame.width
        private val open = mask.indices.filter { !mask[it] }.ifEmpty { mask.indices.toList() }
        private fun channel(i: Int, c: Int) = frame.data[i * 3 + c].toInt() and 0xFF
        private val luma = DoubleArray(mask.size) { 0.299 * channel(it, 0) + 0.587 * channel(it, 1) + 0.114 * channel(it, 2) }
        private val sorted = open.sortedBy { luma[it] }

        val mean = open.sumOf { luma[it] } / open.size
        private val spread = open.sumOf { abs(luma[it] - mean) } / open.size

        val colour: Rgb get() = rgb(colour(open))

        /** The average brightness of each row. */
        val rows = DoubleArray(frame.height) { y ->
            (0 until w).map { y * w + it }.filter { !mask[it] }.let { row -> if (row.isEmpty()) mean else row.sumOf { luma[it] } / row.size }
        }

        /** How much more changes from row to row than along them. Strips pushed sideways do that. */
        val raggedness: Double = run {
            var down = 0.0
            var along = 0.0
            for (i in open) {
                if (i + w < mask.size && !mask[i + w]) down += abs(luma[i + w] - luma[i])
                if ((i + 1) % w != 0 && !mask[i + 1]) along += abs(luma[i + 1] - luma[i])
            }
            down / (along + 0.3 * open.size)
        }

        fun lumaAt(part: Double): Double = luma[sorted[(part * (sorted.size - 1)).roundToInt().coerceIn(0, sorted.lastIndex)]]

        /** How far apart two frames are, by the contrast there is. */
        fun change(next: Picture): Double =
            open.sumOf { abs(luma[it] - next.luma[it]) } / open.size / ((spread + next.spread) / 2 + 4)

        private fun colour(of: List<Int>) = DoubleArray(3) { c -> of.sumOf { channel(it, c) }.toDouble() / of.size }

        private fun rgb(c: DoubleArray) = Rgb(c[0].roundToInt(), c[1].roundToInt(), c[2].roundToInt())

        /** The two colours nearly everything is one of or in between, if there are, and how much is the brighter one. */
        fun twoColours(): Triple<Rgb, Rgb, Double>? {
            fun distance(i: Int, to: DoubleArray): Double = (0..2).sumOf { c -> (channel(i, c) - to[c]).let { it * it } }
            var dark = colour(sorted.take(max(1, sorted.size / 20)))
            var bright = colour(sorted.takeLast(max(1, sorted.size / 20)))
            var isBright = emptyList<Int>()
            repeat(8) {
                val (near, far) = open.partition { distance(it, bright) < distance(it, dark) }
                isBright = near
                if (near.isNotEmpty()) bright = colour(near)
                if (far.isNotEmpty()) dark = colour(far)
            }
            val along = DoubleArray(3) { bright[it] - dark[it] }
            val length = along.sumOf { it * it }.coerceAtLeast(1.0)
            val fitting = open.count { i ->
                val t = ((0..2).sumOf { (channel(i, it) - dark[it]) * along[it] } / length).coerceIn(-0.3, 1.3)
                distance(i, DoubleArray(3) { dark[it] + t * along[it] }) < 22 * 22
            }
            // Any faded picture is about grey to grey. A stronger colour than that was put there.
            val strength = listOf(dark, bright).maxOf { it.max() - it.min() }
            if (fitting < open.size * 0.8 || strength < 55) return null
            return Triple(rgb(dark), rgb(bright), isBright.size.toDouble() / open.size)
        }
    }
}
