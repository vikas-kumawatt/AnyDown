package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.even
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Builds deterministic FFmpeg command argument lists for clean aspect-ratio rendering.
 *
 * Direct Kotlin port of scripts/render_video.py extended for user-selectable aspect ratios:
 * - Supports 1:1 (default), 4:5, 9:16, 16:9, 3:4, 4:3, and 3:2 output formats
 * - Automatically strips baked-in OG letterbox/pillarbox bars via source.activeBox
 * - Mirrors both activeBox horizontal offset and cxNorm when hflip is active
 * - Preserves reference audio losslessly (-c:a copy) when already AAC
 */
object RecreatorFilterBuilder {

    private fun f(value: Double, decimals: Int = 4): String =
        String.format(Locale.US, "%.${decimals}f", value)

    fun aspectCropExpr(
        ogW: Int,
        ogH: Int,
        cxNorm: Double,
        cyNorm: Double,
        flip: Boolean,
        mode: CropMode,
        outW: Int,
        outH: Int,
        activeBox: ActiveBox? = null,
        zoom: Double = 1.0,
    ): String {
        val dstW = even(outW)
        val dstH = even(outH)
        val ab = activeBox ?: ActiveBox.full(ogW, ogH)
        val ax = (ab.x - (ab.x % 2)).coerceIn(0, (ogW - 16).coerceAtLeast(0))
        val ay = (ab.y - (ab.y % 2)).coerceIn(0, (ogH - 16).coerceAtLeast(0))
        val aw = even(ab.w).coerceIn(16, (ogW - ax).coerceAtLeast(16))
        val ah = even(ab.h).coerceIn(16, (ogH - ay).coerceAtLeast(16))
        val hasBars = (aw < ogW - 4) || (ah < ogH - 4)

        if (mode == CropMode.PAD) {
            val prefix = if (hasBars) "crop=$aw:$ah:$ax:$ay," else ""
            return "${prefix}scale=$dstW:$dstH:force_original_aspect_ratio=decrease:flags=lanczos," +
                "pad=$dstW:$dstH:(ow-iw)/2:(oh-ih)/2:black,setsar=1"
        }
        if (mode == CropMode.BLUR_PAD) return ""

        val zoomUse = if (mode == CropMode.AUTO) max(1.0, zoom) else 1.0
        val targetAr = dstW.toDouble() / dstH.toDouble()
        val curAr = aw.toDouble() / ah.toDouble()
        val (baseW, baseH) = if (curAr > targetAr) {
            (ah * targetAr) to ah.toDouble()
        } else {
            aw.toDouble() to (aw / targetAr)
        }
        val cropW = even((baseW / zoomUse).roundToInt()).coerceIn(16, aw)
        val cropH = even((baseH / zoomUse).roundToInt()).coerceIn(16, ah)
        val (rawX, rawY) = if (mode == CropMode.CENTER) {
            (ax + (aw - cropW) / 2) to (ay + (ah - cropH) / 2)
        } else {
            val effAx = if (flip) ogW - ax - aw else ax
            val cx = if (flip) 1.0 - cxNorm else cxNorm
            val x = (effAx + cx * aw - cropW / 2.0).roundToInt()
                .coerceIn(effAx, (effAx + aw - cropW).coerceAtLeast(effAx))
            val y = (ay + cyNorm * ah - cropH / 2.0).roundToInt()
                .coerceIn(ay, (ay + ah - cropH).coerceAtLeast(ay))
            x to y
        }
        val x = (rawX - (rawX % 2)).coerceIn(0, (ogW - cropW).coerceAtLeast(0))
        val y = (rawY - (rawY % 2)).coerceIn(0, (ogH - cropH).coerceAtLeast(0))
        return "crop=$cropW:$cropH:$x:$y,scale=$dstW:$dstH:flags=lanczos,setsar=1"
    }

