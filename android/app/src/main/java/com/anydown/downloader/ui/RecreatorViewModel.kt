package com.anydown.downloader.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anydown.downloader.data.RecreatorProjects
import com.anydown.downloader.domain.recreator.RecreatorEditing
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.service.RecreatorBus
import com.anydown.downloader.service.RecreatorService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * UI state holder for the Recreate tab.
 * All heavy matching/rendering runs inside [RecreatorService] and publishes
 * progress through [RecreatorBus].
 */
class RecreatorViewModel(app: Application) : AndroidViewModel(app) {

    data class PickedVideo(val uri: Uri, val name: String)

    data class UiState(
        /** Each becomes its own video, all made from the same originals. */
        val refVideos: List<PickedVideo> = emptyList(),
        val ogVideos: List<PickedVideo> = emptyList(),
        val preset: QualityPreset = QualityPreset.MAX_QUALITY,
        val aspect: OutputAspect = OutputAspect.SQUARE,
        val cropMode: CropMode = CropMode.AUTO,
        val audioMode: AudioMode = AudioMode.REF,
        val autoTiming: Boolean = true,
        /** Stop after matching, so mistakes are fixed before a long render. */
        val reviewFirst: Boolean = true,
        val projects: List<RecreatorProjects.Summary> = emptyList(),
        val canUndo: Boolean = false,
        /** Something to tell the user that isn't the job's own outcome. */
        val message: String? = null,
    )

    private val prefs = app.getSharedPreferences("anydown", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(UiState(reviewFirst = prefs.getBoolean(KEY_REVIEW, true)))
    val state: StateFlow<UiState> = _state

    /** Earlier versions of the open plan, newest last. */
    private val undo = ArrayDeque<EditPlan>()

    private val edits = EditSaver(SAVE_DELAY_MS, onResult = { failure ->
        _state.update {
            when {
                failure != null -> it.copy(message = SAVE_FAILED)
                it.message == SAVE_FAILED -> it.copy(message = null)
                else -> it
            }
        }
    }) { id, plan -> RecreatorProjects.save(getApplication(), id, plan) }

    init {
        viewModelScope.launch { RecreatorService.dropLeftovers(getApplication()) }
        viewModelScope.launch {
            combine(RecreatorBus.state, RecreatorBus.batch) { job, batch ->
                listOf(job.projectId, job.status) + batch.map { it.status }
            }.distinctUntilChanged().collectLatest { refreshProjects() }
        }
        viewModelScope.launch {
            RecreatorBus.state.map { it.projectId }.distinctUntilChanged().collectLatest { clearUndo() }
        }
        viewModelScope.launch {
            RecreatorBus.state.map { it.projectId to it.plan }.distinctUntilChanged()
                .collectLatest { (id, plan) -> edits.changed(id, plan) }
        }
    }

    /** Closing the app ends [viewModelScope], and an edit may still be waiting. */
    override fun onCleared() {
        CoroutineScope(Dispatchers.IO).launch { edits.flush() }
    }

    // ------------------------------------------------------------------
    // Picking media and settings
    // ------------------------------------------------------------------

    private fun displayName(uri: Uri, fallback: String): String {
        val ctx = getApplication<Application>()
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: fallback
    }

    private fun List<PickedVideo>.adding(uris: List<Uri>, fallbackName: String): List<PickedVideo> =
        (this + uris.map { PickedVideo(it, displayName(it, fallbackName)) }).distinctBy { it.uri }

    fun addRefVideos(uris: List<Uri>) {
        _state.update { it.copy(refVideos = it.refVideos.adding(uris, "reference.mp4")) }
    }

    fun removeRefVideo(uri: Uri) {
        _state.update { cur -> cur.copy(refVideos = cur.refVideos.filterNot { it.uri == uri }) }
    }

    fun addOgVideos(uris: List<Uri>) {
        _state.update { it.copy(ogVideos = it.ogVideos.adding(uris, "original.mp4")) }
    }

    fun removeOgVideo(uri: Uri) {
        _state.update { cur -> cur.copy(ogVideos = cur.ogVideos.filterNot { it.uri == uri }) }
    }

    /** These apply to the next recreate and to the plan that's already open. */
    private fun changeRender(transform: (RenderConfig) -> RenderConfig) =
        edit { it.copy(render = transform(it.render)) }

    fun setPreset(preset: QualityPreset) {
        _state.update { it.copy(preset = preset) }
        changeRender { it.copy(size = preset.size, crf = preset.crf, preset = preset.x264Preset) }
    }

    fun setAspect(aspect: OutputAspect) {
        _state.update { it.copy(aspect = aspect) }
        changeRender { it.copy(aspect = aspect) }
    }

    fun setCropMode(mode: CropMode) {
        _state.update { it.copy(cropMode = mode) }
        changeRender { it.copy(cropMode = mode) }
    }

    fun setAudioMode(mode: AudioMode) {
        _state.update { it.copy(audioMode = mode) }
        changeRender { it.copy(audioMode = mode) }
    }

    fun setAutoTiming(enabled: Boolean) = _state.update { it.copy(autoTiming = enabled) }

    fun setReviewFirst(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_REVIEW, enabled).apply()
        _state.update { it.copy(reviewFirst = enabled) }
    }

