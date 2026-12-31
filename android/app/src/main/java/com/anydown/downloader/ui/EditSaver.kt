package com.anydown.downloader.ui

import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Saves edits a moment after they're made, so a run of taps becomes one write.
 *
 * [changed] is for collectLatest: a newer edit cancels the pause of the one
 * before. [flush] saves what's still waiting, and has to be called before anything
 * reads the project back or puts another in its place.
 */
internal class EditSaver(
    private val pauseMs: Long,
    private val io: CoroutineContext = Dispatchers.IO,
    private val onResult: (failure: Exception?) -> Unit,
    private val save: (projectId: String, plan: EditPlan) -> Unit,
) {
    private val saving = Mutex()
    @Volatile private var waiting: Pair<String, EditPlan>? = null

    suspend fun changed(projectId: String?, plan: EditPlan?) {
        if (waiting?.first != projectId) flush()
        if (projectId == null || plan == null) return
        waiting = projectId to plan
        delay(pauseMs)
        flush()
    }

    /** Returns once nothing is being written any more. A failed save is kept, to be tried again. */
    suspend fun flush() = withContext(NonCancellable + io) {
        saving.withLock {
            val next = waiting ?: return@withLock
            val failure = try {
                save(next.first, next.second)
                null
            } catch (e: Exception) {
                e
            }
            // An edit made meanwhile stays waiting.
            if (failure == null && waiting === next) waiting = null
            onResult(failure)
        }
    }
}
