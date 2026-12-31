package com.anydown.downloader.data

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs [work], which blocks and so never notices that its coroutine was cancelled.
 * When that happens [stop] is called, and again until [work] has ended: the first
 * time may come before there's anything to stop.
 */
@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
internal suspend fun <T> stoppable(stop: () -> Unit, work: () -> T): T = coroutineScope {
    val ended = AtomicBoolean(false)
    // Atomic, or cancelling before it has started would mean it never does.
    val watcher = launch(Dispatchers.IO, CoroutineStart.ATOMIC) {
        try {
            awaitCancellation()
        } finally {
            while (!ended.get()) {
                stop()
                Thread.sleep(100)
            }
        }
    }
    try {
        work()
    } catch (e: Exception) {
        // Being stopped looks like any other failure.
        ensureActive()
        throw e
    } finally {
        ended.set(true)
        watcher.cancel()
    }
}
