package com.anydown.downloader.service

import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.service.DownloadBus.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DownloadBusTest {

    private val option = FormatPlanner.Option(
        id = "best", label = "Best available", ext = "mp4", sizeBytes = null,
        kind = FormatPlanner.Kind.BEST, selector = "b", mergeContainer = null,
    )

    private fun put(status: Status, request: DownloadBus.Request? = null) = DownloadBus.put(
        DownloadBus.Job(id = "j", title = "t", label = "l", status = status, request = request)
    )

    @Before
    fun clear() = DownloadBus.remove("j")

    @Test
    fun `a job stopped while queued cannot be started`() {
        put(Status.QUEUED)
        assertTrue(DownloadBus.updateIfActive("j") { it.copy(status = Status.CANCELLED) })

        // What the service does when the job's turn comes.
        assertFalse(DownloadBus.updateIfActive("j") { it.copy(status = Status.RUNNING) })
        assertEquals(Status.CANCELLED, DownloadBus.get("j")?.status)
    }

    @Test
    fun `late progress and completion do not revive a stopped job`() {
        put(Status.RUNNING)
        DownloadBus.updateIfActive("j") { it.copy(status = Status.CANCELLED) }

        assertFalse(DownloadBus.updateIfActive("j") { it.copy(percent = 80f) })
        assertFalse(DownloadBus.updateIfActive("j") { it.copy(status = Status.DONE) })
        assertEquals(Status.CANCELLED, DownloadBus.get("j")?.status)
        assertEquals(0f, DownloadBus.get("j")?.percent)
    }

    @Test
    fun `a job cleared from the list counts as inactive`() {
        put(Status.CANCELLED)
        DownloadBus.clearFinished()

        assertNull(DownloadBus.get("j"))
        assertFalse(DownloadBus.isActive("j"))
        assertFalse(DownloadBus.updateIfActive("j") { it.copy(status = Status.FAILED) })
    }

    @Test
    fun `only failed or stopped downloads offer retry`() {
        val request = DownloadBus.Request("https://example.com/v", "t", option)
        for (status in Status.entries) {
            put(status, request)
            assertEquals(
                status.name,
                status == Status.FAILED || status == Status.CANCELLED,
                DownloadBus.get("j")?.canRetry,
            )
        }
        put(Status.FAILED, request = null)
        assertEquals(false, DownloadBus.get("j")?.canRetry)
    }
}
