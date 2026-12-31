package com.anydown.downloader.service

import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet

/**
 * Process-wide state channel between [RecreatorService] and the Recreate tab UI.
 * Mirrors [DownloadBus].
 */
object RecreatorBus {

    /** [REVIEW]: the shots are matched and waiting to be checked. */
    enum class Status { IDLE, RUNNING, REVIEW, DONE, FAILED, CANCELLED }

    data class Snapshot(
        val status: Status = Status.IDLE,
        val activeJobId: String? = null,
        val percent: Float = 0f,
        val stage: String = "",
        val logs: List<String> = emptyList(),
        val error: String? = null,
        val outputPath: String? = null,
        val verifyGridPath: String? = null,
        val outputDurationSec: Double? = null,
        val refDurationSec: Double? = null,
        val plan: EditPlan? = null,
        val projectId: String? = null,
        val projectName: String? = null,
        /** What [outputPath] was made from, to tell whether it's out of date. */
        val renderedPlan: EditPlan? = null,
    ) {
        val hasUnrenderedChanges: Boolean get() = plan != null && plan != renderedPlan
    }

    enum class ItemStatus { WAITING, RUNNING, REVIEW, DONE, FAILED, STOPPED }

    /** One of several references being recreated in the same run. */
    data class BatchItem(
        /** Also the id of the project it becomes. */
        val id: String,
        val name: String,
        val refUri: String,
        val status: ItemStatus = ItemStatus.WAITING,
        /** Matched and saved, so it can be opened, fixed and rendered. */
        val isMatched: Boolean = false,
        /** Shots that weren't found in the originals. */
        val missing: Int = 0,
        val error: String? = null,
        val outputPath: String? = null,
    ) {
        private val isUnfinished get() = status == ItemStatus.FAILED || status == ItemStatus.STOPPED

        /** Shots that weren't found need a person first. */
        val canRender: Boolean get() = isMatched && missing == 0 && (isUnfinished || status == ItemStatus.REVIEW)
        val needsRetry: Boolean get() = !isMatched && isUnfinished
    }

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    /** The last run of several references. Empty when the last run was just one. */
    private val _batch = MutableStateFlow(emptyList<BatchItem>())
    val batch: StateFlow<List<BatchItem>> = _batch

    /**
     * With [insteadOf], ids from the batch there is, [items] take the places of those
     * and the rest of it stays.
     */
    fun startBatch(jobId: String, items: List<BatchItem>, initialStage: String, insteadOf: List<String> = emptyList()) {
        val all = if (insteadOf.isEmpty()) items else {
            val again = insteadOf.zip(items).toMap()
            _batch.value.map { again[it.id] ?: it }
        }
        reset(jobId, initialStage)
        _batch.value = all
    }

    /** Renders those of the batch in [ids], which are matched already. */
    fun startBatchRender(jobId: String, ids: List<String>, initialStage: String) {
        val items = _batch.value.map { if (it.id in ids) it.copy(status = ItemStatus.WAITING, error = null) else it }
        startBatch(jobId, items, initialStage)
    }

    /** Leaves the batch alone if [jobId] has been stopped or replaced. */
    fun updateItem(jobId: String, id: String, transform: (BatchItem) -> BatchItem) {
        if (!_state.value.isStale(jobId)) changeItem(id, transform)
    }

    private fun changeItem(id: String?, transform: (BatchItem) -> BatchItem) =
        _batch.update { items -> items.map { if (it.id == id) transform(it) else it } }

    private fun stopBatch() = _batch.update { items ->
        items.map {
            if (it.status == ItemStatus.WAITING || it.status == ItemStatus.RUNNING) it.copy(status = ItemStatus.STOPPED) else it
        }
    }

    /** The batch itself says how it went, so there's nothing else left to show. */
    fun batchFinished(jobId: String) {
        _state.update { if (it.isStale(jobId)) it else Snapshot() }
    }

    /** Such as "3 ready · 1 to check". */
    fun summary(items: List<BatchItem>): String = listOf(
        ItemStatus.DONE to "ready",
        ItemStatus.REVIEW to "to check",
        ItemStatus.FAILED to "failed",
        ItemStatus.STOPPED to "stopped",
        ItemStatus.RUNNING to "in progress",
        ItemStatus.WAITING to "waiting",
    ).mapNotNull { (status, label) ->
        items.count { it.status == status }.takeIf { it > 0 }?.let { "$it $label" }
    }.joinToString(" · ")

    fun reset(jobId: String, initialStage: String = "Starting…") {
        _state.value = Snapshot(
            status = Status.RUNNING,
            activeJobId = jobId,
            percent = 1f,
            stage = initialStage,
            logs = listOf("Started local 1:1 recreate job ($jobId)…"),
        )
        _batch.value = emptyList()
    }