    /** Makes the setting chips show [render], after opening a project or undoing. */
    private fun showSettingsOf(render: RenderConfig) = _state.update {
        it.copy(
            preset = QualityPreset.entries.firstOrNull { p ->
                p.size == render.size && p.crf == render.crf && p.x264Preset == render.preset
            } ?: it.preset,
            aspect = render.aspect,
            cropMode = render.cropMode,
            audioMode = render.audioMode,
        )
    }

    // ------------------------------------------------------------------
    // Running
    // ------------------------------------------------------------------

    fun startRecreate() = start(_state.value.refVideos)

    /** Goes again with those of the batch that never got as far as being matched. */
    fun retryBatch() {
        val again = RecreatorBus.batch.value.filter { it.needsRetry }
        start(again.map { PickedVideo(Uri.parse(it.refUri), it.name) }, insteadOf = again.map { it.id })
    }

    private fun start(refs: List<PickedVideo>, insteadOf: List<String> = emptyList()) {
        val s = _state.value
        if (refs.isEmpty() || s.ogVideos.isEmpty()) return
        _state.update { it.copy(message = null) }
        RecreatorService.startPipeline(
            context = getApplication(),
            refs = refs.map { it.uri to it.name.substringBeforeLast('.').ifBlank { it.name } },
            ogUris = s.ogVideos.map { it.uri },
            preset = s.preset,
            aspect = s.aspect,
            cropMode = s.cropMode,
            audioMode = s.audioMode,
            autoTiming = s.autoTiming,
            reviewFirst = s.reviewFirst,
            insteadOf = insteadOf,
        )
    }

    /** Renders everything in the batch that's matched and has no shots missing. */
    fun renderBatch() {
        val job = RecreatorBus.state.value
        if (job.status == RecreatorBus.Status.RUNNING) return
        val ids = RecreatorBus.batch.value.filter { it.canRender }.map { it.id }
        if (ids.isEmpty()) return
        viewModelScope.launch {
            // Each is read back from disk.
            edits.flush()
            RecreatorService.startBatchRender(getApplication(), ids)
        }
    }

    fun cancelRecreate() {
        RecreatorService.cancel(getApplication())
    }

    fun rerenderEditedPlan() {
        val job = RecreatorBus.state.value
        if (job.plan == null || job.projectId == null) return
        RecreatorService.startRerender(getApplication())
    }

    // ------------------------------------------------------------------
    // Editing shots
    // ------------------------------------------------------------------

    private fun edit(transform: (EditPlan) -> EditPlan) {
        val job = RecreatorBus.state.value
        val plan = job.plan ?: return
        if (job.status == RecreatorBus.Status.RUNNING) return
        val next = transform(plan)
        if (next == plan) return
        undo.addLast(plan)
        if (undo.size > MAX_UNDO) undo.removeFirst()
        RecreatorBus.updatePlan(next)
        _state.update { it.copy(canUndo = true) }
    }

