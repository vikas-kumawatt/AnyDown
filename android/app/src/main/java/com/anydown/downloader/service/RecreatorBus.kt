package com.anydown.downloader.service

import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * Process-wide state channel between [RecreatorService] and the Recreate tab UI.
 * Mirrors [DownloadBus].
 */
object RecreatorBus {

    enum class Status { IDLE, RUNNING, DONE, FAILED, CANCELLED }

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
    )

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state

    fun reset(jobId: String, initialStage: String = "Starting…") {
        _state.value = Snapshot(
            status = Status.RUNNING,
            activeJobId = jobId,
            percent = 1f,
            stage = initialStage,
            logs = listOf("Started local 1:1 recreate job ($jobId)…"),
        )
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
            val nextLogs = (cur.logs + log).takeLast(120)
            cur.copy(
                percent = percent.coerceIn(0f, 100f),
                stage = stage,
                logs = nextLogs,
            )
        }
    }

    fun complete(
        plan: EditPlan,
        outputPath: String,
        verifyGridPath: String,
        durationSec: Double,
        refDurationSec: Double,
        jobId: String? = null,
    ) {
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
                error = null,
            )
        }
    }

    fun fail(message: String, jobId: String? = null) {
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
    }
}
