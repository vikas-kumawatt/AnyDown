package com.anydown.downloader.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anydown.downloader.data.RecreatorProjects
import com.anydown.downloader.data.ShotPreviews
import com.anydown.downloader.domain.Filenames
import com.anydown.downloader.domain.recreator.RecreatorEditing
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.Timecode
import com.anydown.downloader.service.RecreatorBus
import com.anydown.downloader.service.RecreatorBus.ItemStatus
import java.io.File

/**
 * Dedicated "Recreate" tab inside AnyDown.
 *
 * Uses AnyDown's existing dark design palette, Plus Jakarta Sans typography,
 * and bundled FFmpeg engine — runs 100% locally with zero AI/API/Termux.
 */
@Composable
fun RecreatorScreen(
    state: RecreatorViewModel.UiState,
    job: RecreatorBus.Snapshot,
    batch: List<RecreatorBus.BatchItem>,
    engineReady: Boolean,
    canMerge: Boolean,
    onAddRefs: (List<android.net.Uri>) -> Unit,
    onRemoveRef: (android.net.Uri) -> Unit,
    onAddOgs: (List<android.net.Uri>) -> Unit,
    onRemoveOg: (android.net.Uri) -> Unit,
    onPresetChange: (QualityPreset) -> Unit,
    onAspectChange: (OutputAspect) -> Unit,
    onCropModeChange: (CropMode) -> Unit,
    onAudioModeChange: (AudioMode) -> Unit,
    onAutoTimingChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onRenderBatch: () -> Unit,
    onRetryBatch: () -> Unit,
    onReviewFirstChange: (Boolean) -> Unit,
    edit: ShotEdits,
    onUndo: () -> Unit,
    onRerender: () -> Unit,
    onOpenProject: (String) -> Unit,
    onDeleteProject: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onShareFile: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val refPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onAddRefs(uris)
    }
    val ogPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onAddOgs(uris)
    }

    val running = job.status == RecreatorBus.Status.RUNNING
    val typed = remember { TypedStart() }
    // Pressing a button doesn't take the focus from a text box, so what was typed is still only there.
    val afterTyping = { action: () -> Unit -> { typed.save(); action() } }
    val edits = remember(edit) {
        ShotEdits(
            update = { id, change -> typed.save(); edit.update(id, change) },
            setStart = edit.setStart,
            setSource = { id, source -> typed.save(); edit.setSource(id, source) },
            nudge = { id, dx, dy -> typed.save(); edit.nudge(id, dx, dy) },
            split = { id, at -> typed.save(); edit.split(id, at) },
            merge = { typed.save(); edit.merge(it) },
            delete = { typed.save(); edit.delete(it) },
        )
    }
    val canStart = engineReady && canMerge && !running && state.refVideos.isNotEmpty() && state.ogVideos.isNotEmpty()
    val (outW, outH) = state.aspect.dimensions(state.preset.size)
    val activeAspectLabel = job.renderedPlan?.render?.aspect?.label ?: "YOURS"

    // Lazy because each shot shows two frames that ffmpeg has to fetch, and a
    // meme can have dozens. Only the ones on screen are worth the work.
    LazyColumn(
        modifier
            .fillMaxSize()
            .background(Palette.base),
        contentPadding = PaddingValues(horizontal = Gutter),
    ) {
    item(key = "settings") { Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(18.dp))
        Text("Recreate", style = Type.display.copy(fontSize = 26.sp, lineHeight = 32.sp))
        Spacer(Modifier.height(4.dp))
        Text(
            "Rebuild a meme edit cleanly from OG source video(s) or images — zero text, your chosen aspect ratio, 100% on-device.",
            style = Type.small,
        )

        if (!engineReady) {
            Spacer(Modifier.height(14.dp))
            Notice("Unpacking bundled ffmpeg engine. First launch only.")
        } else if (!canMerge) {
            Spacer(Modifier.height(14.dp))
            Notice("Bundled ffmpeg is unavailable on this device.", tone = NoticeTone.WARNING)
        }

        // Reference picker
        Spacer(Modifier.height(22.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("REFERENCE MEME VIDEO(S)", style = Type.label, modifier = Modifier.weight(1f))
            if (state.refVideos.isNotEmpty() && !running) TextAction(
                label = "+ Add reference",
                onClick = { refPicker.launch(arrayOf("video/*")) },
                color = Palette.text,
            )
        }
        Spacer(Modifier.height(8.dp))
        if (state.refVideos.isEmpty()) {
            PickerCard(
                title = "Pick reference video(s)",
                subtitle = "The meme edit with text & music. Pick several made from the same original to get a video for each",
                onClick = { refPicker.launch(arrayOf("video/*")) },
            )
        } else {
            state.refVideos.forEachIndexed { idx, ref ->
                FileRow(
                    label = if (state.refVideos.size == 1) "REF" else "REF ${idx + 1}",
                    name = ref.name,
                    onRemove = if (running) null else ({ onRemoveRef(ref.uri) }),
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        // OG picker
        Spacer(Modifier.height(20.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("ORIGINAL (OG) SOURCE(S)", style = Type.label, modifier = Modifier.weight(1f))
            TextAction(
                label = "+ Add OG",
                onClick = { ogPicker.launch(arrayOf("video/*", "image/*")) },
                color = Palette.text,
            )
        }
        Spacer(Modifier.height(6.dp))
        if (state.ogVideos.isEmpty()) {
            PickerCard(
                title = "Pick OG videos or images",
                subtitle = "Clean movie, clips, or still images (tip: use the Download tab first)",
                onClick = { ogPicker.launch(arrayOf("video/*", "image/*")) },
            )
        } else {
            state.ogVideos.forEachIndexed { idx, og ->
                FileRow(
                    label = "OG ${idx + 1}",
                    name = og.name,
                    onRemove = if (running) null else ({ onRemoveOg(og.uri) }),
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        // Presets
        Spacer(Modifier.height(20.dp))
        Text("QUALITY PRESET", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = QualityPreset.entries,
            selected = state.preset,
            enabled = !running,
            label = { it.label },
            onSelect = onPresetChange,
        )

        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("ASPECT RATIO", style = Type.label, modifier = Modifier.weight(1f))
            Text("${outW}×${outH}", style = Type.mono)
        }
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = OutputAspect.entries,
            selected = state.aspect,
            enabled = !running,
            label = { it.label },
            onSelect = onAspectChange,
        )

        Spacer(Modifier.height(14.dp))
        Text("FRAMING", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = CropMode.entries,
            selected = state.cropMode,
            enabled = !running,
            label = { it.label },
            onSelect = onCropModeChange,
        )

        Spacer(Modifier.height(14.dp))
        Text("AUDIO SOURCE", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = AudioMode.entries,
            selected = state.audioMode,
            enabled = !running,
            label = { it.label },
            onSelect = onAudioModeChange,
        )

        Spacer(Modifier.height(10.dp))
        ToggleRow(
            title = "Auto speed, reverse & freeze",
            subtitle = "Turn off for direct 1.0x matching (like v1.8.1)",
            checked = state.autoTiming,
            enabled = !running,
            onCheckedChange = onAutoTimingChange,
        )
        ToggleRow(
            title = "Check shots before rendering",
            subtitle = "Stops after matching, so you can fix shots first",
            checked = state.reviewFirst,
            enabled = !running,
            onCheckedChange = onReviewFirstChange,
        )

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            label = when {
                state.refVideos.size > 1 -> "${if (state.reviewFirst) "Match" else "Recreate"} ${state.refVideos.size} Videos"
                state.reviewFirst -> "Match Shots"
                else -> "Recreate ${state.aspect.label} Video"
            },
            onClick = afterTyping(onStart),
            enabled = canStart,
            loading = running,
            loadingLabel = job.stage.ifBlank { "Processing…" },
        )
        if (running) {
            Spacer(Modifier.height(10.dp))
            GhostButton(
                label = "Cancel job",
                onClick = onCancel,
                color = Palette.danger,
                modifier = Modifier.align(Alignment.End),
            )
        }

        // Progress & logs
        if (job.status != RecreatorBus.Status.IDLE) {
            Spacer(Modifier.height(20.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .background(Palette.surface)
                    .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
                    .padding(14.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(job.stage.ifBlank { job.status.name }, style = Type.bodyBright, modifier = Modifier.weight(1f))
                    Text("${job.percent.toInt()}%", style = Type.figureSmall)
                }
                Spacer(Modifier.height(8.dp))
                ProgressBar(fraction = if (job.percent > 0f) job.percent / 100f else null)
                if (job.logs.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        job.logs.takeLast(8).joinToString("\n"),
                        style = Type.mono,
                        maxLines = 8,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        state.message?.let { message ->
            Spacer(Modifier.height(14.dp))
            Notice(message, tone = NoticeTone.WARNING)
        }

        job.error?.let { err ->
            Spacer(Modifier.height(14.dp))
            Notice(err, tone = NoticeTone.ERROR)
        }

        if (batch.isNotEmpty()) {
            Spacer(Modifier.height(22.dp))
            BatchList(
                items = batch,
                openId = job.projectId,
                running = running,
                canRetry = canStart,
                onOpen = { id -> typed.save(); onOpenProject(id) },
                onRender = afterTyping(onRenderBatch),
                onRetry = onRetryBatch,
                onOpenFile = onOpenFile,
                onShareFile = onShareFile,
            )
        }

        if (job.status == RecreatorBus.Status.REVIEW) {
            Spacer(Modifier.height(14.dp))
            Notice(
                "Check each shot below. On the left is the meme, on the right what you'll get. " +
                    "Fix any that don't match, then render.",
            )
        }

        val missing = job.plan?.shots.orEmpty().count { it.isMissing }
        if (missing > 0 && !running) {
            Spacer(Modifier.height(10.dp))
            Notice(
                if (missing == 1) "1 shot isn't in the videos you added" else "$missing shots aren't in the videos you added",
                tone = NoticeTone.WARNING,
                detail = "The meme may be using another clip there. Start again with that video added too, " +
                    "or set the shot's start time yourself, or delete it. Left as it is, it will be black.",
            )
        }

        if (job.status == RecreatorBus.Status.DONE && job.outputPath != null) {
            val savedRender = job.renderedPlan?.render
            Spacer(Modifier.height(16.dp))
            Notice(
                "Saved to Downloads/AnyDown/${File(job.outputPath).name}",
                tone = NoticeTone.SUCCESS,
                detail = if (job.outputDurationSec != null && job.refDurationSec != null) {
                    val dim = if (savedRender != null) " · ${savedRender.aspect.label} (${savedRender.outWidth}×${savedRender.outHeight})" else ""
                    "Duration ${"%.2f".format(job.outputDurationSec)}s (ref ${"%.2f".format(job.refDurationSec)}s)$dim"
                } else null,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton("Open", { onOpenFile(job.outputPath) }, color = Palette.text)
                GhostButton("Share", { onShareFile(job.outputPath) }, color = Palette.text)
            }
        }

        // Verify grid preview
        var page by remember(job.verifyGridPath, job.outputPath) { mutableIntStateOf(0) }
        val grid by produceState<GridPage?>(null, job.verifyGridPath, job.outputPath, job.status, page) {
            value = withContext(Dispatchers.IO) { job.verifyGridPath?.let { loadGrid(File(it), page) } }
        }
        grid?.let { shown ->
            Spacer(Modifier.height(22.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("VERIFY GRID (REF | OG | $activeAspectLabel)", style = Type.label, modifier = Modifier.weight(1f))
                if (shown.pages > 1) {
                    TextAction("Back", { if (page > 0) page-- }, color = if (page > 0) Palette.text else Palette.textTertiary)
                    Text("${page + 1} of ${shown.pages}", style = Type.small)
                    TextAction(
                        "Next", { if (page < shown.pages - 1) page++ },
                        color = if (page < shown.pages - 1) Palette.text else Palette.textTertiary,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Image(
                bitmap = shown.picture,
                contentDescription = "Side-by-side verification grid",
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .border(1.dp, Palette.border, RoundedCornerShape(CardRadius)),
            )
        }

        if (state.projects.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            SavedProjects(
                projects = state.projects,
                openId = job.projectId,
                running = running,
                onOpen = { id -> typed.save(); onOpenProject(id) },
                onDelete = onDeleteProject,
            )
        }

        job.plan?.takeIf { it.shots.isNotEmpty() }?.let { plan ->
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("SHOTS (${plan.shots.size})", style = Type.label)
                    job.projectName?.let {
                        Text(it, style = Type.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (state.canUndo && !running) GhostButton(label = "Undo", onClick = onUndo)
                GhostButton(
                    label = when {
                        running -> "Working…"
                        job.outputPath == null -> "Render"
                        else -> "Re-render"
                    },
                    onClick = { if (!running) afterTyping(onRerender)() },
                    color = if (running) Palette.textTertiary else Palette.text,
                )
            }
            if (job.outputPath != null && job.hasUnrenderedChanges && !running) {
                Text(
                    "Edited since the last render. Only changed shots are rendered again.",
                    style = Type.small.copy(color = Palette.warning),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    } }

    job.plan?.let { plan ->
        itemsIndexed(plan.shots, key = { _, shot -> "${job.projectId}-${shot.id}" }) { index, shot ->
            ShotEditorCard(
                number = index + 1,
                shot = shot,
                plan = plan,
                enabled = !running,
                edit = edits,
                typed = typed,
            )
            Spacer(Modifier.height(10.dp))
        }
        if (plan.shots.size > 3) item(key = "render") {
            PrimaryButton(
                label = if (job.outputPath == null) "Render Video" else "Re-render",
                onClick = afterTyping(onRerender),
                enabled = !running,
                loading = running,
                loadingLabel = job.stage.ifBlank { "Processing…" },
            )
        }
    }
    item(key = "end") { Spacer(Modifier.height(36.dp)) }
    }
}

private class GridPage(val picture: ImageBitmap, val pages: Int)

/** Without the transparency nothing on it uses, which halves the memory it takes. */
private fun loadGrid(first: File, page: Int): GridPage? {
    val files = RecreatorProjects.gridPages(first)
    val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    val picture = files.getOrNull(page)?.let { BitmapFactory.decodeFile(it.path, options) } ?: return null
    return GridPage(picture.asImageBitmap(), files.size)
}

/** A start time that has been typed, but not yet confirmed. */
private class TypedStart {
    /** Set while there's one: the shot, the time, and what stores it. */
    var pending: Triple<Int, Double, (Double) -> Unit>? = null

    fun save() {
        val (_, seconds, store) = pending ?: return
        pending = null
        store(seconds)
    }

    /** For changing it further instead of storing it. */
    fun takeFor(shotId: Int): Double? = pending?.takeIf { it.first == shotId }?.second?.also { pending = null }
}

/** What can be done to a shot. Every one of these can be undone. */
class ShotEdits(
    val update: (shotId: Int, (ShotPlan) -> ShotPlan) -> Unit,
    val setStart: (shotId: Int, seconds: Double) -> Unit,
    val setSource: (shotId: Int, sourceId: String) -> Unit,
    val nudge: (shotId: Int, dx: Double, dy: Double) -> Unit,
    val split: (shotId: Int, atSec: Double) -> Unit,
    val merge: (shotId: Int) -> Unit,
    val delete: (shotId: Int) -> Unit,
)

/** How each video of a batch is getting on, and what can be done with it. */
@Composable
private fun BatchList(
    items: List<RecreatorBus.BatchItem>,
    openId: String?,
    running: Boolean,
    canRetry: Boolean,
    onOpen: (String) -> Unit,
    onRender: () -> Unit,
    onRetry: () -> Unit,
    onOpenFile: (String) -> Unit,
    onShareFile: (String) -> Unit,
) {
    Text("YOUR ${items.size} VIDEOS", style = Type.label)
    Spacer(Modifier.height(2.dp))
    Text(RecreatorBus.summary(items), style = Type.small)
    Spacer(Modifier.height(8.dp))
    items.forEach { item ->
        val (status, tone) = when (item.status) {
            ItemStatus.WAITING -> "Waiting" to NoticeTone.NEUTRAL
            ItemStatus.RUNNING -> "Working" to NoticeTone.NEUTRAL
            ItemStatus.REVIEW -> "To check" to NoticeTone.WARNING
            ItemStatus.DONE -> "Ready" to NoticeTone.SUCCESS
            ItemStatus.FAILED -> "Failed" to NoticeTone.ERROR
            ItemStatus.STOPPED -> "Stopped" to NoticeTone.NEUTRAL
        }
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CardRadius))
                .background(Palette.surface)
                .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.name,
                    style = Type.bodyBright.copy(fontSize = 14.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                StatusChip(label = status, tone = tone)
            }
            val detail = item.error ?: when (item.missing) {
                0 -> null
                1 -> "1 shot wasn't found"
                else -> "${item.missing} shots weren't found"
            }
            if (detail != null) Text(detail, style = Type.small.copy(color = Palette.textTertiary))
            Row {
                item.outputPath?.let { path ->
                    TextAction("Play", { onOpenFile(path) }, color = Palette.text)
                    TextAction("Share", { onShareFile(path) }, color = Palette.text)
                }
                if (item.id == openId) TextAction("Open below", {}, color = Palette.success)
                else if (item.isMatched && !running) TextAction(
                    if (item.status == ItemStatus.DONE) "Edit shots" else "Check shots",
                    { onOpen(item.id) },
                    color = Palette.text,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (running) return
    val renderable = items.count { it.canRender }
    if (renderable > 0) PrimaryButton(
        label = if (renderable == 1) "Render 1 Video" else "Render $renderable Videos",
        onClick = onRender,
    )
    val retryable = items.count { it.needsRetry }
    if (retryable > 0 && canRetry) TextAction("Try the unfinished $retryable again", onRetry, color = Palette.text)
}

@Composable
private fun SavedProjects(
    projects: List<RecreatorProjects.Summary>,
    openId: String?,
    running: Boolean,
    onOpen: (String) -> Unit,
    onDelete: (String) -> Unit,
) {
    var showAll by rememberSaveable { mutableStateOf(false) }
    // Deleting takes the copied videos with it, so it asks for a second tap.
    var confirming by rememberSaveable { mutableStateOf<String?>(null) }

    Text("SAVED PROJECTS", style = Type.label)
    Spacer(Modifier.height(8.dp))
    projects.take(if (showAll) projects.size else 3).forEach { project ->
        val isOpen = project.id == openId
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(CardRadius))
                .background(Palette.surface)
                .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    project.name,
                    style = Type.bodyBright.copy(fontSize = 14.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(
                        if (project.isDamaged) "Can't be opened" else "${project.shots} shots",
                        Filenames.formatBytes(project.bytes),
                        project.sharedBytes.takeIf { it > 0 }?.let { "+ ${Filenames.formatBytes(it)} shared" },
                        DateUtils.getRelativeTimeSpanString(project.updatedAt).toString(),
                    ).joinToString(" · "),
                    style = Type.small.copy(color = Palette.textTertiary),
                )
            }
            if (confirming == project.id) {
                TextAction("Keep", { confirming = null })
                TextAction("Delete", { confirming = null; onDelete(project.id) }, color = Palette.danger)
            } else if (isOpen) {
                TextAction("Open now", {}, color = Palette.success)
                if (!running) TextAction("Delete", { confirming = project.id })
            } else if (!running) {
                if (!project.isDamaged) TextAction("Open", { onOpen(project.id) }, color = Palette.text)
                TextAction("Delete", { confirming = project.id })
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (projects.size > 3) {
        TextAction(if (showAll) "Show fewer" else "Show all ${projects.size}", { showAll = !showAll })
    }
}

@Composable
private fun PickerCard(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardRadius))
            .background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(16.dp),
    ) {
        Text(title, style = Type.bodyBright)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = Type.small.copy(color = Palette.textTertiary))
    }
}

@Composable
private fun FileRow(label: String, name: String, onRemove: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardRadius))
            .background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusChip(label = label, tone = NoticeTone.NEUTRAL)
        Spacer(Modifier.width(10.dp))
        Text(
            name,
            style = Type.bodyBright.copy(fontSize = 14.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (onRemove != null) {
            Spacer(Modifier.width(8.dp))
            CloseButton(onClick = onRemove, label = "Remove $name")
        }
    }
}

@Composable
internal fun <T> ChipRow(
    items: List<T>,
    selected: T,
    label: (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectableGroup()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { item ->
            val active = item == selected
            Box(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (active) Palette.accent else Palette.surface)
                    .border(
                        1.dp,
                        if (active) Palette.accent else Palette.border,
                        RoundedCornerShape(10.dp),
                    )
                    .selectable(active, enabled = enabled, role = Role.RadioButton) { onSelect(item) }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                Text(
                    label(item),
                    style = Type.small.copy(
                        color = if (active) Palette.onAccent else Palette.textSecondary,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

/** The meme's frame beside ours, fetched as they come on screen. */
@Composable
private fun FramePair(plan: EditPlan, shot: ShotPlan, offsetSec: Double, modifier: Modifier, tile: Modifier) {
    val context = LocalContext.current.applicationContext
    val source = plan.sources.firstOrNull { it.id == shot.sourceId }
    // The old frame stays up until the new one is ready, so edits don't flicker.
    val reference by produceState<Result<Bitmap?>?>(null, plan.refPath, shot.refStartSec, offsetSec) {
        value = Result.success(ShotPreviews.reference(context, plan, shot, offsetSec))
    }
    val result by produceState<Result<Bitmap?>?>(null, source, plan.render, shot, offsetSec) {
        value = Result.success(ShotPreviews.result(context, plan, shot, offsetSec))
    }
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("Meme" to reference, "Yours" to result).forEach { (name, frame) ->
            Box(
                tile
                    .clip(RoundedCornerShape(8.dp))
                    .background(Palette.base),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = frame?.getOrNull()
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "$name frame",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(if (frame == null) "…" else "No picture", style = Type.small.copy(color = Palette.textTertiary))
                }
            }
        }
    }
}

/** An exact start time, for when nudging by half a second would take all day. */
@Composable
private fun StartTimeField(shotId: Int, startSec: Double, enabled: Boolean, typed: TypedStart, onCommit: (Double) -> Unit) {
    var text by remember(startSec) { mutableStateOf(Timecode.format(startSec)) }
    val parsed = Timecode.parse(text)
    val focus = LocalFocusManager.current
    // Unchanged text is a rounded copy of the real value, so it isn't sent back.
    fun commit() {
        if (typed.pending?.first == shotId) typed.save()
    }
    BasicTextField(
        value = text,
        onValueChange = {
            text = it
            val seconds = Timecode.parse(it)
            typed.pending = if (seconds == null || it == Timecode.format(startSec)) null else Triple(shotId, seconds, onCommit)
        },
        enabled = enabled,
        singleLine = true,
        textStyle = Type.inputText.copy(
            fontSize = 14.sp,
            color = if (parsed == null) Palette.danger else Palette.text,
        ),
        cursorBrush = SolidColor(Palette.text),
        // Not a number pad: those have no colon.
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onDone = { commit(); focus.clearFocus() }),
        modifier = Modifier
            .semantics { contentDescription = "Start time in the original" }
            .width(110.dp)
            .onFocusChanged { if (!it.isFocused) commit() }
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.base)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
private fun ShotEditorCard(
    number: Int,
    shot: ShotPlan,
    plan: EditPlan,
    enabled: Boolean,
    edit: ShotEdits,
    typed: TypedStart,
) {
    val isImageSource = plan.sources.any { it.id == shot.sourceId && it.isImage }
    val onUpdate = { fn: (ShotPlan) -> ShotPlan -> edit.update(shot.id, fn) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    /** How far into the shot the frames are from, 0 to 1. */
    var dragged by rememberSaveable { mutableFloatStateOf(0.5f) }
    var position by rememberSaveable { mutableFloatStateOf(0.5f) }
    val offsetSec = position * shot.refDurationSec
    val detectedTags = buildList {
        if (isImageSource) add("IMAGE")
        if (!isImageSource && kotlin.math.abs(shot.speed - 1.0) > 0.04) add("${shot.speed}x")
        if (!isImageSource && shot.reverse) add("REV")
        if (!isImageSource && shot.freezeSegments.isNotEmpty()) add("FREEZE×${shot.freezeSegments.size}")
        if (shot.flip) add("FLIP")
        if (shot.effects.grayscale) add("B&W")
        if (shot.effects.sepia) add("SEPIA")
        if (shot.effects.glitch.isNotEmpty()) add("GLITCH")
        if (shot.effects.fadeIn.type != "none") add("IN:${shot.effects.fadeIn.type}")
        if (shot.effects.fadeOut.type != "none") add("OUT:${shot.effects.fadeOut.type}")
    }

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CardRadius))
            .background(Palette.surface)
            .border(1.dp, Palette.border, RoundedCornerShape(CardRadius))
            .padding(12.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { typed.save(); expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!expanded) {
                FramePair(plan, shot, offsetSec, Modifier, Modifier.size(52.dp))
                Spacer(Modifier.width(12.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (shot.isBlank) {
                        "Shot $number · ${"%.1f".format(shot.refDurationSec)}s"
                    } else if (isImageSource) {
                        "Shot $number · Image (${"%.1f".format(shot.refDurationSec)}s)"
                    } else {
                        "Shot $number · ${Timecode.format(shot.ogStartSec)}"
                    },
                    style = Type.bodyBright.copy(fontSize = 14.sp),
                )
                if (detectedTags.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        detectedTags.joinToString(" · "),
                        style = Type.small.copy(color = Palette.success, fontSize = 12.sp),
                    )
                }
            }
            StatusChip(
                label = when {
                    shot.isMissing -> "Not found"
                    shot.matchMethod == ShotPlan.BLACK -> "Black"
                    shot.matchMethod == "manual" -> "Manual"
                    shot.matchMethod == ShotPlan.GLITCH -> "Glitch"
                    shot.isGoodMatch -> "Match"
                    else -> "Check"
                },
                tone = when {
                    shot.matchMethod in listOf("manual", ShotPlan.GLITCH, ShotPlan.BLACK) -> NoticeTone.NEUTRAL
                    shot.isGoodMatch -> NoticeTone.SUCCESS
                    else -> NoticeTone.WARNING
                },
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (expanded) "Hide" else "Edit",
                style = Type.label.copy(color = Palette.textSecondary),
            )
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))
            FramePair(
                plan, shot, offsetSec,
                Modifier.fillMaxWidth(),
                Modifier.weight(1f).aspectRatio(1f),
            )
            Slider(
                modifier = Modifier.semantics { contentDescription = "Which moment of the shot to look at" },
                value = dragged,
                onValueChange = { dragged = it },
                // Only on release: every stop along the way would cost a decode.
                onValueChangeFinished = { position = dragged },
                colors = SliderDefaults.colors(
                    thumbColor = Palette.text,
                    activeTrackColor = Palette.textSecondary,
                    inactiveTrackColor = Palette.surfaceRaised,
                ),
            )
            Text(
                "${"%.1f".format(dragged * shot.refDurationSec)}s into a ${"%.1f".format(shot.refDurationSec)}s shot",
                style = Type.small.copy(color = Palette.textTertiary),
            )

            if (plan.sources.size > 1) {
                Spacer(Modifier.height(12.dp))
                Text("TAKEN FROM", style = Type.label)
                Spacer(Modifier.height(6.dp))
                ChipRow(
                    items = plan.sources,
                    selected = plan.sources.firstOrNull { it.id == shot.sourceId },
                    label = { it?.displayName?.let { n -> if (n.length > 24) n.take(23) + "…" else n }.orEmpty() },
                    enabled = enabled,
                    onSelect = { source -> source?.let { edit.setSource(shot.id, it.id) } },
                )
            }

            if (!isImageSource) {
                Spacer(Modifier.height(12.dp))
                Text("STARTS AT (IN THE ORIGINAL)", style = Type.label)
                Spacer(Modifier.height(6.dp))
                StartTimeField(shot.id, shot.ogStartSec, enabled, typed) { edit.setStart(shot.id, it) }
                Spacer(Modifier.height(8.dp))
                val nudgeStart = { by: Double ->
                    if (enabled) edit.setStart(shot.id, (typed.takeFor(shot.id) ?: shot.ogStartSec) + by)
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    GhostButton(
                        label = "−0.5s",
                        onClick = { nudgeStart(-0.5) },
                    )
                    GhostButton(
                        label = "+0.5s",
                        onClick = { nudgeStart(0.5) },
                    )
                    GhostButton(
                        label = "−0.1s",
                        onClick = { nudgeStart(-0.1) },
                    )
                    GhostButton(
                        label = "+0.1s",
                        onClick = { nudgeStart(0.1) },
                    )
                    if (shot.freezeSegments.isNotEmpty()) {
                        GhostButton(
                            label = "Clear freeze",
                            color = Palette.warning,
                            onClick = {
                                if (enabled) onUpdate { it.retimed().copy(freezeSegments = emptyList()) }
                            },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text("SPEED", style = Type.label)
                Spacer(Modifier.height(6.dp))
                ChipRow(
                    items = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0),
                    selected = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0).minByOrNull { kotlin.math.abs(it - shot.speed) } ?: 1.0,
                    label = { "${it}x" },
                    onSelect = { spd -> if (enabled) onUpdate { it.retimed(speed = spd) } },
                )
            }

            Spacer(Modifier.height(10.dp))
            Text("ZOOM", style = Type.label)
            Spacer(Modifier.height(6.dp))
            ChipRow(
                items = listOf(1.0, 1.2, 1.4, 1.7, 2.0),
                selected = listOf(1.0, 1.2, 1.4, 1.7, 2.0).minByOrNull { kotlin.math.abs(it - shot.crop.zoom) } ?: 1.0,
                label = { "${it}x" },
                onSelect = { z -> if (enabled) onUpdate { it.copy(crop = it.crop.copy(zoom = z)) } },
            )
            // Other framings always show the middle or the whole picture.
            if (plan.render.cropMode == CropMode.AUTO) {
                Spacer(Modifier.height(10.dp))
                Text("MOVE THE FRAME", style = Type.label)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(
                        Triple("← left", -NUDGE, 0.0), Triple("→ right", NUDGE, 0.0),
                        Triple("↑ up", 0.0, -NUDGE), Triple("↓ down", 0.0, NUDGE),
                    ).forEach { (name, dx, dy) ->
                        GhostButton(
                            name.take(1), { if (enabled) edit.nudge(shot.id, dx, dy) }, color = Palette.text,
                            description = "Move ${name.drop(2)}",
                        )
                    }
                    GhostButton(
                        "Centre",
                        { if (enabled) onUpdate { it.copy(crop = it.crop.copy(centerXNorm = 0.5, centerYNorm = 0.5)) } },
                    )
                }
            } else if (shot.crop.zoom > 1.0) {
                Text("Zoom only applies to ${CropMode.AUTO.label} framing.", style = Type.small)
            }

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val nextFade = { cur: String ->
                    when (cur) {
                        "none" -> "white"
                        "white" -> "black"
                        else -> "none"
                    }
                }
                GhostButton(
                    label = "Fade in: ${shot.effects.fadeIn.type}",
                    onClick = {
                        if (enabled) onUpdate { s ->
                            val t = nextFade(s.effects.fadeIn.type)
                            s.copy(
                                effects = s.effects.copy(
                                    fadeIn = s.effects.fadeIn.copy(
                                        type = t,
                                        durationSec = if (t == "none") 0.0 else 0.25,
                                    )
                                )
                            )
                        }
                    },
                )
                GhostButton(
                    label = "Fade out: ${shot.effects.fadeOut.type}",
                    onClick = {
                        if (enabled) onUpdate { s ->
                            val t = nextFade(s.effects.fadeOut.type)
                            s.copy(
                                effects = s.effects.copy(
                                    fadeOut = s.effects.fadeOut.copy(
                                        type = t,
                                        durationSec = if (t == "none") 0.0 else 0.30,
                                    )
                                )
                            )
                        }
                    },
                )
            }

            Spacer(Modifier.height(6.dp))
            ToggleRow(
                title = "Horizontal flip",
                checked = shot.flip,
                enabled = enabled,
                onCheckedChange = { v -> onUpdate { it.copy(flip = v) } },
            )
            if (!isImageSource) {
                ToggleRow(
                    title = "Reverse playback",
                    checked = shot.reverse,
                    enabled = enabled,
                    onCheckedChange = { v -> onUpdate { it.copy(reverse = v) } },
                )
            }
            ToggleRow(
                title = "Grayscale (B&W)",
                checked = shot.effects.grayscale,
                enabled = enabled,
                onCheckedChange = { v -> onUpdate { it.copy(effects = it.effects.copy(grayscale = v)) } },
            )
            ToggleRow(
                title = "Sepia",
                checked = shot.effects.sepia,
                enabled = enabled,
                onCheckedChange = { v -> onUpdate { it.copy(effects = it.effects.copy(sepia = v)) } },
            )

            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (shot.effects.glitch.isNotEmpty()) {
                    GhostButton(
                        "Remove glitch",
                        { if (enabled) onUpdate { it.copy(matchMethod = "manual", effects = it.effects.copy(glitch = emptyList())) } },
                    )
                }
                if (shot.refDurationSec >= RecreatorEditing.MIN_SPLIT_SEC) {
                    GhostButton("Split here", { if (enabled) edit.split(shot.id, offsetSec) })
                }
                if (RecreatorEditing.canMergeWithNext(plan, shot.id)) {
                    GhostButton("Join with next", { if (enabled) edit.merge(shot.id) })
                }
                if (plan.shots.size > 1) {
                    GhostButton("Remove", { if (enabled) edit.delete(shot.id) }, color = Palette.danger)
                }
            }
        }
    }
}

/** One tap moves the frame by this much of the source. */
private const val NUDGE = 0.04
