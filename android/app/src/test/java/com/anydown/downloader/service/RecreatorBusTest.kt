package com.anydown.downloader.service

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class RecreatorBusTest {

    @Test
    fun `resetForRerender preserves plan and preview paths while marking running`() {
        val samplePlan = EditPlan(
            refPath = "/tmp/ref.mp4",
            refWidth = 718,
            refHeight = 1280,
            refFps = 30.0,
            refDurationSec = 7.1,
            refHasAudio = true,
            refAudioCodec = "aac",
            refActiveBox = ActiveBox(0, 256, 718, 770),
            textMaskRatio = 0.02,
            sources = listOf(SourceMeta("og_0", "og.mp4", "/tmp/og.mp4", 720, 720, 30.0, 6.4, true)),
            render = RenderConfig(size = 1080, fps = 30.0),
            shots = listOf(ShotPlan(0, 0.0, 2.7, "og_0", 0.0, 2.7)),
        )
        RecreatorBus.complete(
            plan = samplePlan,
            outputPath = "/tmp/out.mp4",
            verifyGridPath = "/tmp/grid.png",
            durationSec = 7.1,
            refDurationSec = 7.1,
        )
        RecreatorBus.fail("transient error")
        RecreatorBus.resetForRerender("rerender-1")

        val snap = RecreatorBus.state.value
        assertEquals(RecreatorBus.Status.RUNNING, snap.status)
        assertEquals("rerender-1", snap.activeJobId)
        assertNull(snap.error)
        assertNotNull("resetForRerender must preserve plan for ACTION_RERENDER", snap.plan)
        assertEquals("/tmp/grid.png", snap.verifyGridPath)
        assertEquals("/tmp/out.mp4", snap.outputPath)
    }

    @Test
    fun `a replaced job cannot report onto the one that replaced it`() {
        RecreatorBus.reset("old")
        RecreatorBus.cancelled()
        RecreatorBus.reset("new")

        RecreatorBus.progress(90f, "late", "late", jobId = "old")
        RecreatorBus.fail("ffmpeg exited with code 137", jobId = "old")

        val snap = RecreatorBus.state.value
        assertEquals(RecreatorBus.Status.RUNNING, snap.status)
        assertEquals("new", snap.activeJobId)
        assertEquals(1f, snap.percent)
        assertNull(snap.error)

        RecreatorBus.fail("real failure", jobId = "new")
        assertEquals(RecreatorBus.Status.FAILED, RecreatorBus.state.value.status)
    }
}
