package com.anydown.downloader.service

import com.anydown.downloader.data.DriveSession
import com.anydown.downloader.data.DriveTarget
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.QualityPref
import com.anydown.downloader.service.DownloadBus.DriveState
import com.anydown.downloader.service.DownloadBus.Job
import com.anydown.downloader.service.DownloadBus.Request
import com.anydown.downloader.service.DownloadBus.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobJsonTest {

    private val option = FormatPlanner.Option(
        id = "mp3", label = "MP3", ext = "mp3", sizeBytes = null, kind = FormatPlanner.Kind.AUDIO,
        selector = "ba/b", mergeContainer = null, directUrl = "https://x/y?a=1", headerBlob = "Referer: z", audioFormat = "mp3",
    )
    private val request = Request(
        "https://a/b", "मेरा \"video\"", option, item = 2, subtitles = "en",
        drive = DriveTarget("a@example.com", "Clips", deleteLocal = true),
    )

    private fun job(id: String, status: Status, file: String? = null) =
        Job(id, "Title", "720p", status, filePath = file, request = request, message = "m")

    @Test
    fun `finished jobs come back as they were, ready to retry`() {
        val failed = job("1", Status.FAILED)
        val done = job("2", Status.DONE, "/a.mp4").copy(percent = 100f, driveState = DriveState.UPLOADED)
        val halfUploaded = job("4", Status.DONE, "/b.mp4").copy(
            percent = 100f, driveState = DriveState.FAILED, driveSession = DriveSession("https://up", 9L, null, "Clips"),
        )
        val byQuality = job("3", Status.CANCELLED).copy(
            request = Request("https://a", "t", option = null, quality = QualityPref.P720),
        )
        val read = JobJson.read(JobJson.write(listOf(failed, done, halfUploaded, byQuality))) { true }
        // One that's done has no more need of its link.
        assertEquals(listOf(failed, done.copy(request = null), halfUploaded.copy(request = null), byQuality), read)
        assertTrue(read[0].canRetry)
    }

    @Test
    fun `jobs cut off by the app closing can be continued`() {
        val text = JobJson.write(listOf(job("1", Status.RUNNING), job("2", Status.QUEUED), job("3", Status.RUNNING, "/a.mp4")))
        val read = JobJson.read(text) { true }
        assertEquals(listOf(Status.FAILED, Status.FAILED, Status.DONE), read.map { it.status })
        assertTrue(read[0].canRetry)
        // The file had arrived; only its upload was lost.
        assertEquals(DriveState.FAILED, read[2].driveState)
    }

    @Test
    fun `a deleted file isn't offered to open`() {
        assertNull(JobJson.read(JobJson.write(listOf(job("1", Status.DONE, "/gone")))) { false }.single().filePath)
    }

    @Test
    fun `one damaged entry doesn't cost the others`() {
        val good = JobJson.write(listOf(job("1", Status.FAILED))).removeSurrounding("[", "]")
        assertEquals(1, JobJson.read("""[{"id":"x"},$good,7]""") { true }.size)
    }

    @Test
    fun `the list is kept to a sensible length, newest first to stay`() {
        val many = (1..300).map { job("$it", Status.FAILED) }
        val read = JobJson.read(JobJson.write(many)) { true }
        assertEquals(JobJson.MAX_JOBS, read.size)
        assertEquals("300", read.last().id)
    }

    @Test
    fun `a retry finds what the first attempt left, and nothing else does`() {
        assertEquals(request.resumeKey, request.copy(refresh = true, title = "new", subtitles = null).resumeKey)
        assertTrue(request.resumeKey.matches(Regex("[0-9a-f]{24}")))
        assertNotEquals(request.resumeKey, request.copy(item = 1).resumeKey)
        assertNotEquals(request.resumeKey, request.copy(option = option.copy(id = "best")).resumeKey)
    }
}
