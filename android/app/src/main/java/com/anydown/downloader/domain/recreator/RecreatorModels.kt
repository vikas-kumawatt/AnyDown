package com.anydown.downloader.domain.recreator

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin data models for Meme Compilation Recreator.
 *
 * Mirrors references/edit_plan_schema.md so plans can be saved, inspected,
 * tweaked shot-by-shot in the Recreate tab, and re-rendered without re-matching.
 */
object RecreatorModels {

    enum class CropMode(val cliName: String, val label: String) {
        AUTO("auto", "Auto (Track + Zoom)"),
        CENTER("center", "Center Crop"),
        PAD("pad", "Fit (Black Bars)"),
        BLUR_PAD("blur_pad", "Fit (Blur Fill)");

        companion object {
            fun fromCli(name: String): CropMode = entries.firstOrNull { it.cliName == name } ?: AUTO
        }
    }

    enum class AudioMode(val cliName: String, val label: String) {
        REF("ref", "Keep Meme Audio"),
        OG("og", "Original Clip Audio"),
        NONE("none", "Silent");

        companion object {
            fun fromCli(name: String): AudioMode = entries.firstOrNull { it.cliName == name } ?: REF
        }
    }

    enum class QualityPreset(
        val label: String,
        val size: Int,
        val crf: Int,
        val x264Preset: String,
    ) {
        PHONE_FAST("Phone Fast (720p)", 720, 18, "veryfast"),
        BALANCED("Balanced (1080p)", 1080, 18, "fast"),
        MAX_QUALITY("Max Quality (1080p)", 1080, 14, "slow"),
    }

    enum class OutputAspect(
        val cliName: String,
        val label: String,
        val ratioW: Int,
        val ratioH: Int,
    ) {
        SQUARE("1:1", "1:1", 1, 1),
        PORTRAIT_4_5("4:5", "4:5", 4, 5),
        VERTICAL_9_16("9:16", "9:16", 9, 16),
        LANDSCAPE_16_9("16:9", "16:9", 16, 9),
        PORTRAIT_3_4("3:4", "3:4", 3, 4),
        CLASSIC_4_3("4:3", "4:3", 4, 3),
        PHOTO_3_2("3:2", "3:2", 3, 2);

        /** Compute exact even output pixel dimensions using [baseSize] as the short side. */
        fun dimensions(baseSize: Int): Pair<Int, Int> {
            val base = even(baseSize)
            return if (ratioW >= ratioH) {
                even(kotlin.math.round(base * ratioW.toDouble() / ratioH).toInt()) to base
            } else {
                base to even(kotlin.math.round(base * ratioH.toDouble() / ratioW).toInt())
            }
        }

        val ratio: Double get() = ratioW.toDouble() / ratioH

        companion object {
            fun fromCli(name: String): OutputAspect =
                entries.firstOrNull { it.cliName == name } ?: SQUARE
        }
    }

    data class ActiveBox(val x: Int, val y: Int, val w: Int, val h: Int) {
        fun toJson(): JSONObject = JSONObject()
            .put("x", x)
            .put("y", y)
            .put("w", w)
            .put("h", h)

        companion object {
            fun full(w: Int, h: Int) = ActiveBox(0, 0, w, h)
            fun fromJson(obj: JSONObject?): ActiveBox? = obj?.let {
                ActiveBox(it.optInt("x", 0), it.optInt("y", 0), it.optInt("w", 0), it.optInt("h", 0))
            }
        }
    }

    data class VideoMeta(
        val path: String,
        val width: Int,
        val height: Int,
        val fps: Double,
        val durationSec: Double,
        val hasAudio: Boolean,
        val audioCodec: String = "",
        val videoCodec: String = "",
        /** How long there's a picture for. The sound can go on for longer. */
        val pictureSec: Double = durationSec,
    )

