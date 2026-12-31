package com.anydown.downloader.service

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.service.RecreatorBus.ItemStatus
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

    private val plan = EditPlan(
        refPath = "/r", refWidth = 1, refHeight = 1, refFps = 30.0, refDurationSec = 1.0, refHasAudio = false,
        refAudioCodec = "", refActiveBox = ActiveBox(0, 0, 1, 1), textMaskRatio = 0.0,
        sources = emptyList(), render = RenderConfig(), shots = listOf(ShotPlan(0, 0.0, 1.0, "og_0", 0.0, 1.0)),
    )

    @Test
    fun `matched shots survive a render that fails`() {
        RecreatorBus.reset("job")
        RecreatorBus.planReady(plan, "project", "Name", jobId = "job")
        RecreatorBus.fail("no space", jobId = "job")
        assertEquals(plan, RecreatorBus.state.value.plan)
        assertEquals("project", RecreatorBus.state.value.projectId)
    }

    @Test
    fun `opening a project can't replace a running job`() {
        RecreatorBus.reset("job")
        assertEquals(false, RecreatorBus.open("p", "n", plan, null, null, false))
        assertEquals("job", RecreatorBus.state.value.activeJobId)
        RecreatorBus.review("job")
        assertEquals(true, RecreatorBus.open("p", "n", plan, "/out.mp4", null, true))
        assertEquals(false, RecreatorBus.state.value.hasUnrenderedChanges)
        RecreatorBus.updatePlan(plan.copy(textMaskRatio = 0.5))
        assertEquals(true, RecreatorBus.state.value.hasUnrenderedChanges)
        RecreatorBus.close("p")
        assertEquals(RecreatorBus.Status.IDLE, RecreatorBus.state.value.status)
    }

    private fun startBatch() = RecreatorBus.startBatch(
        "run", listOf("a", "b", "c").map { RecreatorBus.BatchItem(it, it, "content://$it") }, "Preparing…",
    )

    private fun item(id: String) = RecreatorBus.batch.value.first { it.id == id }

    @Test
    fun `stopping a batch keeps what's finished and says what can be done with the rest`() {
        startBatch()
        RecreatorBus.updateItem("run", "a") { it.copy(status = ItemStatus.DONE, isMatched = true, outputPath = "/a.mp4") }
        RecreatorBus.updateItem("run", "b") { it.copy(status = ItemStatus.RUNNING, isMatched = true) }
        RecreatorBus.cancelled()
        assertEquals("1 ready · 2 stopped", RecreatorBus.summary(RecreatorBus.batch.value))
        assertEquals(listOf("b"), RecreatorBus.batch.value.filter { it.canRender }.map { it.id })
        assertEquals(listOf("c"), RecreatorBus.batch.value.filter { it.needsRetry }.map { it.id })

        // What the stopped run was still doing when it was stopped.
        RecreatorBus.updateItem("run", "b") { it.copy(status = ItemStatus.FAILED) }
        RecreatorBus.batchFinished("run")
        assertEquals(ItemStatus.STOPPED, item("b").status)
        assertEquals(RecreatorBus.Status.CANCELLED, RecreatorBus.state.value.status)
    }

    @Test
    fun `a batch video with shots missing can be rendered once they're fixed`() {
        startBatch()
        RecreatorBus.updateItem("run", "a") { it.copy(status = ItemStatus.REVIEW, isMatched = true, missing = 1) }
        RecreatorBus.batchFinished("run")
        assertEquals(RecreatorBus.Status.IDLE, RecreatorBus.state.value.status)
        assertEquals(false, item("a").canRender)

        RecreatorBus.open("a", "a", plan, null, null, false)
        RecreatorBus.updatePlan(plan)
        assertEquals(true, item("a").canRender)

        RecreatorBus.startBatchRender("render", listOf("a"), "Rendering…")
        assertEquals(ItemStatus.WAITING, item("a").status)
    }

    @Test
    fun `rendering, deleting and starting over all show in the batch`() {
        startBatch()
        RecreatorBus.updateItem("run", "a") { it.copy(status = ItemStatus.REVIEW, isMatched = true) }
        RecreatorBus.batchFinished("run")
        RecreatorBus.open("a", "a", plan, null, null, false)
        RecreatorBus.resetForRerender("one")
        RecreatorBus.complete(plan, "/a.mp4", "/grid.png", 1.0, 1.0, jobId = "one")
        assertEquals(ItemStatus.DONE to "/a.mp4", item("a").let { it.status to it.outputPath })

        RecreatorBus.close("b")
        assertEquals(listOf("a", "c"), RecreatorBus.batch.value.map { it.id })
        RecreatorBus.reset("single")
        assertEquals(emptyList<RecreatorBus.BatchItem>(), RecreatorBus.batch.value)
    }

    @Test
    fun `trying the failed ones of a batch again keeps the rest in the list`() {
        fun item(id: String) = RecreatorBus.BatchItem(id, "Video $id", "content://$id")
        RecreatorBus.startBatch("run", listOf(item("1"), item("2"), item("3")), "…")
        RecreatorBus.updateItem("run", "1") { it.copy(status = RecreatorBus.ItemStatus.DONE, outputPath = "/1.mp4") }
        RecreatorBus.updateItem("run", "2") { it.copy(status = RecreatorBus.ItemStatus.FAILED) }
        RecreatorBus.updateItem("run", "3") { it.copy(status = RecreatorBus.ItemStatus.REVIEW, isMatched = true) }
        RecreatorBus.startBatch("again", listOf(item("4")), "…", insteadOf = listOf("2"))
        assertEquals(listOf("1", "4", "3"), RecreatorBus.batch.value.map { it.id })
        assertEquals(
            listOf(RecreatorBus.ItemStatus.DONE, RecreatorBus.ItemStatus.WAITING, RecreatorBus.ItemStatus.REVIEW),
            RecreatorBus.batch.value.map { it.status },
        )
    }
}
