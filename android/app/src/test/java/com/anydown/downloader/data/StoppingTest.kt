package com.anydown.downloader.data

import com.anydown.downloader.domain.Errors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** With real programs and a real server, as it's their behaviour that matters. */
class StoppingTest {

    private fun waitFor(what: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!what()) {
            assertTrue("took too long", System.nanoTime() < end)
            Thread.sleep(20)
        }
    }

    /** Something to know a program by, that `sleep` takes for a number: an hour and a bit. */
    private fun mark() = "3600.${System.nanoTime()}"

    @Test
    fun `a program started by one we started is found by the folder it works in`() {
        val mark = mark()
        // The outer one's command line has it as well, as yt-dlp's does.
        ProcessBuilder("sh", "-c", "sleep $mark; :").start()
        waitFor { Processes.naming(mark).size == 2 }
        assertEquals(emptyList<Int>(), Processes.naming(mark()))
        Processes.naming(mark).forEach { ProcessBuilder("kill", "-9", "$it").start().waitFor() }
        waitFor { Processes.naming(mark).isEmpty() }
    }

    @Test
    fun `a job cancelled just as ffmpeg starts doesn't leave it running`() = runBlocking {
        val mark = mark()
        var used = false
        val job = launch(Dispatchers.IO) {
            // Too early for FfmpegRunner.cancel to know of any process.
            cancel()
            FfmpegRunner.running("early", ProcessBuilder("sleep", mark)) { used = true }
        }
        withTimeout(10_000) { job.join() }
        assertFalse(used)
        waitFor { Processes.naming(mark).isEmpty() }
    }

    @Test
    fun `one that fails partway is ended too`() = runBlocking {
        val mark = mark()
        runCatching { FfmpegRunner.running("fails", ProcessBuilder("sleep", mark)) { error("no more room") } }
        waitFor { Processes.naming(mark).isEmpty() }
    }

    @Test
    fun `a request nobody answers is broken off`() = runBlocking {
        val asked = CountDownLatch(1)
        val end = CountDownLatch(1)
        TinyServer { asked.countDown(); end.await(30, TimeUnit.SECONDS); null }.use { server ->
            val requests = Http.Requests()
            val job = launch(Dispatchers.IO) {
                stoppable(requests::stop) { requests.during { Http.getText("${server.address}/secret?token=1") } }
            }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            // The request itself would wait 15 seconds.
            withTimeout(5_000) { job.cancelAndJoin() }
            end.countDown()
        }
    }

    @Test
    fun `the log says which site, and not which page`() {
        TinyServer { TinyServer.Reply(404) }.use { server ->
            val e = runCatching { Http.getText("${server.address}/watch?v=secret") }.exceptionOrNull()!!
            assertEquals("HTTP 404 from 127.0.0.1:${server.port}/…", e.message)
            val wrapped = YtDlpSource.SourceException(
                Errors.Classified(Errors.Code.FAILED, "It failed"), Exception("ERROR: https://user:pw@a.b/c?d and https://e.f no"),
            )
            assertEquals("SourceException: It failed < Exception: ERROR: a.b/… and e.f no", wrapped.forLog())
        }
    }
}