    val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "bmp", "heic", "heif", "avif")

    fun isImageExtension(ext: String): Boolean = ext.lowercase().trimStart('.') in IMAGE_EXTENSIONS

    data class SourceMeta(
        val id: String,
        val displayName: String,
        val path: String,
        val width: Int,
        val height: Int,
        val fps: Double,
        val durationSec: Double,
        val hasAudio: Boolean,
        val activeBox: ActiveBox? = null,
        val isImage: Boolean = false,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("display_name", displayName)
            .put("path", path)
            .put("width", width)
            .put("height", height)
            .put("fps", fps)
            .put("duration", durationSec)
            .put("has_audio", hasAudio)
            .put("is_image", isImage)
            .apply { if (activeBox != null) put("active_box", activeBox.toJson()) }

        companion object {
            fun fromJson(o: JSONObject) = SourceMeta(
                id = o.getString("id"),
                displayName = o.optString("display_name"),
                path = o.getString("path"),
                width = o.getInt("width"),
                height = o.getInt("height"),
                fps = o.optDouble("fps", 30.0),
                durationSec = o.optDouble("duration", 0.0),
                hasAudio = o.optBoolean("has_audio"),
                activeBox = ActiveBox.fromJson(o.optJSONObject("active_box")),
                isImage = o.optBoolean("is_image"),
            )
        }
    }

    data class CropSpec(
        val centerXNorm: Double = 0.5,
        val centerYNorm: Double = 0.5,
        val zoom: Double = 1.0,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("center_x_norm", centerXNorm)
            .put("center_y_norm", centerYNorm)
            .put("zoom", zoom)

        companion object {
            fun fromJson(o: JSONObject?) = if (o == null) CropSpec() else CropSpec(
                o.optDouble("center_x_norm", 0.5), o.optDouble("center_y_norm", 0.5), o.optDouble("zoom", 1.0),
            )
        }
    }

    data class FadeSpec(
        val type: String = "none", // "none", "black", "white"
        val durationSec: Double = 0.0,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", type)
            .put("duration_sec", durationSec)
            .put("color", if (type == "white") "white" else "black")

        companion object {
            fun fromJson(o: JSONObject?) = if (o == null) FadeSpec() else FadeSpec(
                o.optString("type", "none"), o.optDouble("duration_sec", 0.0),
            )
        }
    }

    data class Rgb(val r: Int, val g: Int, val b: Int) {
        fun toJson(): JSONArray = JSONArray(listOf(r, g, b))

        companion object {
            fun fromJson(a: JSONArray?): Rgb? = if (a == null || a.length() < 3) null else Rgb(a.getInt(0), a.getInt(1), a.getInt(2))
        }
    }

    /** What a glitch does to the picture for a moment, from [atSec] into the shot. */
    data class GlitchLook(
        val atSec: Double,
        val durationSec: Double,
        /** With [bright], the only two colours left: this one up to a brightness of [split]. */
        val dark: Rgb? = null,
        val bright: Rgb? = null,
        val split: Int = 128,
        val upsideDown: Boolean = false,
        val torn: Boolean = false,
        /** Brightness, where 0 is black and 1 as it was. */
        val light: Double = 1.0,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("at_sec", atSec)
            .put("duration_sec", durationSec)
            .apply { if (dark != null) put("dark", dark.toJson()) }
            .apply { if (bright != null) put("bright", bright.toJson()) }
            .put("split", split)
            .put("upside_down", upsideDown)
            .put("torn", torn)
            .put("light", light)

        companion object {
            fun fromJson(o: JSONObject) = GlitchLook(
                o.getDouble("at_sec"), o.getDouble("duration_sec"), Rgb.fromJson(o.optJSONArray("dark")), Rgb.fromJson(o.optJSONArray("bright")),
                o.optInt("split", 128), o.optBoolean("upside_down"), o.optBoolean("torn"), o.optDouble("light", 1.0),
            )
        }
    }

    data class ShotEffects(
        val grayscale: Boolean = false,
        val sepia: Boolean = false,
        val brightness: Double = 0.0,
        val contrast: Double = 1.0,
        val saturation: Double = 1.0,
        val gamma: Double = 1.0,
        val tintRgb: Triple<Double, Double, Double> = Triple(1.0, 1.0, 1.0),
        val vignette: Double = 0.0,
        val fadeIn: FadeSpec = FadeSpec(),
        val fadeOut: FadeSpec = FadeSpec(),
        val glitch: List<GlitchLook> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("grayscale", grayscale)
            .put("sepia", sepia)
            .put("brightness", brightness)
            .put("contrast", contrast)
            .put("saturation", saturation)
            .put("gamma", gamma)
            .put("tint_rgb", JSONArray(listOf(tintRgb.first, tintRgb.second, tintRgb.third)))
            .put("vignette", vignette)
            .put("fade_in", fadeIn.toJson())
            .put("fade_out", fadeOut.toJson())
            .put("glitch", JSONArray().apply { glitch.forEach { put(it.toJson()) } })

        companion object {
            fun fromJson(o: JSONObject?): ShotEffects {
                if (o == null) return ShotEffects()
                val tint = o.optJSONArray("tint_rgb")
                return ShotEffects(
                    grayscale = o.optBoolean("grayscale"),
                    sepia = o.optBoolean("sepia"),
                    brightness = o.optDouble("brightness", 0.0),
                    contrast = o.optDouble("contrast", 1.0),
                    saturation = o.optDouble("saturation", 1.0),
                    gamma = o.optDouble("gamma", 1.0),
                    tintRgb = if (tint == null || tint.length() < 3) Triple(1.0, 1.0, 1.0)
                    else Triple(tint.getDouble(0), tint.getDouble(1), tint.getDouble(2)),
                    vignette = o.optDouble("vignette", 0.0),
                    fadeIn = FadeSpec.fromJson(o.optJSONObject("fade_in")),
                    fadeOut = FadeSpec.fromJson(o.optJSONObject("fade_out")),
                    glitch = o.optJSONArray("glitch").objects().map(GlitchLook::fromJson),
                )
            }
        }
    }

    data class FreezeSegment(
        val refOffsetSec: Double,
        val ogSec: Double,
        val durationSec: Double,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ref_offset_sec", refOffsetSec)
            .put("og_sec", ogSec)
            .put("duration_sec", durationSec)

        companion object {
            fun fromJson(o: JSONObject) = FreezeSegment(
                o.getDouble("ref_offset_sec"), o.getDouble("og_sec"), o.getDouble("duration_sec"),
            )
        }
    }

    data class ShotPlan(
        val id: Int,
        val refStartSec: Double,
        val refEndSec: Double,
        val sourceId: String,
        val ogStartSec: Double,
        val ogEndSec: Double,
        val speed: Double = 1.0,
        val reverse: Boolean = false,
        val flip: Boolean = false,
        val freezeSegments: List<FreezeSegment> = emptyList(),
        val crop: CropSpec = CropSpec(),
        val activeBox: ActiveBox? = null,
        val confidence: Double = 0.0,
        val matchMethod: String = "coarse_ncc",
        val effects: ShotEffects = ShotEffects(),
    ) {
        val refDurationSec: Double get() = (refEndSec - refStartSec).coerceAtLeast(0.04)

        /**
         * This shot from a new start or speed, taking exactly as much of the
         * original as it needs. Changing one without the other left a sped-up
         * clip too short, and the render filled the rest with a frozen frame.
         */
        fun retimed(startSec: Double = ogStartSec, speed: Double = this.speed): ShotPlan {
            val start = startSec.coerceAtLeast(0.0)
            return copy(ogStartSec = start, ogEndSec = start + refDurationSec * speed, speed = speed)
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("ref_start_sec", refStartSec)
            .put("ref_end_sec", refEndSec)
            .put("ref_duration_sec", refDurationSec)
            .put("source_id", sourceId)
            .put("og_start_sec", ogStartSec)
            .put("og_end_sec", ogEndSec)
            .put("speed", speed)
            .put("reverse", reverse)
            .put("flip", flip)
            .put("freeze_segments", JSONArray().apply { freezeSegments.forEach { put(it.toJson()) } })
            .put("crop", crop.toJson())
            .apply { if (activeBox != null) put("active_box", activeBox.toJson()) }
            .put("confidence", confidence)
            .put("match_method", matchMethod)
            .put("effects", effects.toJson())

        /** Nothing in the originals looks like this shot; the source and time are a guess. */
        val isMissing: Boolean get() = matchMethod == NOT_FOUND

        /** Shows none of the originals, on purpose or not. */
        val isBlank: Boolean get() = isMissing || matchMethod == BLACK

        /** Worth no second look. A different crop never lines up exactly with the reference, however sure the match. */
        val isGoodMatch: Boolean get() = confidence >= GOOD_MATCH && matchMethod != PART_FOUND

        companion object {
            const val NOT_FOUND = "not_found"

            /** The reference is black here too. */
            const val BLACK = "black"

            /** Found, but the original shows less of the scene than the reference does. */
            const val PART_FOUND = "part_matched"

            /** An effect the edit made, put on the scene before it. */
            const val GLITCH = "glitch"

            /** From here up, a match can be taken as right without a second look. */
            const val GOOD_MATCH = 0.8

            fun fromJson(o: JSONObject) = ShotPlan(
                id = o.getInt("id"),
                refStartSec = o.getDouble("ref_start_sec"),
                refEndSec = o.getDouble("ref_end_sec"),
                sourceId = o.getString("source_id"),
                ogStartSec = o.getDouble("og_start_sec"),
                ogEndSec = o.getDouble("og_end_sec"),
                speed = o.optDouble("speed", 1.0),
                reverse = o.optBoolean("reverse"),
                flip = o.optBoolean("flip"),
                freezeSegments = o.optJSONArray("freeze_segments").objects().map(FreezeSegment::fromJson),
                crop = CropSpec.fromJson(o.optJSONObject("crop")),
                activeBox = ActiveBox.fromJson(o.optJSONObject("active_box")),
                confidence = o.optDouble("confidence", 0.0),
                matchMethod = o.optString("match_method", "coarse_ncc"),
                effects = ShotEffects.fromJson(o.optJSONObject("effects")),
            )
        }
    }

    data class RenderConfig(
        val size: Int = 1080,
        val aspect: OutputAspect = OutputAspect.SQUARE,
        val fps: Double = 30.0,
        val cropMode: CropMode = CropMode.AUTO,
        val audioMode: AudioMode = AudioMode.REF,
        val crf: Int = 14,
        val preset: String = "slow",
    ) {
        val outWidth: Int get() = aspect.dimensions(size).first
        val outHeight: Int get() = aspect.dimensions(size).second

        fun toJson(): JSONObject = JSONObject()
            .put("size", even(size))
            .put("aspect_ratio", aspect.cliName)
            .put("width", outWidth)
            .put("height", outHeight)
            .put("fps", fps)
            .put("crop_mode", cropMode.cliName)
            .put("audio_mode", audioMode.cliName)
            .put("crf", crf)
            .put("preset", preset)

        companion object {
            fun fromJson(o: JSONObject) = RenderConfig(
                size = o.optInt("size", 1080),
                aspect = OutputAspect.fromCli(o.optString("aspect_ratio")),
                fps = o.optDouble("fps", 30.0),
                cropMode = CropMode.fromCli(o.optString("crop_mode")),
                audioMode = AudioMode.fromCli(o.optString("audio_mode")),
                crf = o.optInt("crf", 14),
                preset = o.optString("preset", "slow"),
            )
        }
    }

    data class EditPlan(
        val refPath: String,
        val refWidth: Int,
        val refHeight: Int,
        val refFps: Double,
        val refDurationSec: Double,
        val refHasAudio: Boolean,
        val refAudioCodec: String,
        val refActiveBox: ActiveBox,
        val textMaskRatio: Double,
        val sources: List<SourceMeta>,
        val render: RenderConfig,
        val shots: List<ShotPlan>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("version", 1)
            .put(
                "reference",
                JSONObject()
                    .put("path", refPath)
                    .put("width", refWidth)
                    .put("height", refHeight)
                    .put("fps", refFps)
                    .put("duration", refDurationSec)
                    .put("has_audio", refHasAudio)
                    .put("audio_codec", refAudioCodec)
                    .put("active_box", refActiveBox.toJson())
                    .put("text_mask_ratio", textMaskRatio),
            )
            .put("sources", JSONArray().apply { sources.forEach { put(it.toJson()) } })
            .put("render", render.toJson())
            .put("shots", JSONArray().apply { shots.forEach { put(it.toJson()) } })

        companion object {
            /** Throws JSONException when the plan is damaged or incomplete. */
            fun fromJson(o: JSONObject): EditPlan {
                val ref = o.getJSONObject("reference")
                val width = ref.getInt("width")
                val height = ref.getInt("height")
                return EditPlan(
                    refPath = ref.getString("path"),
                    refWidth = width,
                    refHeight = height,
                    refFps = ref.optDouble("fps", 30.0),
                    refDurationSec = ref.getDouble("duration"),
                    refHasAudio = ref.optBoolean("has_audio"),
                    refAudioCodec = ref.optString("audio_codec"),
                    refActiveBox = ActiveBox.fromJson(ref.optJSONObject("active_box"))
                        ?: ActiveBox.full(width, height),
                    textMaskRatio = ref.optDouble("text_mask_ratio", 0.0),
                    sources = o.getJSONArray("sources").objects().map(SourceMeta::fromJson),
                    render = RenderConfig.fromJson(o.getJSONObject("render")),
                    shots = o.getJSONArray("shots").objects().map(ShotPlan::fromJson),
                )
            }
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else List(length()) { getJSONObject(it) }

    fun even(n: Int): Int = (n - (n % 2)).coerceAtLeast(2)

    /** Raw decoded RGB24 frame buffer (width * height * 3 bytes). */
    class RgbFrame(val width: Int, val height: Int, val data: ByteArray) {
        fun r(x: Int, y: Int): Int = data[(y * width + x) * 3].toInt() and 0xFF
        fun g(x: Int, y: Int): Int = data[(y * width + x) * 3 + 1].toInt() and 0xFF
        fun b(x: Int, y: Int): Int = data[(y * width + x) * 3 + 2].toInt() and 0xFF
        fun luma(x: Int, y: Int): Float {
            val i = (y * width + x) * 3
            val rv = data[i].toInt() and 0xFF
            val gv = data[i + 1].toInt() and 0xFF
            val bv = data[i + 2].toInt() and 0xFF
            return 0.299f * rv + 0.587f * gv + 0.114f * bv
        }
    }
}
