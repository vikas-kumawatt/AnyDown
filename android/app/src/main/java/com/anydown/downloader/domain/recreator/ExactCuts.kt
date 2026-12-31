package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import kotlin.math.abs
import kotlin.math.max

/**
 * Puts cuts on the frame they're on.
 *
 * A long reference is looked at a few times a second, and a cut is then only seen
 * on the first frame looked at after it. That made it up to a quarter of a second late.
 */
internal object ExactCuts {

    /** Two shots that follow on from each other, and aren't both blank or part of a glitch. */
    fun isCut(before: ShotPlan, after: ShotPlan): Boolean =
        abs(before.refEndSec - after.refStartSec) < 1e-3 && !before.isGlitch && !after.isGlitch && !(before.isBlank && after.isBlank)

    private val ShotPlan.isGlitch get() = matchMethod == ShotPlan.GLITCH

    /**
     * Which of [changes], from one frame to the next, is the cut. Null when none stands
     * out: it may be a scene fading into another, or several cuts close together.
     */
    fun find(changes: List<Double>, least: Double): Int? {
        val most = changes.indices.maxByOrNull { changes[it] } ?: return null
        val next = changes.filterIndexed { i, _ -> i != most }.maxOrNull() ?: 0.0
        return most.takeIf { changes[it] >= least && changes[it] >= 2 * next }
    }

    /** [shots] with the start of each of [starts] moved there. What each shows at any moment stays the same. */
    fun move(shots: List<ShotPlan>, sources: List<SourceMeta>, starts: Map<Int, Double>): List<ShotPlan> {
        val images = sources.filter { it.isImage }.map { it.id }.toSet()
        val out = shots.toMutableList()
        for ((i, start) in starts.toSortedMap()) {
            val before = out[i - 1]
            val after = out[i]
            val by = start - after.refStartSec
            // Never to where a shot has next to nothing left.
            if (start - before.refStartSec < MIN_SEC || after.refEndSec - start < MIN_SEC) continue
            out[i - 1] = before.endingLater(by, before.sourceId in images)
            out[i] = after.startingLater(by, after.sourceId in images)
        }
        return out
    }

    private const val MIN_SEC = 0.06

    private fun ShotPlan.endingLater(by: Double, isImage: Boolean): ShotPlan {
        val moved = copy(refEndSec = refEndSec + by)
        return when {
            isImage || isBlank -> moved.copy(ogEndSec = ogEndSec + by)
            reverse -> moved.copy(ogStartSec = max(0.0, ogStartSec - by * speed))
            else -> moved.copy(ogEndSec = ogEndSec + by * speed)
        }
    }

    private fun ShotPlan.startingLater(by: Double, isImage: Boolean): ShotPlan {
        val moved = copy(refStartSec = refStartSec + by)
        val first = freezeSegments.minByOrNull { it.refOffsetSec }
        return when {
            isImage || isBlank -> moved.copy(ogEndSec = ogEndSec - by)
            // Held from the start, so held for that much longer or shorter.
            first != null && first.refOffsetSec < 0.03 && first.durationSec - by > MIN_SEC -> moved.copy(
                freezeSegments = freezeSegments.map {
                    if (it === first) it.copy(durationSec = it.durationSec - by) else it.copy(refOffsetSec = it.refOffsetSec - by)
                },
            )
            reverse -> moved.copy(ogEndSec = ogEndSec - by * speed)
            else -> moved.copy(
                ogStartSec = max(0.0, ogStartSec + by * speed),
                freezeSegments = freezeSegments.map { it.copy(refOffsetSec = max(0.0, it.refOffsetSec - by)) },
            )
        }
    }
}
