package com.anydown.downloader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EngineGateTest {

    /** Holds the gate in another thread while [then] runs. */
    private fun whileHeld(hold: (block: () -> Unit) -> Unit, then: () -> Unit) {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val other = Thread { hold { held.countDown(); release.await(10, TimeUnit.SECONDS) } }.apply { start() }
        assertTrue(held.await(10, TimeUnit.SECONDS))
        try {
            then()
        } finally {
            release.countDown()
            other.join(10_000)
        }
    }

    @Test
    fun `an update doesn't happen during a download, nor hold up the next one`() {
        val gate = EngineGate(maxWaitMs = 200, checkEveryMs = 10)
        whileHeld({ gate.use(block = it) }) {
            assertThrows(EngineGate.InUse::class.java) { gate.replace { } }
            assertEquals("second download", gate.use { "second download" })
        }
        assertEquals("updated", gate.replace { "updated" })
    }

    @Test
    fun `a link waits for an update, but not forever and not once stopped`() {
        val gate = EngineGate(maxWaitMs = 200, checkEveryMs = 10)
        whileHeld({ gate.replace(it) }) {
            assertThrows(EngineGate.InUse::class.java) { gate.use { } }
            assertThrows(CancellationException::class.java) { gate.use(onWait = { throw CancellationException() }) { } }
        }
        assertEquals(1, gate.use { 1 })
    }

    @Test
    fun `the two never overlap`() {
        val gate = EngineGate(checkEveryMs = 1)
        val using = AtomicInteger()
        val replacing = AtomicInteger()
        val clashes = AtomicInteger()
        val updates = AtomicInteger()
        val pool = Executors.newFixedThreadPool(6)
        repeat(6) { n ->
            pool.execute {
                repeat(300) {
                    if (n < 4) gate.use {
                        using.incrementAndGet()
                        if (replacing.get() != 0) clashes.incrementAndGet()
                        Thread.yield()
                        using.decrementAndGet()
                    }.also { Thread.sleep(1) } else runCatching {
                        gate.replace {
                            replacing.incrementAndGet()
                            if (using.get() != 0 || replacing.get() != 1) clashes.incrementAndGet()
                            updates.incrementAndGet()
                            replacing.decrementAndGet()
                        }
                    }.also { Thread.sleep(1) }
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(0, clashes.get())
        assertTrue(updates.get() > 0)
    }
}
