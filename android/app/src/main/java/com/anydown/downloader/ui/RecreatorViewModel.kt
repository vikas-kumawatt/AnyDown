package com.anydown.downloader.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.service.RecreatorBus
import com.anydown.downloader.service.RecreatorService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * UI state holder for the Recreate tab.
 * All heavy matching/rendering runs inside [RecreatorService] and publishes
 * progress through [RecreatorBus].
 */
class RecreatorViewModel(app: Application) : AndroidViewModel(app) {

    data class PickedVideo(val uri: Uri, val name: String)

    data class UiState(
        val refVideo: PickedVideo? = null,
        val ogVideos: List<PickedVideo> = emptyList(),
        val preset: QualityPreset = QualityPreset.MAX_QUALITY,
        val aspect: OutputAspect = OutputAspect.SQUARE,
        val cropMode: CropMode = CropMode.AUTO,
        val audioMode: AudioMode = AudioMode.REF,
        val autoTiming: Boolean = true,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private fun displayName(uri: Uri, fallback: String): String {
        val ctx = getApplication<Application>()
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: fallback
    }

    fun setRefVideo(uri: Uri) {
        val name = displayName(uri, "reference.mp4")
        _state.update { it.copy(refVideo = PickedVideo(uri, name)) }
    }

    fun clearRefVideo() {
        _state.update { it.copy(refVideo = null) }
    }

    fun addOgVideos(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val added = uris.mapIndexed { i, u -> PickedVideo(u, displayName(u, "og_$i.mp4")) }
        _state.update { cur ->
            val existing = cur.ogVideos.map { it.uri.toString() }.toSet()
            cur.copy(ogVideos = cur.ogVideos + added.filterNot { it.uri.toString() in existing })
        }
    }

    fun removeOgVideo(uri: Uri) {
        _state.update { cur -> cur.copy(ogVideos = cur.ogVideos.filterNot { it.uri == uri }) }
    }

    fun setPreset(preset: QualityPreset) {
        _state.update { it.copy(preset = preset) }
        RecreatorBus.state.value.plan?.let { plan ->
            RecreatorBus.updatePlan(
                plan.copy(
                    render = plan.render.copy(
                        size = preset.size,
                        crf = preset.crf,
                        preset = preset.x264Preset,
                    )
                )
            )
        }
    }

    fun setAspect(aspect: OutputAspect) {
        _state.update { it.copy(aspect = aspect) }
        RecreatorBus.state.value.plan?.let { plan ->
            RecreatorBus.updatePlan(plan.copy(render = plan.render.copy(aspect = aspect)))
        }
    }

    fun setCropMode(mode: CropMode) {
        _state.update { it.copy(cropMode = mode) }
        RecreatorBus.state.value.plan?.let { plan ->
            RecreatorBus.updatePlan(plan.copy(render = plan.render.copy(cropMode = mode)))
        }
    }

    fun setAudioMode(mode: AudioMode) {
        _state.update { it.copy(audioMode = mode) }
        RecreatorBus.state.value.plan?.let { plan ->
            RecreatorBus.updatePlan(plan.copy(render = plan.render.copy(audioMode = mode)))
        }
    }

    fun setAutoTiming(enabled: Boolean) = _state.update { it.copy(autoTiming = enabled) }

    fun startRecreate() {
        val s = _state.value
        val ref = s.refVideo ?: return
        if (s.ogVideos.isEmpty()) return
        RecreatorService.startPipeline(
            context = getApplication(),
            refUri = ref.uri,
            ogUris = s.ogVideos.map { it.uri },
            preset = s.preset,
            aspect = s.aspect,
            cropMode = s.cropMode,
            audioMode = s.audioMode,
            autoTiming = s.autoTiming,
        )
    }

    fun cancelRecreate() {
        RecreatorService.cancel(getApplication())
    }

    fun updateShot(shotId: Int, transform: (ShotPlan) -> ShotPlan) {
        val plan = RecreatorBus.state.value.plan ?: return
        val updated = plan.shots.map { if (it.id == shotId) transform(it) else it }
        RecreatorBus.updatePlan(plan.copy(shots = updated))
    }

    fun rerenderEditedPlan() {
        if (RecreatorBus.state.value.plan == null) return
        RecreatorService.startRerender(getApplication())
    }
}
