package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.FreezeSegment
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExactCutsTest {

    private val sources = listOf(
        SourceMeta("v", "v", "v", 640, 360, 30.0, 60.0, true),
        SourceMeta("p", "p", "p", 640, 360, 30.0, 0.0, false, isImage = true),
    )

    private fun shot(id: Int, from: Double, to: Double, at: Double, source: String = "v", speed: Double = 1.0) =
        ShotPlan(id, from, to, source, at, at + (to - from) * speed, speed = speed)

    private fun moved(before: ShotPlan, after: ShotPlan) = ExactCuts.move(listOf(before, after), sources, mapOf(1 to 1.8))

    @Test
    fun `the cut is the one jump that stands out`() {
        assertEquals(2, ExactCuts.find(listOf(0.05, 0.1, 0.9, 0.1), 0.32))
        assertNull("nothing", ExactCuts.find(listOf(0.05, 0.2, 0.1), 0.32))
        assertNull("two cuts", ExactCuts.find(listOf(0.9, 0.1, 0.8), 0.32))
        assertNull(ExactCuts.find(emptyList(), 0.32))
    }

    @Test
    fun `what a shot shows at any moment stays the same`() {
        val (a, b) = moved(shot(0, 0.0, 2.0, 10.0, speed = 2.0), shot(1, 2.0, 5.0, 30.0, speed = 1.5))
        assertEquals(1.8, a.refEndSec, 1e-9)
        assertEquals(1.8, b.refStartSec, 1e-9)
        assertEquals(10.0, a.ogStartSec, 1e-9)
        assertEquals(13.6, a.ogEndSec, 1e-9)
        assertEquals(29.7, b.ogStartSec, 1e-9)
        assertEquals(34.5, b.ogEndSec, 1e-9)

        // Playing backwards, a shot starts at the end.
        val (c, d) = moved(shot(0, 0.0, 2.0, 10.0).copy(reverse = true), shot(1, 2.0, 5.0, 30.0).copy(reverse = true))
        assertEquals(10.2, c.ogStartSec, 1e-9)
        assertEquals(12.0, c.ogEndSec, 1e-9)
        assertEquals(30.0, d.ogStartSec, 1e-9)
        assertEquals(33.2, d.ogEndSec, 1e-9)
    }

    @Test
    fun `photos and held frames are shown for longer`() {
        val photo = moved(shot(0, 0.0, 2.0, 10.0), shot(1, 2.0, 5.0, 0.0, "p"))[1]
        assertEquals(0.0, photo.ogStartSec, 0.0)
        assertEquals(3.2, photo.ogEndSec, 1e-9)

        val held = shot(1, 2.0, 5.0, 30.0).copy(freezeSegments = listOf(FreezeSegment(0.0, 30.0, 0.5), FreezeSegment(2.0, 31.5, 0.3)))
        val (first, second) = moved(shot(0, 0.0, 2.0, 10.0), held)[1].freezeSegments
        assertEquals(0.7, first.durationSec, 1e-9)
        assertEquals(2.2, second.refOffsetSec, 1e-9)
    }

    @Test
    fun `a shot is never left without a length`() {
        val shots = listOf(shot(0, 1.78, 2.0, 10.0), shot(1, 2.0, 5.0, 30.0))
        assertEquals(shots, ExactCuts.move(shots, sources, mapOf(1 to 1.8)))
    }
}
