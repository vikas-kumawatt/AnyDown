package com.anydown.downloader.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class StoppableTest {

    @Test
    fun `work that is left alone is never stopped`() = runBlocking {
        val stops = AtomicInteger()
        assertEquals(5, stoppable({ stops.incrementAndGet() }) { 5 })
        assertEquals(0, stops.get())
    }

    @Test
    fun `cancelling stops the work, also when it can't be stopped yet`() = runBlocking {
        val stops = AtomicInteger()
        val stopped = CountDownLatch(1)
        val started = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            // Like a process that isn't known about until a little later.
            stoppable({ if (stops.incrementAndGet() == 3) stopped.countDown() }) {
                started.countDown()
                assertTrue(stopped.await(20, TimeUnit.SECONDS))
                throw IllegalStateException("killed")
            }
        }
        started.await()
        withTimeout(10_000) { job.cancelAndJoin() }
        assertEquals(3, stops.get())
    }

    @Test
    fun `a failure is passed on as it is`() = runBlocking {
        val error = runCatching { stoppable<Unit>({}) { throw java.io.IOException("no") } }.exceptionOrNull()
        assertTrue("$error", error is java.io.IOException && error !is CancellationException)
    }
}
