package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.GlitchLook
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

    /** Short side of a preview frame, in pixels. */
    private const val PREVIEW_SIZE = 360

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
            // hflip runs first, so the bars to cut have swapped sides.
            val prefix = if (hasBars) "crop=$aw:$ah:${if (flip) ogW - ax - aw else ax}:$ay," else ""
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

    /** What each of [looks] does, only while it lasts, or with [atSec] just the one there for good. */
    fun buildGlitchFilters(looks: List<GlitchLook>, atSec: Double? = null): List<String> {
        val filters = looks.withIndex().flatMap { (i, look) ->
            val end = look.atSec + look.durationSec
            if (atSec != null && i != looks.indexOfLast { it.atSec <= atSec }) return@flatMap emptyList()
            // A little early, as a frame's time can round to just before the moment it's for.
            val only = if (atSec != null) "" else ":enable='gte(t,${f(look.atSec - 0.004)})*lt(t,${f(end - 0.004)})'"
            buildList {
                if (look.upsideDown) add("vflip" + only.replaceFirst(':', '='))
                if (look.torn) {
                    // Strips of the picture, most of them pushed sideways, differently each time.
                    val strip = "floor(Y/H*28)"
                    val push = "W*0.1*sin($strip*12.9+${i * 7})*gt(sin($strip*78.2+${i * 3}),-0.2)"
                    add("geq=" + listOf("r", "g", "b").joinToString(":") { "$it='$it(mod(X+$push+W,W),Y)'" } + only)
                }
                if (look.dark != null && look.bright != null) {
                    add("colorchannelmixer=" + listOf("r", "g", "b").joinToString(":") { "${it}r=.299:${it}g=.587:${it}b=.114" } + only)
                    fun pick(dark: Int, bright: Int) = "'if(gt(val,${look.split}),$bright,$dark)'"
                    add(
                        "lutrgb=r=${pick(look.dark.r, look.bright.r)}:g=${pick(look.dark.g, look.bright.g)}:" +
                            "b=${pick(look.dark.b, look.bright.b)}$only",
                    )
                } else if (abs(look.light - 1) > 0.15) {
                    val scaled = "'clip(val*${f(look.light, 3)},0,255)'"
                    add("lutrgb=r=$scaled:g=$scaled:b=$scaled$only")
                }
            }
        }
        return if (filters.isEmpty()) filters else listOf("format=gbrp") + filters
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
        frames: Int? = null,
    ): List<String> {
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        if (shot.isBlank) return buildBlankArgs(shot, cfg, segOutPath, frames)
        val ogStart = max(0.0, shot.ogStartSec)
        val ogEnd = max(ogStart + 0.04, shot.ogEndSec)
        val rawDur = ogEnd - ogStart
        val shotDur = max(0.04, shot.refDurationSec)
        val speed = max(0.1, shot.speed)
        val preSeek = max(0.0, ogStart - 1.0)
        val trimStart = ogStart - preSeek
        val trimEnd = trimStart + rawDur

        val isImage = src.isImage
        // Reversing holds the whole shot in memory, so it's done on whichever is smaller:
        // 3 seconds of 4K are 1.1 GB, and the same as a 1080p square 280 MB.
        val reverseLast = shot.reverse && !isImage && cfg.outWidth * cfg.outHeight < src.width * src.height
        val vFilters = if (isImage) {
            if (shot.flip) mutableListOf("hflip") else mutableListOf()
        } else {
            val list = mutableListOf("trim=start=${f(trimStart)}:end=${f(trimEnd)}", "setpts=PTS-STARTPTS")
            if (shot.reverse && !reverseLast) list += "reverse"
            if (abs(speed - 1.0) > 0.02) list += "setpts=PTS/${f(speed, 5)}"
            if (shot.flip) list += "hflip"
            list
        }

        val effFilters = buildEffectFilters(shot.effects, shotDur)
        val tailFilters = listOfNotNull("reverse".takeIf { reverseLast }) + effFilters + buildList {
            add("fps=${f(fps)}")
            if (!isImage) add("tpad=stop_mode=clone:stop_duration=${f(shotDur + 1.0)}")
            add(if (frames != null) "trim=end_frame=$frames" else "trim=duration=${f(shotDur)}")
            add("setpts=PTS-STARTPTS")
            addAll(buildGlitchFilters(shot.effects.glitch))
            add("format=yuv420p")
            add("setsar=1")
        }

        val args = mutableListOf("-y", "-hide_banner", "-loglevel", "error")
        if (isImage) {
            args += listOf("-loop", "1", "-t", f(shotDur + 0.5), "-i", src.path)
        } else {
            args += listOf("-ss", f(preSeek), "-i", src.path)
        }

        args += framedVideoArgs(src, shot, cfg, vFilters, tailFilters)
        // The app's ffmpeg forgets the rate after setpts. The last frame then has no
        // length, and the picture gets a frame ahead of the sound at every join.
        args += listOf("-r", f(fps))
        args += listOf("-c:v", "libx264", "-preset", cfg.preset, "-crf", cfg.crf.toString())
        args += listOf("-movflags", "+faststart", segOutPath)
        return args
    }

    /** Black, to keep everything after a shot without a picture in time with the sound. */
    fun buildBlankArgs(shot: ShotPlan, cfg: RenderConfig, segOutPath: String, frames: Int?): List<String> {
        val length = if (frames != null) listOf("-frames:v", frames.toString()) else listOf("-t", f(max(0.04, shot.refDurationSec)))
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=black:s=${even(cfg.outWidth)}x${even(cfg.outHeight)}:r=${f(cfg.fps.coerceIn(12.0, 60.0))}",
        ) + length + listOf(
            "-vf", "format=yuv420p,setsar=1", "-c:v", "libx264", "-preset", cfg.preset, "-crf", cfg.crf.toString(),
            "-movflags", "+faststart", segOutPath,
        )
    }

    /**
     * [before], then the source framed for the output, then [after].
     *
     * Segments are always silent. Sound is added to the finished video, because
     * segments that don't all have it can't be joined.
     */
    private fun framedVideoArgs(
        src: SourceMeta,
        shot: ShotPlan,
        cfg: RenderConfig,
        before: List<String>,
        after: List<String>,
    ): List<String> {
        val outW = cfg.outWidth
        val outH = cfg.outHeight
        if (cfg.cropMode != CropMode.BLUR_PAD) {
            val crop = aspectCropExpr(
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
            return listOf("-vf", (before + crop + after).joinToString(","), "-an")
        }
        val ab = src.activeBox ?: ActiveBox.full(src.width, src.height)
        val ax = (ab.x - (ab.x % 2)).coerceAtLeast(0)
        val ay = (ab.y - (ab.y % 2)).coerceAtLeast(0)
        val aw = even(ab.w)
        val ah = even(ab.h)
        val hasBars = (aw < src.width - 4) || (ah < src.height - 4)
        val prefix = before + listOfNotNull(
            "crop=$aw:$ah:${if (shot.flip) src.width - ax - aw else ax}:$ay".takeIf { hasBars },
        )
        val graph = "[0:v]" + prefix.joinToString("") { "$it," } + "split=2[bg0][fg0];" +
            "[bg0]scale=$outW:$outH:force_original_aspect_ratio=increase:flags=lanczos," +
            "crop=$outW:$outH,boxblur=24:4[bg];" +
            "[fg0]scale=$outW:$outH:force_original_aspect_ratio=decrease:flags=lanczos[fg];" +
            "[bg][fg]overlay=(W-w)/2:(H-h)/2," + after.joinToString(",") + "[vout]"
        return listOf("-filter_complex", graph, "-map", "[vout]", "-an")
    }

    /** What identifies a render: the same commands always give the same clip. */
    fun fingerprint(commands: List<List<String>>): String =
        java.security.MessageDigest.getInstance("SHA-1")
            .digest(commands.joinToString("\n") { it.joinToString("\u0000") }.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(20)

    /** One frame of a shot, [offsetSec] in, framed and coloured as in the render. */
    fun buildPreviewArgs(
        src: SourceMeta,
        shot: ShotPlan,
        cfg: RenderConfig,
        offsetSec: Double,
        outPath: String,
    ): List<String> {
        // Fades are left out: a black square says nothing about the match.
        val effects = shot.effects.copy(fadeIn = FadeSpec(), fadeOut = FadeSpec())
        val at = RecreatorEditing.ogTimeAt(shot, offsetSec).coerceIn(0.0, max(0.0, src.durationSec - 0.1))
        val seek = if (src.isImage) emptyList() else listOf("-ss", f(at))
        val before = if (shot.flip) listOf("hflip") else emptyList()
        return listOf("-y", "-hide_banner", "-loglevel", "error") + seek + listOf("-i", src.path) +
            framedVideoArgs(
                src, shot, cfg.copy(size = PREVIEW_SIZE), before,
                buildEffectFilters(effects, shot.refDurationSec) + buildGlitchFilters(effects.glitch, offsetSec) + "setsar=1",
            ) + listOf("-frames:v", "1", "-pix_fmt", "rgb24", outPath)
    }

    fun buildRefPreviewArgs(refPath: String, atSec: Double, outPath: String): List<String> = listOf(
        "-y", "-hide_banner", "-loglevel", "error", "-ss", f(atSec), "-i", refPath,
        "-an", "-vf", "scale=$PREVIEW_SIZE:$PREVIEW_SIZE:force_original_aspect_ratio=decrease:force_divisible_by=2",
        "-frames:v", "1", "-pix_fmt", "rgb24", outPath,
    )

    fun buildSilenceArgs(durationSec: Double, outPath: String): List<String> = listOf(
        "-y", "-hide_banner", "-loglevel", "error",
        "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo", "-t", f(durationSec),
        "-c:a", "pcm_s16le", outPath,
    )

    /**
     * The original's sound for one shot, as exactly [durationSec] of WAV.
     *
     * Over a freeze-frame the sound plays on. Null when there is none to take,
     * and the caller fills the gap with silence.
     */
    fun buildShotAudioArgs(src: SourceMeta, shot: ShotPlan, durationSec: Double, outPath: String): List<String>? {
        if (src.isImage || !src.hasAudio || shot.isBlank) return null
        val start = max(0.0, shot.ogStartSec)
        val speed = max(0.1, shot.speed)
        val length = if (shot.freezeSegments.isEmpty()) max(0.04, shot.ogEndSec - start) else durationSec * speed
        val preSeek = max(0.0, start - 1.0)
        val filter = buildAudioFilter(start - preSeek, start - preSeek + length, shot.reverse, speed, durationSec)
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error", "-ss", f(preSeek), "-i", src.path,
            "-vn", "-af", filter, "-ar", "48000", "-ac", "2", "-c:a", "pcm_s16le", outPath,
        )
    }

    /**
     * Joins the finished video with per-shot WAVs listed in [audioListPath].
     *
     * Cut at [lengthSec], the video's own length, and not with -shortest: that also
     * cuts the video when it's the sound that runs out first.
     */
    fun buildOgAudioMuxArgs(videoOnlyPath: String, audioListPath: String, outputPath: String, lengthSec: Double): List<String> = listOf(
        "-y", "-hide_banner", "-loglevel", "error", "-i", videoOnlyPath,
        "-f", "concat", "-safe", "0", "-i", audioListPath,
        "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy",
        "-c:a", "aac", "-b:a", "192k", "-t", f(lengthSec), "-movflags", "+faststart", "-f", "mp4", outputPath,
    )

    /**
     * [refRanges] are the parts of the meme still in the video. Left empty, or
     * covering all of it, its audio is copied untouched; once shots have been
     * removed, their audio has to go too or everything after them is out of sync.
     *
     * [lengthSec] is the video's own length, see [buildOgAudioMuxArgs].
     */
    fun buildMuxArgs(
        videoOnlyPath: String,
        refPath: String,
        refHasAudio: Boolean,
        refAudioCodec: String,
        audioMode: AudioMode,
        outputPath: String,
        refRanges: List<Pair<Double, Double>> = emptyList(),
        refDurationSec: Double = 0.0,
        lengthSec: Double,
    ): List<String> {
        val args = mutableListOf("-y", "-hide_banner", "-loglevel", "error", "-i", videoOnlyPath)
        val wholeRef = refRanges.isEmpty() ||
            (refRanges.size == 1 && refRanges[0].first <= 0.05 && refRanges[0].second >= refDurationSec - 0.25)
        if (audioMode == AudioMode.REF && refHasAudio && !wholeRef) {
            val cuts = refRanges.mapIndexed { i, (start, end) ->
                "[1:a]atrim=start=${f(start)}:end=${f(end)},asetpts=PTS-STARTPTS[a$i];"
            }.joinToString("")
            val joined = refRanges.indices.joinToString("") { "[a$it]" }
            args += listOf(
                "-i", refPath,
                "-filter_complex", "${cuts}${joined}concat=n=${refRanges.size}:v=0:a=1[aout]",
                "-map", "0:v:0", "-map", "[aout]", "-c:v", "copy",
                "-c:a", "aac", "-b:a", "256k", "-ar", "48000", "-ac", "2",
                "-t", f(lengthSec), "-movflags", "+faststart", "-f", "mp4", outputPath,
            )
        } else if (audioMode == AudioMode.REF && refHasAudio) {
            args += listOf("-i", refPath, "-map", "0:v:0", "-map", "1:a:0", "-c:v", "copy")
            if (refAudioCodec.equals("aac", ignoreCase = true)) {
                args += listOf("-c:a", "copy")
            } else {
                args += listOf("-c:a", "aac", "-b:a", "256k", "-ar", "48000", "-ac", "2")
            }
            args += listOf("-t", f(lengthSec), "-movflags", "+faststart", "-f", "mp4", outputPath)
        } else {
            args += listOf("-c", "copy", "-movflags", "+faststart", "-f", "mp4", outputPath)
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
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        val speed = if (shot.speed < 0.25) 1.0 else shot.speed.coerceIn(0.25, 4.0)
        val vFilters = mutableListOf<String>()
        if (shot.flip) vFilters += "hflip"
        if (sub.isFreeze) {
            vFilters += "trim=end_frame=1,setpts=PTS-STARTPTS," +
                "tpad=stop_mode=clone:stop_duration=${f(sub.targetDurSec + 0.3, 3)}," +
                "trim=duration=${f(sub.targetDurSec)}"
        } else {
            vFilters += "setpts=(PTS-STARTPTS)/${f(speed, 5)}"
            vFilters += "tpad=stop_mode=clone:stop_duration=1.0,trim=duration=${f(sub.targetDurSec)}"
        }
        vFilters += "fps=${f(fps)}"
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error",
            "-ss", f(sub.ogStartSec.coerceAtLeast(0.0)),
            "-t", f(max(0.15, sub.ogEndSec - sub.ogStartSec + 0.15)),
            "-i", src.path,
        ) + framedVideoArgs(src, shot, cfg, vFilters, listOf("format=yuv420p", "setsar=1")) + listOf(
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
        frames: Int? = null,
    ): List<String> {
        val fps = cfg.fps.coerceIn(12.0, 60.0)
        val shotDur = max(0.04, shot.refDurationSec)
        val eff = listOf("setpts=PTS-STARTPTS") + buildEffectFilters(shot.effects, shotDur) + listOf(
            "fps=${f(fps)}",
            "tpad=stop_mode=clone:stop_duration=1.0",
            "format=yuv420p",
            "setsar=1",
        )
        return listOf(
            "-y", "-hide_banner", "-loglevel", "error",
            "-f", "concat", "-safe", "0", "-i", concatListPath,
            "-an",
            "-vf", eff.joinToString(","),
        ) + (if (frames != null) listOf("-frames:v", frames.toString()) else listOf("-t", f(shotDur))) + listOf(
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
