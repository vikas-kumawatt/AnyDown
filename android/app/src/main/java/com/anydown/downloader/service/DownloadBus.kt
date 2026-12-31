package com.anydown.downloader.service

import com.anydown.downloader.data.DriveSession
import com.anydown.downloader.data.DriveTarget
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.QualityPref
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.security.MessageDigest

/**
 * Progress channel between [DownloadService] and the UI.
 *
 * A process-wide singleton rather than a bound service. [DownloadHistory] keeps
 * a copy on disk; nothing else needs to know that it does.
 */
object DownloadBus {

    enum class Status { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

    enum class DriveState { NONE, UPLOADING, UPLOADED, FAILED }

    /** What was asked for, kept so a failed or stopped job can be run again. */
    data class Request(
        val url: String,
        val title: String,
        /** Null when the link hasn't been read yet, and [quality] will choose. */
        val option: FormatPlanner.Option?,
        val quality: QualityPref? = null,
        /** Which video of the page; see [com.anydown.downloader.domain.Playlists.Entry]. */
        val item: Int? = null,
        val itemId: String? = null,
        /** Value for `--sub-langs`, or null for no subtitles. */
        val subtitles: String? = null,
        /** Read the link again first; what was read before may have expired. */
        val refresh: Boolean = false,
        /** Null to keep it on the phone only. */
        val drive: DriveTarget? = null,
    ) {
        /**
         * Names the folder an unfinished download waits in. The same for every
         * attempt at the same thing, which is what lets a retry carry on.
         */
        val resumeKey: String
            get() = MessageDigest.getInstance("SHA-256")
                .digest("$url|$item|${option?.id ?: quality?.name}|${option?.selector}${itemId?.let { "|$it" }.orEmpty()}".toByteArray())
                .joinToString("") { "%02x".format(it) }.take(24)
    }

    data class Job(
        val id: String,
        val title: String,
        val label: String,
        val status: Status,
        val percent: Float = 0f,
        val etaSeconds: Long = -1,
        val message: String? = null,
        /** What went wrong in yt-dlp's own words, if it did. */
        val detail: String? = null,
        val filePath: String? = null,
        val driveState: DriveState = DriveState.NONE,
        val request: Request? = null,
        /** Lets an upload that broke off carry on. */
        val driveSession: DriveSession? = null,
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

    /** Puts back what an earlier run left, ahead of anything already queued. */
    fun restore(jobs: List<Job>) = _jobs.update { current ->
        val known = current.map { it.id }.toSet()
        jobs.filterNot { it.id in known } + current
    }

    /** True while something in the list could carry on from what's saved under [key]. */
    fun canResume(key: String): Boolean =
        _jobs.value.any { (it.isActive || it.canRetry) && it.request?.resumeKey == key }

    /**
     * Drops entries that are over, but for those [keep] wants to stay. Those that are
     * still going always do. Returns how many were kept that could have gone.
     */
    fun clearFinished(keep: (Job) -> Boolean = { false }): Int {
        // Looked at beforehand: the change itself may be tried more than once.
        val over = _jobs.value.filterNot { it.isActive }
        val drop = over.filterNot(keep).map { it.id }.toSet()
        _jobs.update { current -> current.filter { it.isActive || it.id !in drop } }
        return over.size - drop.size
    }

    /**
     * Ends an upload that got there. The phone's copy goes, by [removeCopy], only once
     * the job is marked done: from then on Stop can't touch it, and before that Stop
     * says the copy was kept.
     *
     * Returns what the job now says, or null if it was stopped first.
     */
    fun finishUpload(id: String, uploaded: String, kept: String, removeCopy: (() -> Boolean)?): String? {
        val finished = updateIfActive(id) {
            it.copy(
                status = Status.DONE,
                percent = 100f,
                etaSeconds = -1,
                message = kept,
                driveState = DriveState.UPLOADED,
                driveSession = null,
            )
        }
        if (!finished) return null
        if (removeCopy == null || !removeCopy()) return kept
        val message = "$uploaded (local copy removed)"
        update(id) { it.copy(message = message, filePath = null) }
        return message
    }
}
