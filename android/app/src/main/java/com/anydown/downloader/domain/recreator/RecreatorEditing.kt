package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.CropSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.FreezeSegment
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hand edits to an [EditPlan], and the timing arithmetic they rely on.
 *
 * Every edit returns a new plan, or the same instance when it can't be done, so
 * undo is just keeping the old one. Free of Android imports for JVM tests.
 */
object RecreatorEditing {

    /** Shots shorter than this can't be split. */
    const val MIN_SPLIT_SEC = 0.4

    /** Two shots are neighbours in the meme if they meet within this. */
    private const val TOUCHING_SEC = 0.05

    // ------------------------------------------------------------------
    // Timing
    // ------------------------------------------------------------------

    /**
     * How many frames each shot gets.
     *
     * Rounding every shot up on its own made a 30-shot video about half a second
     * longer than its audio. Rounding the running total keeps each cut within
     * half a frame of where it belongs, however many there are.
     */
    fun frameCounts(shots: List<ShotPlan>, fps: Double): List<Int> {
        var cursor = 0.0
        var emitted = 0
        return shots.map { shot ->
            // Its real length: refDurationSec never goes below 0.04, which is more than a frame.
            cursor += shot.refEndSec - shot.refStartSec
            val count = max(1, (cursor * fps).roundToInt() - emitted)
            emitted += count
            count
        }
    }

    /** The moment of the original on screen [offsetSec] into the shot. */
    fun ogTimeAt(shot: ShotPlan, offsetSec: Double): Double {
        val offset = offsetSec.coerceIn(0.0, shot.refDurationSec)
        if (shot.freezeSegments.isEmpty()) {
            return if (shot.reverse) max(0.0, shot.ogEndSec - offset * shot.speed)
            else shot.ogStartSec + offset * shot.speed
        }
        var ref = 0.0
        var og = shot.ogStartSec
        for (freeze in shot.freezeSegments.sortedBy { it.refOffsetSec }) {
            if (offset < freeze.refOffsetSec) break
            if (offset <= freeze.refOffsetSec + freeze.durationSec) return freeze.ogSec
            ref = freeze.refOffsetSec + freeze.durationSec
            og = freeze.ogSec
        }
        return og + (offset - ref) * shot.speed
    }

    /** The stretches of the meme still in use, neighbours joined, in order. */
    fun refRanges(shots: List<ShotPlan>): List<Pair<Double, Double>> {
        val out = mutableListOf<Pair<Double, Double>>()
        for (shot in shots) {
            val last = out.lastOrNull()
            if (last != null && kotlin.math.abs(last.second - shot.refStartSec) <= TOUCHING_SEC) {
                out[out.lastIndex] = last.first to shot.refEndSec
            } else {
                out += shot.refStartSec to shot.refEndSec
            }
        }
        return out
    }

    // ------------------------------------------------------------------
    // Edits
    // ------------------------------------------------------------------

    fun update(plan: EditPlan, shotId: Int, transform: (ShotPlan) -> ShotPlan): EditPlan =
        plan.copy(shots = plan.shots.map { if (it.id == shotId) transform(it) else it })

    /** Cuts a shot in two, [atSec] into it. Rendered untouched, nothing changes. */
    fun split(plan: EditPlan, shotId: Int, atSec: Double): EditPlan {
        val index = plan.shots.indexOfFirst { it.id == shotId }
        val shot = plan.shots.getOrNull(index) ?: return plan
        val duration = shot.refDurationSec
        if (duration < MIN_SPLIT_SEC) return plan
        val at = atSec.coerceIn(MIN_SPLIT_SEC / 2, duration - MIN_SPLIT_SEC / 2)
        val cut = ogTimeAt(shot, at)

        val first = shot.copy(
            refEndSec = shot.refStartSec + at,
            ogStartSec = if (shot.reverse) cut else shot.ogStartSec,
            ogEndSec = if (shot.reverse) shot.ogEndSec else max(cut, shot.ogStartSec + 0.04),
            freezeSegments = shot.freezeSegments
                .filter { it.refOffsetSec < at }
                .map { it.copy(durationSec = min(it.durationSec, at - it.refOffsetSec)) },
            effects = shot.effects.copy(fadeOut = FadeSpec(), glitch = shot.effects.glitch.filter { it.atSec < at }),
        )
        val second = shot.copy(
            id = plan.shots.maxOf { it.id } + 1,
            refStartSec = shot.refStartSec + at,
            ogStartSec = if (shot.reverse) shot.ogStartSec else cut,
            ogEndSec = if (shot.reverse) cut else max(shot.ogEndSec, cut + 0.04),
            freezeSegments = shot.freezeSegments.mapNotNull { f ->
                val end = f.refOffsetSec + f.durationSec - at
                val start = max(0.0, f.refOffsetSec - at)
                if (end - start < 0.04) null else FreezeSegment(start, f.ogSec, end - start)
            },
            effects = shot.effects.copy(
                fadeIn = FadeSpec(),
                glitch = shot.effects.glitch.filter { it.atSec + it.durationSec > at }.map { it.copy(atSec = it.atSec - at) },
            ),
        )
        return plan.copy(
            shots = plan.shots.take(index) + first + second + plan.shots.drop(index + 1),
        )
    }

