package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.FreezeSegment
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecreatorEditingTest {

    private val clip = SourceMeta("clip", "clip.mp4", "/c.mp4", 1920, 1080, 30.0, 60.0, true, ActiveBox(0, 0, 1920, 1080))
    private val photo = SourceMeta("photo", "p.jpg", "/p.jpg", 800, 600, 30.0, 0.0, false, isImage = true)

    private fun shot(id: Int, from: Double, to: Double, og: Double = 10.0) =
        ShotPlan(id, from, to, "clip", og, og + (to - from))

    private fun plan(vararg shots: ShotPlan) = EditPlan(
        refPath = "/ref.mp4", refWidth = 720, refHeight = 1280, refFps = 30.0, refDurationSec = 6.0,
        refHasAudio = true, refAudioCodec = "aac", refActiveBox = ActiveBox(0, 100, 720, 1080), textMaskRatio = 0.1,
        sources = listOf(clip, photo), render = RenderConfig(), shots = shots.toList(),
    )

    @Test
    fun `many short shots don't drift away from the audio`() {
        val shots = (0 until 30).map { shot(it, it * 0.51, (it + 1) * 0.51) }
        val total = RecreatorEditing.frameCounts(shots, 30.0).sum()
        assertEquals(30 * 0.51 * 30, total.toDouble(), 0.51)
    }

    @Test
    fun `scenes that flash by get one frame each`() {
        val flashes = (0 until 20).map { shot(it, 1 + it / 30.0, 1 + (it + 1) / 30.0) }
        val counts = RecreatorEditing.frameCounts(listOf(shot(99, 0.0, 1.0)) + flashes, 30.0)
        assertEquals(listOf(30) + List(20) { 1 }, counts)
    }

    @Test
    fun `a shot nobody found becomes manual once it's given a time`() {
        val missing = shot(0, 0.0, 2.0).copy(matchMethod = ShotPlan.NOT_FOUND)
        assertTrue(ShotPlan.fromJson(missing.toJson()).isMissing)
        assertFalse(RecreatorEditing.withStart(missing, 5.0, clip).isMissing)
        assertFalse(RecreatorEditing.withSource(missing, photo).isMissing)
        assertEquals("matched", RecreatorEditing.withStart(shot(0, 0.0, 2.0).copy(matchMethod = "matched"), 5.0, clip).matchMethod)
    }

    @Test
    fun `splitting a shot shows exactly the same frames`() {
        val moving = shot(0, 0.0, 2.0).retimed(speed = 2.0)
        val backwards = shot(0, 0.0, 2.0).copy(reverse = true)
        val frozen = shot(0, 0.0, 2.0).copy(freezeSegments = listOf(FreezeSegment(0.5, 10.5, 1.0)))
        for (original in listOf(moving, backwards, frozen)) {
            val halves = RecreatorEditing.split(plan(original), 0, 0.8).shots
            assertEquals(2, halves.size)
            assertEquals(original.refEndSec, halves[1].refEndSec, 1e-9)
            for (t in listOf(0.1, 0.4, 0.7, 0.9, 1.4, 1.9)) {
                val half = halves.first { t < it.refEndSec }
                assertEquals(
                    "$original at $t",
                    RecreatorEditing.ogTimeAt(original, t),
                    RecreatorEditing.ogTimeAt(half, t - half.refStartSec),
                    1e-6,
                )
            }
        }
    }

    @Test
    fun `split leaves enough on both sides and refuses tiny shots`() {
        val halves = RecreatorEditing.split(plan(shot(0, 0.0, 1.0)), 0, 0.0).shots
        assertEquals(0.2, halves[0].refDurationSec, 1e-9)
        val tiny = plan(shot(0, 0.0, 0.3))
        assertSame(tiny, RecreatorEditing.split(tiny, 0, 0.1))
    }

    @Test
    fun `a split shot gets an id nothing else has`() {
        val split = RecreatorEditing.split(plan(shot(0, 0.0, 2.0), shot(1, 2.0, 4.0)), 0, 1.0)
        assertEquals(3, split.shots.map { it.id }.toSet().size)
        assertEquals(listOf(0.0, 1.0, 2.0), split.shots.map { it.refStartSec })
    }

    @Test
    fun `joining undoes a split`() {
        val before = plan(shot(0, 0.0, 2.0), shot(1, 2.0, 4.0, og = 30.0))
        val after = RecreatorEditing.mergeWithNext(RecreatorEditing.split(before, 0, 0.7), 0)
        assertEquals(before.shots.map { it.refEndSec }, after.shots.map { it.refEndSec })
        assertEquals(12.0, after.shots[0].ogEndSec, 1e-9)
        // The last shot has nothing after it, and a removed one leaves a gap.
        assertFalse(RecreatorEditing.canMergeWithNext(before, 1))
        val gap = RecreatorEditing.delete(plan(shot(0, 0.0, 1.0), shot(1, 1.0, 2.0), shot(2, 2.0, 3.0)), 1)
        assertFalse(RecreatorEditing.canMergeWithNext(gap, 0))
    }

    @Test
    fun `removing a shot takes its audio out too`() {
        val left = RecreatorEditing.delete(plan(shot(0, 0.0, 1.0), shot(1, 1.0, 2.0), shot(2, 2.0, 6.0)), 1)
        val ranges = RecreatorEditing.refRanges(left.shots)
        assertEquals(listOf(0.0 to 1.0, 2.0 to 6.0), ranges)
        val args = RecreatorFilterBuilder.buildMuxArgs("v", "r", true, "aac", AudioMode.REF, "o", ranges, 6.0, lengthSec = 4.0)
        assertTrue(args.any { "concat=n=2:v=0:a=1" in it })
        // With every shot there the meme's audio is still copied untouched.
        val whole = RecreatorFilterBuilder.buildMuxArgs("v", "r", true, "aac", AudioMode.REF, "o", listOf(0.0 to 6.0), 6.0, lengthSec = 4.0)
        assertEquals("copy", whole[whole.indexOf("-c:a") + 1])
        val one = plan(shot(0, 0.0, 1.0))
        assertSame(one, RecreatorEditing.delete(one, 0))
    }

    @Test
    fun `moving the frame stops at the edges and follows the screen when flipped`() {
        val render = RenderConfig(aspect = OutputAspect.SQUARE, cropMode = CropMode.AUTO)
        var moved = shot(0, 0.0, 1.0)
        repeat(50) { moved = RecreatorEditing.nudged(moved, clip, render, 0.04, 0.04) }
        // A square from 16:9 shows 56% of the width, so its centre stops at 72%.
        assertEquals(1 - 0.5625 / 2, moved.crop.centerXNorm, 1e-6)
        // The full height is visible: nowhere to go.
        assertEquals(0.5, moved.crop.centerYNorm, 1e-6)
        val back = RecreatorEditing.nudged(moved, clip, render, -0.04, 0.0)
        assertTrue(back.crop.centerXNorm < moved.crop.centerXNorm)
        val flipped = RecreatorEditing.nudged(shot(0, 0.0, 1.0).copy(flip = true), clip, render, 0.04, 0.0)
        assertEquals(0.46, flipped.crop.centerXNorm, 1e-9)
    }

    @Test
    fun `changing the source starts over within its length`() {
        val busy = shot(0, 0.0, 2.0, og = 50.0).copy(speed = 2.0, reverse = true, crop = CropSpec(0.2, 0.2, 2.0))
        val still = RecreatorEditing.withSource(busy, photo)
        assertEquals(0.0, still.ogStartSec, 0.0)
        assertFalse(still.reverse)
        assertEquals(CropSpec(), still.crop)
        assertEquals("manual", still.matchMethod)
        val short = clip.copy(id = "short", durationSec = 5.0)
        assertEquals(4.9, RecreatorEditing.withSource(busy, short).ogStartSec, 1e-9)
        assertSame(busy, RecreatorEditing.withSource(busy, clip))
    }

    @Test
    fun `an exact start moves the freezes with it`() {
        val frozen = shot(0, 0.0, 2.0).copy(freezeSegments = listOf(FreezeSegment(0.5, 10.5, 1.0)))
        val moved = RecreatorEditing.withStart(frozen, 20.0, clip)
        assertEquals(20.5, moved.freezeSegments.single().ogSec, 1e-9)
        assertEquals(22.0, moved.ogEndSec, 1e-9)
        assertEquals(0.0, RecreatorEditing.withStart(frozen, -3.0, clip).ogStartSec, 0.0)
    }

    @Test
    fun `a saved plan reads back the same`() {
        val detailed = shot(3, 0.0, 2.0).copy(
            speed = 1.25, reverse = true, flip = true, confidence = 0.71, matchMethod = "manual",
            crop = CropSpec(0.3, 0.6, 1.7), activeBox = ActiveBox(1, 2, 3, 4),
            freezeSegments = listOf(FreezeSegment(0.5, 10.5, 1.0)),
            effects = ShotEffects(
                grayscale = true, brightness = 0.1, contrast = 1.2, tintRgb = Triple(1.1, 0.9, 1.0),
                vignette = 0.3, fadeIn = FadeSpec("white", 0.25), fadeOut = FadeSpec("black", 0.3),
            ),
        )
        val before = plan(detailed, shot(4, 2.0, 6.0)).copy(
            render = RenderConfig(720, OutputAspect.VERTICAL_9_16, 29.97, CropMode.BLUR_PAD, AudioMode.OG, 18, "fast"),
        )
        val text = before.toJson().toString()
        val after = EditPlan.fromJson(JSONObject(text))
        assertEquals(before, after)
        // "Edited since the last render" is decided by comparing this text.
        assertEquals(text, after.toJson().toString())
    }

    @Test
    fun `only a change to the shot itself makes it render again`() {
        fun key(shot: ShotPlan, cfg: RenderConfig = RenderConfig()) =
            RecreatorFilterBuilder.fingerprint(listOf(RecreatorFilterBuilder.buildShotArgs(clip, shot, cfg, "", 30)))
        val original = shot(0, 0.0, 1.0)
        // Its number, score and place in the meme don't show in the picture.
        assertEquals(key(original), key(original.copy(id = 9, confidence = 0.9)))
        assertEquals(key(original), key(original, RenderConfig(audioMode = AudioMode.OG)))
        assertNotEquals(key(original), key(original.copy(flip = true)))
        assertNotEquals(key(original), key(original, RenderConfig(size = 720)))
    }

    @Test
    fun `blur fill works on freeze frames`() {
        val frozen = shot(0, 0.0, 2.0).copy(freezeSegments = listOf(FreezeSegment(0.5, 10.5, 1.0)))
        val cfg = RenderConfig(cropMode = CropMode.BLUR_PAD)
        RecreatorFilterBuilder.buildFreezePlan(frozen, 60.0).forEach { part ->
            val args = RecreatorFilterBuilder.buildFreezeSubClipArgs(clip, frozen, cfg, part, "o")
            assertTrue(args.any { "boxblur" in it })
        }
    }

    @Test
    fun `sound is only taken from sources that have it`() {
        val args = RecreatorFilterBuilder.buildShotAudioArgs(clip, shot(0, 0.0, 1.0), 1.0, "o.wav")!!
        assertTrue(args.any { "apad" in it })
        assertNull(RecreatorFilterBuilder.buildShotAudioArgs(photo, shot(0, 0.0, 1.0), 1.0, "o.wav"))
        assertNull(RecreatorFilterBuilder.buildShotAudioArgs(clip.copy(hasAudio = false), shot(0, 0.0, 1.0), 1.0, "o"))
    }

    @Test
    fun `times read the way people write them`() {
        assertEquals(75.5, Timecode.parse("1:15.5")!!, 1e-9)
        assertEquals(75.5, Timecode.parse(" 75,5 ")!!, 1e-9)
        assertEquals(3723.0, Timecode.parse("1:02:03")!!, 1e-9)
        for (bad in listOf("", "abc", "1:75", "-3", "1:2:3:4", "1:", ":5")) assertNull(bad, Timecode.parse(bad))
        assertEquals("1:00.0", Timecode.format(59.96))
        assertEquals("1:02:03.0", Timecode.format(3723.0))
        assertEquals("0:05.3", Timecode.format(5.3))
    }
}