    fun squareCropExpr(
        ogW: Int,
        ogH: Int,
        cxNorm: Double,
        cyNorm: Double,
        flip: Boolean,
        mode: CropMode,
        size: Int,
        activeBox: ActiveBox? = null,
        zoom: Double = 1.0,
    ): String = aspectCropExpr(
        ogW = ogW,
        ogH = ogH,
        cxNorm = cxNorm,
        cyNorm = cyNorm,
        flip = flip,
        mode = mode,
        outW = size,
        outH = size,
        activeBox = activeBox,
        zoom = zoom,
    )

    fun buildEffectFilters(effects: ShotEffects, shotDurSec: Double): List<String> {
        val filters = mutableListOf<String>()
        if (effects.grayscale) {
            filters += "hue=s=0"
        } else if (effects.sepia) {
            filters += "colorchannelmixer=.393:.769:.189:0:.349:.686:.168:0:.272:.534:.131"
        }

        val eqParts = mutableListOf<String>()
        if (abs(effects.contrast - 1.0) > 0.03) eqParts += "contrast=${f(effects.contrast, 3)}"
        if (abs(effects.brightness) > 0.02) eqParts += "brightness=${f(effects.brightness, 3)}"
        if (!effects.grayscale && abs(effects.saturation - 1.0) > 0.05) {
            eqParts += "saturation=${f(effects.saturation, 3)}"
        }
        if (abs(effects.gamma - 1.0) > 0.03) eqParts += "gamma=${f(effects.gamma, 3)}"
        if (eqParts.isNotEmpty()) filters += "eq=" + eqParts.joinToString(":")

        if (!effects.grayscale && !effects.sepia) {
            val (rr, gg, bb) = effects.tintRgb
            if (max(max(abs(rr - 1.0), abs(gg - 1.0)), abs(bb - 1.0)) > 0.05) {
                filters += "colorchannelmixer=" +
                    "rr=${f(rr.coerceIn(0.5, 1.6), 3)}:" +
                    "gg=${f(gg.coerceIn(0.5, 1.6), 3)}:" +
                    "bb=${f(bb.coerceIn(0.5, 1.6), 3)}"
            }
        }

        if (effects.vignette > 0.05) {
            filters += "vignette=angle=${f(effects.vignette, 3)}"
        }

        if (effects.fadeIn.type in setOf("black", "white") && effects.fadeIn.durationSec > 0.02) {
            val d = min(shotDurSec * 0.6, effects.fadeIn.durationSec)
            val col = if (effects.fadeIn.type == "white") "white" else "black"
            filters += "fade=t=in:st=0:d=${f(d, 3)}:color=$col"
        }
        if (effects.fadeOut.type in setOf("black", "white") && effects.fadeOut.durationSec > 0.02) {
            val d = min(shotDurSec * 0.6, effects.fadeOut.durationSec)
            val st = max(0.0, shotDurSec - d)
            val col = if (effects.fadeOut.type == "white") "white" else "black"
            filters += "fade=t=out:st=${f(st, 3)}:d=${f(d, 3)}:color=$col"
        }
        return filters
    }

    fun atempoChain(speed: Double): String {
        if (speed <= 0.0) return ""
        val parts = mutableListOf<String>()
        var s = speed
        while (s > 2.0) {
            parts += "atempo=2.0"
            s /= 2.0
        }
        while (s < 0.5) {
            parts += "atempo=0.5"
            s /= 0.5
        }
        parts += "atempo=${f(s, 4)}"
        return parts.joinToString(",")
    }

