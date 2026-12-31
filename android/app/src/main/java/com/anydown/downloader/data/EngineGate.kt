package com.anydown.downloader.data

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Keeps yt-dlp from being replaced while it's running.
 *
 * An update deletes its file and copies the new one in. A download starting right
 * then finds no yt-dlp or half of one, and one already going can lose parts it
 * hasn't loaded yet.
 *
 * Whoever wants to use it waits for an update, but an update never waits: a long
 * download would hold it up, and it in turn everything that came after.
 */
class EngineGate(private val maxWaitMs: Long = 90_000, private val checkEveryMs: Long = 250) {

    class InUse : Exception("yt-dlp is in use")

    private val lock = ReentrantReadWriteLock()

    /** [onWait] is called now and then while waiting, and can throw to give up. */
    fun <T> use(onWait: () -> Unit = {}, block: () -> T): T {
        var waited = 0L
        while (!lock.readLock().tryLock(checkEveryMs, TimeUnit.MILLISECONDS)) {
            onWait()
            waited += checkEveryMs
            if (waited >= maxWaitMs) throw InUse()
        }
        try {
            return block()
        } finally {
            lock.readLock().unlock()
        }
    }

    /** Throws [InUse] rather than wait. */
    fun <T> replace(block: () -> T): T {
        if (!lock.writeLock().tryLock()) throw InUse()
        try {
            return block()
        } finally {
            lock.writeLock().unlock()
        }
    }
}