    fun undoEdit() {
        if (RecreatorBus.state.value.status == RecreatorBus.Status.RUNNING) return
        val previous = undo.removeLastOrNull() ?: return
        RecreatorBus.updatePlan(previous)
        showSettingsOf(previous.render)
        _state.update { it.copy(canUndo = undo.isNotEmpty()) }
    }

    private fun clearUndo() {
        undo.clear()
        _state.update { it.copy(canUndo = false) }
    }

    fun updateShot(shotId: Int, transform: (ShotPlan) -> ShotPlan) =
        edit { RecreatorEditing.update(it, shotId, transform) }

    /** For edits that depend on the video the shot is taken from. */
    private fun updateWithSource(shotId: Int, transform: (EditPlan, ShotPlan, SourceMeta) -> ShotPlan) = edit { plan ->
        RecreatorEditing.update(plan, shotId) { shot ->
            plan.sources.firstOrNull { it.id == shot.sourceId }?.let { transform(plan, shot, it) } ?: shot
        }
    }

    fun setShotStart(shotId: Int, startSec: Double) =
        updateWithSource(shotId) { _, shot, source -> RecreatorEditing.withStart(shot, startSec, source) }

    fun nudgeShot(shotId: Int, dx: Double, dy: Double) =
        updateWithSource(shotId) { plan, shot, source -> RecreatorEditing.nudged(shot, source, plan.render, dx, dy) }

    fun setShotSource(shotId: Int, sourceId: String) = edit { plan ->
        val source = plan.sources.firstOrNull { it.id == sourceId } ?: return@edit plan
        RecreatorEditing.update(plan, shotId) { RecreatorEditing.withSource(it, source) }
    }

    fun splitShot(shotId: Int, atSec: Double) = edit { RecreatorEditing.split(it, shotId, atSec) }
    fun mergeShot(shotId: Int) = edit { RecreatorEditing.mergeWithNext(it, shotId) }
    fun deleteShot(shotId: Int) = edit { RecreatorEditing.delete(it, shotId) }

    // ------------------------------------------------------------------
    // Saved projects
    // ------------------------------------------------------------------

    private suspend fun refreshProjects() {
        val projects = withContext(Dispatchers.IO) {
            runCatching { RecreatorProjects.list(getApplication()) }.getOrDefault(emptyList())
        }
        _state.update { it.copy(projects = projects) }
    }

    fun openProject(id: String) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            edits.flush()
            val project = withContext(Dispatchers.IO) { RecreatorProjects.load(app, id) }
            if (project == null) {
                _state.update { it.copy(message = "That project couldn't be opened. Its files are missing or damaged.") }
                refreshProjects()
                return@launch
            }
            val opened = RecreatorBus.open(
                projectId = project.id,
                name = project.name,
                plan = project.plan,
                outputPath = project.outputPath,
                verifyGridPath = RecreatorProjects.verifyGrid(app, id).absolutePath.takeIf { File(it).isFile },
                outputIsCurrent = project.outputIsCurrent,
            )
            if (opened) {
                showSettingsOf(project.plan.render)
                // Unless the last project's edits are what couldn't be saved.
                _state.update { if (it.message == SAVE_FAILED) it else it.copy(message = null) }
            }
        }
    }

    fun deleteProject(id: String) {
        if (RecreatorBus.state.value.status == RecreatorBus.Status.RUNNING) return
        RecreatorBus.close(id)
        viewModelScope.launch {
            withContext(NonCancellable + Dispatchers.IO) { RecreatorProjects.delete(getApplication(), id) }
            refreshProjects()
        }
    }

    private companion object {
        const val KEY_REVIEW = "recreate_review_first"
        const val SAVE_DELAY_MS = 300L
        const val MAX_UNDO = 50
        const val SAVE_FAILED = "Your last edits couldn't be saved. Free up some space on this phone, then change anything to save again."
    }
}