    fun buildShotArgs(
        src: SourceMeta,
        shot: ShotPlan,
        cfg: RenderConfig,
        segOutPath: String,
    ): List<String> {
        val outW = cfg.outWidth
        val outH = cfg.outHeight
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        val ogStart = max(0.0, shot.ogStartSec)
        val ogEnd = max(ogStart + 0.04, shot.ogEndSec)
        val rawDur = ogEnd - ogStart
        val shotDur = max(0.04, shot.refDurationSec)
        val speed = max(0.1, shot.speed)
        val preSeek = max(0.0, ogStart - 1.0)
        val trimStart = ogStart - preSeek
        val trimEnd = trimStart + rawDur

        val isImage = src.isImage
        val vFilters = if (isImage) {
            if (shot.flip) mutableListOf("hflip") else mutableListOf()
        } else {
            val list = mutableListOf("trim=start=${f(trimStart)}:end=${f(trimEnd)}", "setpts=PTS-STARTPTS")
            if (shot.reverse) list += "reverse"
            if (abs(speed - 1.0) > 0.02) list += "setpts=PTS/${f(speed, 5)}"
            if (shot.flip) list += "hflip"
            list
        }

        val effFilters = buildEffectFilters(shot.effects, shotDur)
        val tailFilters = effFilters + buildList {
            add("fps=${f(fps)}")
            if (!isImage) add("tpad=stop_mode=clone:stop_duration=${f(shotDur + 1.0)}")
            add("trim=duration=${f(shotDur)}")
            add("setpts=PTS-STARTPTS")
            add("format=yuv420p")
            add("setsar=1")
        }

        val keepOgAudio = !isImage && cfg.audioMode == AudioMode.OG && src.hasAudio
        val args = mutableListOf("-y", "-hide_banner", "-loglevel", "error")
        if (isImage) {
            args += listOf("-loop", "1", "-t", f(shotDur + 0.5), "-i", src.path)
        } else {
            args += listOf("-ss", f(preSeek), "-i", src.path)
        }

        if (cfg.cropMode == CropMode.BLUR_PAD) {
            val ab = src.activeBox ?: ActiveBox.full(src.width, src.height)
            val ax = (ab.x - (ab.x % 2)).coerceAtLeast(0)
            val ay = (ab.y - (ab.y % 2)).coerceAtLeast(0)
            val aw = even(ab.w)
            val ah = even(ab.h)
            val hasBars = (aw < src.width - 4) || (ah < src.height - 4)
            val barCrop = if (hasBars) "crop=$aw:$ah:$ax:$ay" else ""
            val prefixParts = vFilters + listOfNotNull(barCrop.takeIf { it.isNotEmpty() })
            val basePrefix = if (prefixParts.isNotEmpty()) prefixParts.joinToString(",") + "," else ""
            val fgBg = "[0:v]${basePrefix}split=2[bg0][fg0];" +
                "[bg0]scale=$outW:$outH:force_original_aspect_ratio=increase:flags=lanczos," +
                "crop=$outW:$outH,boxblur=24:4[bg];" +
                "[fg0]scale=$outW:$outH:force_original_aspect_ratio=decrease:flags=lanczos[fg];" +
                "[bg][fg]overlay=(W-w)/2:(H-h)/2," + tailFilters.joinToString(",") + "[vout]"
            if (keepOgAudio) {
                val af = buildAudioFilter(trimStart, trimEnd, shot.reverse, speed, shotDur)
                args += listOf("-filter_complex", "$fgBg;[0:a]$af[aout]", "-map", "[vout]", "-map", "[aout]")
            } else {
                args += listOf("-filter_complex", fgBg, "-map", "[vout]", "-an")
            }
        } else {
            val cropExpr = aspectCropExpr(
                ogW = src.width,
                ogH = src.height,
                cxNorm = shot.crop.centerXNorm,
                cyNorm = shot.crop.centerYNorm,
                flip = shot.flip,
                mode = cfg.cropMode,
                outW = outW,
                outH = outH,
                activeBox = src.activeBox,
                zoom = shot.crop.zoom,
            )
            val vf = (vFilters + cropExpr + tailFilters).joinToString(",")
            if (keepOgAudio) {
                val af = buildAudioFilter(trimStart, trimEnd, shot.reverse, speed, shotDur)
                args += listOf("-vf", vf, "-af", af)
            } else {
                args += listOf("-vf", vf, "-an")
            }
        }

        args += listOf("-c:v", "libx264", "-preset", cfg.preset, "-crf", cfg.crf.toString())
        if (keepOgAudio) {
            args += listOf("-c:a", "aac", "-b:a", "192k", "-ar", "48000", "-ac", "2")
        }
        args += listOf("-movflags", "+faststart", segOutPath)
        return args
    }