    fun canMergeWithNext(plan: EditPlan, shotId: Int): Boolean {
        val index = plan.shots.indexOfFirst { it.id == shotId }
        val shot = plan.shots.getOrNull(index) ?: return false
        val next = plan.shots.getOrNull(index + 1) ?: return false
        return kotlin.math.abs(next.refStartSec - shot.refEndSec) <= TOUCHING_SEC
    }

    /** Lets a shot run on over the next one, for a cut that isn't really there. */
    fun mergeWithNext(plan: EditPlan, shotId: Int): EditPlan {
        if (!canMergeWithNext(plan, shotId)) return plan
        val index = plan.shots.indexOfFirst { it.id == shotId }
        val shot = plan.shots[index]
        val next = plan.shots[index + 1]
        val longer = shot.copy(
            refEndSec = next.refEndSec,
            effects = shot.effects.copy(fadeOut = next.effects.fadeOut),
        )
        val merged = when {
            longer.freezeSegments.isNotEmpty() ->
                longer.copy(ogEndSec = max(longer.ogEndSec, ogTimeAt(longer, longer.refDurationSec)))
            longer.reverse ->
                longer.copy(ogStartSec = max(0.0, longer.ogEndSec - longer.refDurationSec * longer.speed))
            else -> longer.retimed()
        }
        return plan.copy(shots = plan.shots.take(index) + merged + plan.shots.drop(index + 2))
    }

    fun delete(plan: EditPlan, shotId: Int): EditPlan =
        if (plan.shots.size <= 1) plan
        else plan.copy(shots = plan.shots.filterNot { it.id == shotId })

    /**
     * Takes the shot from another source. Where it sat in the old one means
     * nothing in the new one, so timing and framing start over.
     */
    fun withSource(shot: ShotPlan, source: SourceMeta): ShotPlan {
        if (shot.sourceId == source.id) return shot
        val reset = shot.copy(
            sourceId = source.id,
            speed = 1.0,
            reverse = false,
            freezeSegments = emptyList(),
            crop = CropSpec(),
            matchMethod = "manual",
        )
        return withStart(reset, if (source.isImage) 0.0 else shot.ogStartSec, source)
    }

    /** Moves the shot to start at [startSec] of its source, within its length. */
    fun withStart(shot: ShotPlan, startSec: Double, source: SourceMeta): ShotPlan {
        val latest = if (source.isImage) 0.0 else max(0.0, source.durationSec - 0.1)
        // Freezes are pinned to moments of the original, so they move along.
        val start = startSec.coerceIn(0.0, latest)
        val shift = start - shot.ogStartSec
        val moved = shot.freezeSegments.map { it.copy(ogSec = (it.ogSec + shift).coerceIn(0.0, latest)) }
        return shot.retimed(startSec = start).copy(
            freezeSegments = moved,
            // Someone has now said where it's from.
            matchMethod = if (shot.isBlank) "manual" else shot.matchMethod,
        )
    }

    /** How much of the source's width and height is visible, each 0 to 1. */
    fun visibleFraction(shot: ShotPlan, source: SourceMeta, render: RenderConfig): Pair<Double, Double> {
        val width = (source.activeBox?.w ?: source.width).toDouble()
        val height = (source.activeBox?.h ?: source.height).toDouble()
        val target = render.outWidth.toDouble() / render.outHeight
        val zoom = max(1.0, shot.crop.zoom)
        val x = min(1.0, height * target / width) / zoom
        val y = min(1.0, width / target / height) / zoom
        return x to y
    }

    /**
     * Moves the visible area by a fraction of the frame, as seen on screen.
     *
     * Stops at the edge. Going past it would show nothing, then need as many
     * taps the other way before anything moved again.
     */
    fun nudged(shot: ShotPlan, source: SourceMeta, render: RenderConfig, dx: Double, dy: Double): ShotPlan {
        val (seenX, seenY) = visibleFraction(shot, source, render)
        fun move(center: Double, by: Double, seen: Double): Double {
            val margin = min(0.5, seen / 2)
            return (center.coerceIn(margin, 1 - margin) + by).coerceIn(margin, 1 - margin)
        }
        return shot.copy(
            crop = shot.crop.copy(
                centerXNorm = move(shot.crop.centerXNorm, if (shot.flip) -dx else dx, seenX),
                centerYNorm = move(shot.crop.centerYNorm, dy, seenY),
            )
        )
    }
}
