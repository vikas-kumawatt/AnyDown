package com.anydown.downloader.service

import com.anydown.downloader.domain.FormatPlanner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Progress channel between [DownloadService] and the UI.
 *
 * A process-wide singleton rather than a bound service or a database: downloads
 * are short-lived, there's at most a handful at a time, and nothing needs to
 * survive the process dying. If persistence across restarts is ever wanted,
 * this is the seam to replace.
 */
object DownloadBus {

    enum class Status { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    enum class DriveState { NONE, UPLOADING, UPLOADED, FAILED }

    /** What was asked for, kept so a failed or stopped job can be run again. */
    data class Request(
        val url: String,
        val title: String,
        val option: FormatPlanner.Option,
    )

    data class Job(
        val id: String,
        val title: String,
        val label: String,
        val status: Status,
        val percent: Float = 0f,
        val etaSeconds: Long = -1,
        val message: String? = null,
        val filePath: String? = null,
        val driveState: DriveState = DriveState.NONE,
        val request: Request? = null,
    ) {
        val isActive: Boolean get() = status == Status.QUEUED || status == Status.RUNNING

        val canRetry: Boolean
            get() = request != null && (status == Status.FAILED || status == Status.CANCELLED)
    }

    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs

    fun put(job: Job) = _jobs.update { current ->
        val index = current.indexOfFirst { it.id == job.id }
        if (index >= 0) current.toMutableList().apply { this[index] = job }
        else current + job
    }

    fun update(id: String, transform: (Job) -> Job) = _jobs.update { current ->
        val index = current.indexOfFirst { it.id == id }
        if (index < 0) current
        else current.toMutableList().apply { this[index] = transform(this[index]) }
    }

    /**
     * [update], but only while the job is still queued or running.
     *
     * Stop can land at any moment, so everything the service writes about a job's
     * progress goes through here: check and write are one atomic step, and a job
     * the user stopped can't be revived by work that was already in flight.
     * Returns whether the job was still active.
     */
    fun updateIfActive(id: String, transform: (Job) -> Job): Boolean {
        var applied = false
        _jobs.update { current ->
            val index = current.indexOfFirst { it.id == id }
            applied = index >= 0 && current[index].isActive
            if (!applied) current
            else current.toMutableList().apply { this[index] = transform(this[index]) }
        }
        return applied
    }

    /** False once a job is finished, stopped, or cleared from the list. */
    fun isActive(id: String): Boolean = get(id)?.isActive == true

    fun remove(id: String) = _jobs.update { current -> current.filterNot { it.id == id } }

    fun get(id: String): Job? = _jobs.value.firstOrNull { it.id == id }

    /** Drops finished entries; the active ones stay. */
    fun clearFinished() = _jobs.update { current ->
        current.filter { it.isActive }
    }
}