    fun buildMuxArgs(
        videoOnlyPath: String,
        refPath: String,
        refHasAudio: Boolean,
        refAudioCodec: String,
        audioMode: AudioMode,
        outputPath: String,
    ): List<String> {
        val args = mutableListOf("-y", "-hide_banner", "-loglevel", "error", "-i", videoOnlyPath)
        if (audioMode == AudioMode.REF && refHasAudio) {
            args += listOf("-i", refPath, "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy")
            if (refAudioCodec.equals("aac", ignoreCase = true)) {
                args += listOf("-c:a", "copy")
            } else {
                args += listOf("-c:a", "aac", "-b:a", "256k", "-ar", "48000", "-ac", "2")
            }
            args += listOf("-shortest", "-movflags", "+faststart", outputPath)
        } else {
            args += listOf("-c", "copy", "-movflags", "+faststart", outputPath)
        }
        return args
    }

    data class FreezeSubClip(
        val ogStartSec: Double,
        val ogEndSec: Double,
        val targetDurSec: Double,
        val isFreeze: Boolean,
    )

    /** Split a shot containing freezeSegments into ordered moving + cloned frozen sub-clips. */
    fun buildFreezePlan(shot: ShotPlan, ogTotalDurSec: Double): List<FreezeSubClip> {
        val speed = max(0.1, shot.speed)
        val shotDur = max(0.04, shot.refDurationSec)
        val freezes = shot.freezeSegments.sortedBy { it.refOffsetSec }
        val parts = mutableListOf<FreezeSubClip>()
        var curRef = 0.0
        var curOg = shot.ogStartSec.coerceIn(0.0, (ogTotalDurSec - 0.04).coerceAtLeast(0.0))

        for (fr in freezes) {
            val fStart = fr.refOffsetSec.coerceIn(curRef, shotDur)
            val fDur = fr.durationSec.coerceIn(0.04, (shotDur - fStart).coerceAtLeast(0.04))
            val fOg = fr.ogSec.coerceIn(0.0, (ogTotalDurSec - 0.04).coerceAtLeast(0.0))
            if (fStart > curRef + 0.03) {
                val movDur = fStart - curRef
                parts += FreezeSubClip(
                    ogStartSec = curOg,
                    ogEndSec = (curOg + movDur * speed).coerceIn(curOg + 0.04, ogTotalDurSec.coerceAtLeast(curOg + 0.04)),
                    targetDurSec = movDur,
                    isFreeze = false,
                )
            }
            parts += FreezeSubClip(
                ogStartSec = fOg,
                ogEndSec = (fOg + 0.08).coerceAtMost(ogTotalDurSec.coerceAtLeast(fOg + 0.04)),
                targetDurSec = fDur,
                isFreeze = true,
            )
            curRef = fStart + fDur
            curOg = fOg
        }
        if (shotDur > curRef + 0.03) {
            val rem = shotDur - curRef
            parts += FreezeSubClip(
                ogStartSec = curOg,
                ogEndSec = (curOg + rem * speed).coerceIn(curOg + 0.04, ogTotalDurSec.coerceAtLeast(curOg + 0.04)),
                targetDurSec = rem,
                isFreeze = false,
            )
        }
        if (parts.isEmpty()) {
            parts += FreezeSubClip(
                ogStartSec = curOg,
                ogEndSec = (curOg + 0.08).coerceAtMost(ogTotalDurSec.coerceAtLeast(curOg + 0.04)),
                targetDurSec = shotDur,
                isFreeze = true,
            )
        }
        return parts
    }

