package com.anydown.downloader.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.service.RecreatorBus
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
    engineReady: Boolean,
    canMerge: Boolean,
    onPickRef: (android.net.Uri) -> Unit,
    onClearRef: () -> Unit,
    onAddOgs: (List<android.net.Uri>) -> Unit,
    onRemoveOg: (android.net.Uri) -> Unit,
    onPresetChange: (QualityPreset) -> Unit,
    onAspectChange: (OutputAspect) -> Unit,
    onCropModeChange: (CropMode) -> Unit,
    onAudioModeChange: (AudioMode) -> Unit,
    onAutoTimingChange: (Boolean) -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onUpdateShot: (Int, (ShotPlan) -> ShotPlan) -> Unit,
    onRerender: () -> Unit,
    onOpenFile: (String) -> Unit,
    onShareFile: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val refPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onPickRef(uri)
    }
    val ogPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) onAddOgs(uris)
    }

    val running = job.status == RecreatorBus.Status.RUNNING
    val canStart = engineReady && canMerge && !running && state.refVideo != null && state.ogVideos.isNotEmpty()
    val (outW, outH) = state.aspect.dimensions(state.preset.size)
    val activeAspectLabel = job.plan?.render?.aspect?.label ?: state.aspect.label

    Column(
        modifier
            .fillMaxSize()
            .background(Palette.base)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Gutter),
    ) {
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
        Text("REFERENCE MEME VIDEO", style = Type.label)
        Spacer(Modifier.height(8.dp))
        if (state.refVideo == null) {
            PickerCard(
                title = "Pick reference video",
                subtitle = "The meme edit/compilation with text & music",
                onClick = { refPicker.launch(arrayOf("video/*")) },
            )
        } else {
            FileRow(
                label = "REF",
                name = state.refVideo.name,
                onRemove = if (running) null else onClearRef,
            )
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
            label = { it.label },
            onSelect = onAspectChange,
        )

        Spacer(Modifier.height(14.dp))
        Text("FRAMING", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = CropMode.entries,
            selected = state.cropMode,
            label = { it.label },
            onSelect = onCropModeChange,
        )

        Spacer(Modifier.height(14.dp))
        Text("AUDIO SOURCE", style = Type.label)
        Spacer(Modifier.height(8.dp))
        ChipRow(
            items = AudioMode.entries,
            selected = state.audioMode,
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

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            label = "Recreate ${state.aspect.label} Video",
            onClick = onStart,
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

        job.error?.let { err ->
            Spacer(Modifier.height(14.dp))
            Notice(err, tone = NoticeTone.ERROR)
        }

        if (job.status == RecreatorBus.Status.DONE && job.outputPath != null) {
            val savedRender = job.plan?.render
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
        val gridBmp = remember(job.verifyGridPath, job.status) {
            job.verifyGridPath?.takeIf { File(it).isFile }?.let { path ->
                runCatching { BitmapFactory.decodeFile(path)?.asImageBitmap() }.getOrNull()
            }
        }
        if (gridBmp != null) {
            Spacer(Modifier.height(22.dp))
            Text("VERIFY GRID (REF | OG | $activeAspectLabel)", style = Type.label)
            Spacer(Modifier.height(8.dp))
            Image(
                bitmap = gridBmp,
                contentDescription = "Side-by-side verification grid",
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(CardRadius))
                    .border(1.dp, Palette.border, RoundedCornerShape(CardRadius)),
            )
        }

        // Quick per-shot tweaks + Re-render
        val plan = job.plan
        if (plan != null && plan.shots.isNotEmpty()) {
            val imageSourceIds = remember(plan.sources) {
                plan.sources.filter { it.isImage }.map { it.id }.toSet()
            }
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("SHOTS (${plan.shots.size})", style = Type.label, modifier = Modifier.weight(1f))
                GhostButton(
                    label = if (running) "Rendering…" else "Re-render",
                    onClick = { if (!running) onRerender() },
                    color = if (running) Palette.textTertiary else Palette.text,
                )
            }
            Spacer(Modifier.height(10.dp))
            plan.shots.forEach { shot ->
                ShotEditorCard(
                    shot = shot,
                    isImageSource = shot.sourceId in imageSourceIds,
                    enabled = !running,
                    onUpdate = { fn -> onUpdateShot(shot.id, fn) },
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(36.dp))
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
            .clickable(onClick = onClick)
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
            CloseButton(onClick = onRemove)
        }
    }
}

@Composable
private fun <T> ChipRow(
    items: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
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
                    .clickable { onSelect(item) }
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

@Composable
private fun ShotEditorCard(
    shot: ShotPlan,
    isImageSource: Boolean = false,
    enabled: Boolean,
    onUpdate: ((ShotPlan) -> ShotPlan) -> Unit,
) {
    var expanded by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val detectedTags = buildList {
        if (isImageSource) add("IMAGE")
        if (!isImageSource && kotlin.math.abs(shot.speed - 1.0) > 0.04) add("${shot.speed}x")
        if (!isImageSource && shot.reverse) add("REV")
        if (!isImageSource && shot.freezeSegments.isNotEmpty()) add("FREEZE×${shot.freezeSegments.size}")
        if (shot.flip) add("FLIP")
        if (shot.effects.grayscale) add("B&W")
        if (shot.effects.sepia) add("SEPIA")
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
                .clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (isImageSource) {
                        "Shot ${shot.id} · Image (${"%.1f".format(shot.refDurationSec)}s)"
                    } else {
                        "Shot ${shot.id} · ${"%.1f".format(shot.ogStartSec)}–${"%.1f".format(shot.ogEndSec)}s"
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
                label = "conf ${"%.2f".format(shot.confidence)}",
                tone = if (shot.confidence >= 0.6) NoticeTone.SUCCESS else NoticeTone.WARNING,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (expanded) "Hide" else "Edit",
                style = Type.label.copy(color = Palette.textSecondary),
            )
        }

        if (expanded) {
            if (!isImageSource) {
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GhostButton(
                        label = "OG −0.5s",
                        onClick = {
                            if (enabled) onUpdate { it.retimed(startSec = it.ogStartSec - 0.5) }
                        },
                    )
                    GhostButton(
                        label = "OG +0.5s",
                        onClick = {
                            if (enabled) onUpdate { it.retimed(startSec = it.ogStartSec + 0.5) }
                        },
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
        }
    }
}