    fun resetForRerender(jobId: String, initialStage: String = "Re-rendering…") {
        _state.update { cur ->
            cur.copy(
                status = Status.RUNNING,
                activeJobId = jobId,
                percent = 1f,
                stage = initialStage,
                error = null,
                logs = listOf("Started local 1:1 re-render job ($jobId)…"),
            )
        }
    }

    /**
     * True when [jobId] names a job that is no longer the current one. Stopping
     * and restarting leaves the old job briefly winding down, and what it reports
     * then must not land on the new one.
     */
    private fun Snapshot.isStale(jobId: String?): Boolean = jobId != null && jobId != activeJobId

    fun progress(percent: Float, stage: String, log: String, jobId: String? = null) {
        _state.update { cur ->
            if (cur.isStale(jobId)) return@update cur
            val nextLogs = if (log.isEmpty()) cur.logs else (cur.logs + log).takeLast(120)
            cur.copy(
                percent = percent.coerceIn(0f, 100f),
                stage = stage,
                logs = nextLogs,
            )
        }
    }

    /**
     * The plan exists, though the job isn't over. Published before rendering, so
     * that a render that fails doesn't take the matching with it.
     */
    fun planReady(plan: EditPlan, projectId: String, name: String, jobId: String? = null) {
        _state.update { cur ->
            if (cur.isStale(jobId)) cur
            else cur.copy(plan = plan, projectId = projectId, projectName = name)
        }
    }

    /** Stop here and let the shots be checked before any rendering. */
    fun review(jobId: String? = null) {
        _state.update { cur ->
            if (cur.isStale(jobId)) cur
            else cur.copy(
                status = Status.REVIEW,
                activeJobId = null,
                percent = 75f,
                stage = "Ready to check",
                error = null,
            )
        }
    }

    /** Shows a saved project. False while a job is running. */
    fun open(
        projectId: String,
        name: String,
        plan: EditPlan,
        outputPath: String?,
        verifyGridPath: String?,
        outputIsCurrent: Boolean,
    ): Boolean {
        val opened = Snapshot(
            status = if (outputPath != null) Status.DONE else Status.REVIEW,
            percent = if (outputPath != null) 100f else 75f,
            stage = if (outputPath != null) "Opened" else "Ready to check",
            plan = plan,
            projectId = projectId,
            projectName = name,
            outputPath = outputPath,
            verifyGridPath = verifyGridPath,
            renderedPlan = plan.takeIf { outputIsCurrent },
        )
        return _state.updateAndGet { if (it.status == Status.RUNNING) it else opened } === opened
    }

    /** Forgets the open project, for when it has been deleted. */
    fun close(projectId: String) {
        _state.update { if (it.projectId == projectId && it.status != Status.RUNNING) Snapshot() else it }
        _batch.update { items -> items.filterNot { it.id == projectId } }
    }

    fun complete(
        plan: EditPlan,
        outputPath: String,
        verifyGridPath: String,
        durationSec: Double,
        refDurationSec: Double,
        jobId: String? = null,
    ) {
        val current = _state.value
        if (!current.isStale(jobId)) {
            changeItem(current.projectId) { it.copy(status = ItemStatus.DONE, outputPath = outputPath, error = null) }
        }
        _state.update { cur ->
            if (cur.isStale(jobId)) return@update cur
            cur.copy(
                status = Status.DONE,
                activeJobId = null,
                percent = 100f,
                stage = "Done",
                plan = plan,
                outputPath = outputPath,
                verifyGridPath = verifyGridPath,
                outputDurationSec = durationSec,
                refDurationSec = refDurationSec,
                renderedPlan = plan,
                error = null,
            )
        }
    }

    fun fail(message: String, jobId: String? = null) {
        if (!_state.value.isStale(jobId)) stopBatch()
        _state.update { cur ->
            if (cur.isStale(jobId)) return@update cur
            cur.copy(
                status = Status.FAILED,
                activeJobId = null,
                stage = "Failed",
                error = message,
                logs = (cur.logs + "ERROR: $message").takeLast(120),
            )
        }
    }

    fun cancelled() {
        stopBatch()
        _state.update { cur ->
            cur.copy(
                status = Status.CANCELLED,
                activeJobId = null,
                stage = "Cancelled",
                logs = (cur.logs + "Cancelled by user.").takeLast(120),
            )
        }
    }

    fun updatePlan(plan: EditPlan) {
        _state.update { it.copy(plan = plan) }
        changeItem(_state.value.projectId) { item -> item.copy(missing = plan.shots.count { it.isMissing }) }
    }
}