    /** Build FFmpeg args for a single moving or cloned frozen sub-clip of a freeze-frame shot. */
    fun buildFreezeSubClipArgs(
        src: SourceMeta,
        shot: ShotPlan,
        cfg: RenderConfig,
        sub: FreezeSubClip,
        subOutPath: String,
    ): List<String> {
        val outW = cfg.outWidth
        val outH = cfg.outHeight
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        val speed = if (shot.speed < 0.25) 1.0 else shot.speed.coerceIn(0.25, 4.0)
        val vFilters = mutableListOf<String>()
        if (shot.flip) vFilters += "hflip"
        if (sub.isFreeze) {
            vFilters += "trim=start=0:duration=0.10,setpts=PTS-STARTPTS," +
                "tpad=stop_mode=clone:stop_duration=${f(sub.targetDurSec + 0.3, 3)}," +
                "trim=duration=${f(sub.targetDurSec)}"
        } else {
            vFilters += "setpts=(PTS-STARTPTS)/${f(speed, 5)}"
            vFilters += "tpad=stop_mode=clone:stop_duration=1.0,trim=duration=${f(sub.targetDurSec)}"
        }
        vFilters += "fps=${f(fps)}"
        val sqMode = if (cfg.cropMode == CropMode.BLUR_PAD) CropMode.CENTER else cfg.cropMode
        val cropExpr = aspectCropExpr(
            ogW = src.width,
            ogH = src.height,
            cxNorm = shot.crop.centerXNorm,
            cyNorm = shot.crop.centerYNorm,
            flip = shot.flip,
            mode = sqMode,
            outW = outW,
            outH = outH,
            activeBox = src.activeBox,
            zoom = shot.crop.zoom,
        )
        if (cropExpr.isNotEmpty()) vFilters += cropExpr
        vFilters += listOf("format=yuv420p", "setsar=1")
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error",
            "-ss", f(sub.ogStartSec.coerceAtLeast(0.0)),
            "-t", f(max(0.15, sub.ogEndSec - sub.ogStartSec + 0.15)),
            "-i", src.path,
            "-an",
            "-vf", vFilters.joinToString(","),
            "-c:v", "libx264", "-preset", "veryfast", "-crf", cfg.crf.toString(),
            "-movflags", "+faststart",
            subOutPath,
        )
    }

    /** Concatenate freeze sub-clips and apply the shot's full color grade & fade transitions. */
    fun buildFreezeConcatArgs(
        concatListPath: String,
        shot: ShotPlan,
        cfg: RenderConfig,
        segOutPath: String,
    ): List<String> {
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        val shotDur = max(0.04, shot.refDurationSec)
        val eff = listOf("setpts=PTS-STARTPTS") + buildEffectFilters(shot.effects, shotDur) + listOf(
            "fps=${f(fps)}",
            "format=yuv420p",
            "setsar=1",
        )
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error",
            "-f", "concat", "-safe", "0", "-i", concatListPath,
            "-an",
            "-vf", eff.joinToString(","),
            "-t", f(shotDur),
            "-c:v", "libx264", "-preset", cfg.preset, "-crf", cfg.crf.toString(),
            "-movflags", "+faststart",
            segOutPath,
        )
    }

    private fun buildAudioFilter(
        trimStart: Double,
        trimEnd: Double,
        reverse: Boolean,
        speed: Double,
        shotDur: Double,
    ): String {
        val af = mutableListOf("atrim=start=${f(trimStart)}:end=${f(trimEnd)}", "asetpts=PTS-STARTPTS")
        if (reverse) af += "areverse"
        if (abs(speed - 1.0) > 0.02) af += atempoChain(speed)
        af += listOf("apad", "atrim=duration=${f(shotDur)}", "asetpts=PTS-STARTPTS")
        return af.joinToString(",")
    }
}
