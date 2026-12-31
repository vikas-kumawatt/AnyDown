package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecreatorSamplingTest {

    @Test
    fun `short videos keep the full rate`() {
        assertEquals(6.0, RecreatorSampling.evenFps(30.0, maxFrames = 360, maxFps = 6.0), 1e-9)
    }

    @Test
    fun `the frame limit is reached at the end of a long video, not partway in`() {
        for ((duration, frames) in listOf(180.0 to 360, 1_000.0 to 320, 7_200.0 to 900)) {
            val fps = RecreatorSampling.evenFps(duration, frames, maxFps = 6.0)
            val times = RecreatorSampling.frameTimes(frames, fps, startSec = 0.0, durationSec = duration)
            assertEquals(0.0, times.first(), 1e-9)
            assertTrue("$duration s: last frame at ${times.last()}", times.last() > duration * 0.99)
            assertTrue(times.last() <= duration)
        }
    }

    @Test
    fun `frame budget follows memory within its limits`() {
        val mb = 1024L * 1024
        assertEquals(900, RecreatorSampling.frameBudget(144, 60, 32 * mb, min = 120, max = 900))
        assertEquals(655, RecreatorSampling.frameBudget(160, 160, 48 * mb, min = 360, max = 900))
        assertEquals(360, RecreatorSampling.frameBudget(160, 480, 48 * mb, min = 360, max = 900))
    }

    @Test
    fun `changing speed takes enough of the original to fill the shot`() {
        val shot = ShotPlan(0, refStartSec = 0.0, refEndSec = 3.0, sourceId = "og", ogStartSec = 10.0, ogEndSec = 13.0)
        val fast = shot.retimed(speed = 2.0)
        assertEquals(10.0, fast.ogStartSec, 1e-9)
        assertEquals(16.0, fast.ogEndSec, 1e-9)
        assertEquals(2.0, fast.speed, 1e-9)
        assertEquals(11.5, shot.retimed(speed = 0.5).ogEndSec, 1e-9)
        assertEquals(0.0, shot.retimed(startSec = -0.5).ogStartSec, 1e-9)
    }

    @Test
    fun `frames picked for a long shot reach its end`() {
        // 20 seconds of a film kept at 15 a second, of which 10.5 would do.
        val picks = RecreatorSampling.picks(300..600, 15.0, 10.5, 220)
        assertEquals(300, picks.first())
        assertTrue("${picks.last()}", picks.last() >= 599 && picks.size <= 220)
        // Every frame, when that's what is asked for.
        assertEquals((300..519).toList(), RecreatorSampling.picks(300..600, 15.0, 30.0, 220))
        assertEquals(listOf(0, 3, 6, 9), RecreatorSampling.picks(0..10, 30.0, 10.0, 220))
    }
}
