package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.GlitchLook
import com.anydown.downloader.domain.recreator.RecreatorModels.Rgb
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class GlitchTest {

    private val w = 96
    private val h = 72

    private fun frame(colour: (x: Int, y: Int) -> Triple<Int, Int, Int>) = RgbFrame(w, h, ByteArray(w * h * 3).also { data ->
        for (y in 0 until h) for (x in 0 until w) {
            val c = colour(x, y).toList()
            for (k in 0..2) data[(y * w + x) * 3 + k] = c[k].coerceIn(0, 255).toByte()
        }
    })

    /** Bright sky over dark ground. */
    private fun scene(seed: Int, x: Int, y: Int): Triple<Int, Int, Int> {
        val l = 190 - y * 2 + (22 * sin(x * (0.2 + seed * 0.07)) * sin(y * 0.15 + seed)).toInt()
        return Triple(l + 10, l, l - 25)
    }

    private val before = frame { x, y -> scene(1, x, y) }
    private val after = frame { x, y -> scene(4, x, h - 1 - y) }
    private val black = frame { _, _ -> Triple(2, 2, 2) }
    private val green = frame { x, y -> if (y > 50 && x in 20..50) Triple(10, 30, 10) else Triple(80, 170, 80) }
    private val turned = frame { x, y -> scene(1, x, h - 1 - y) }

    private fun shot(id: Int, from: Int, to: Int, og: Double, isFound: Boolean = true) = ShotPlan(
        id, from / 30.0, to / 30.0, "og", og, og + (to - from) / 30.0, confidence = 0.9,
        matchMethod = if (isFound) "matched" else ShotPlan.NOT_FOUND, effects = ShotEffects(saturation = 0.4),
    )

    private fun fill(glitch: List<RgbFrame>, later: Int = 0, ogSec: Double = 60.0): List<ShotPlan> {
        val frames = List(30) { before } + glitch + List(30) { after }
        val end = 30 + glitch.size + later
        return Glitch.fill(
            listOf(shot(0, 0, 30, 5.0), shot(1, 30, end, 0.0, isFound = false), shot(2, end, frames.size, 20.0 + later / 30.0)),
            listOf(SourceMeta("og", "og.mp4", "/og.mp4", 1920, 1080, 30.0, ogSec, false)), frames, 30.0,
        ) { BooleanArray(w * h) }
    }

    @Test
    fun `a glitch is put on the scene before it, playing on`() {
        val (_, glitch, next) = fill(listOf(black, black, green, turned, black, green))

        assertEquals(ShotPlan.GLITCH, glitch.matchMethod)
        assertFalse(glitch.isMissing)
        assertEquals(6.0, glitch.ogStartSec, 1e-6)
        assertEquals(6.2, glitch.ogEndSec, 1e-6)
        assertEquals("The colours of the scene stay", 0.4, glitch.effects.saturation, 0.0)
        assertEquals(20.0, next.ogStartSec, 1e-6)

        val (dark, flat, upsideDown) = glitch.effects.glitch
        assertEquals(5, glitch.effects.glitch.size)
        assertEquals(0.0, dark.light, 0.0)
        assertEquals("Two black frames are one look", 2 / 30.0, dark.durationSec, 1e-6)
        assertEquals(2 / 30.0, flat.atSec, 1e-6)
        assertEquals(Rgb(80, 170, 80), flat.bright)
        assertEquals(Rgb(10, 30, 10), flat.dark)
        assertTrue(upsideDown.upsideDown)
        assertNull(upsideDown.bright)
    }

    @Test
    fun `the next scene starts where the glitch ends, even when it was found a little late`() {
        val (_, glitch, next) = fill(listOf(black, green, turned, black, green), later = 3)
        assertEquals(35 / 30.0, glitch.refEndSec, 1e-6)
        assertEquals(35 / 30.0, next.refStartSec, 1e-6)
        assertEquals(20.0, next.ogStartSec, 1e-6)
        assertEquals(5 / 30.0, glitch.effects.glitch.sumOf { it.durationSec }, 1e-6)
    }

    @Test
    fun `an original that ends with the scene still has footage for the glitch`() {
        val glitch = fill(listOf(black, green, turned, black, green, black), ogSec = 6.0)[1]
        assertEquals(5.8, glitch.ogStartSec, 1e-6)
        assertEquals(6.0, glitch.ogEndSec, 1e-6)
    }

    @Test
    fun `a short clip nobody found is no glitch`() {
        assertTrue(fill(List(8) { turned })[1].isMissing)
    }

    @Test
    fun `a long run of changing pictures is no glitch`() {
        assertTrue(fill(List(40) { if (it % 2 == 0) black else green })[1].isMissing)
    }

    @Test
    fun `looks survive being saved, and splitting the shot`() {
        val looks = listOf(GlitchLook(0.0, 0.2, light = 0.0), GlitchLook(0.2, 0.3, dark = Rgb(1, 2, 3), bright = Rgb(4, 5, 6), split = 90, torn = true))
        val shot = shot(0, 0, 15, 5.0).copy(effects = ShotEffects(glitch = looks))
        assertEquals(shot, ShotPlan.fromJson(shot.toJson()))

        val plan = RecreatorModels.EditPlan(
            refPath = "/r.mp4", refWidth = 720, refHeight = 1280, refFps = 30.0, refDurationSec = 0.5, refHasAudio = false, refAudioCodec = "",
            refActiveBox = RecreatorModels.ActiveBox(0, 0, 720, 1280), textMaskRatio = 0.0, sources = emptyList(),
            render = RecreatorModels.RenderConfig(), shots = listOf(shot),
        )
        val (first, second) = RecreatorEditing.split(plan, 0, 0.25).shots
        assertEquals(looks, first.effects.glitch)
        assertEquals(-0.05, second.effects.glitch.single().atSec, 1e-6)
    }

    @Test
    fun `each look lasts only as long as it should, and a preview shows just its own`() {
        val looks = listOf(GlitchLook(0.0, 0.1, light = 0.0), GlitchLook(0.1, 0.1, upsideDown = true, torn = true))
        val all = RecreatorFilterBuilder.buildGlitchFilters(looks)
        assertEquals("format=gbrp", all.first())
        assertTrue("$all", all[1].startsWith("lutrgb=") && all[1].endsWith(":enable='gte(t,-0.0040)*lt(t,0.0960)'"))
        assertEquals("vflip=enable='gte(t,0.0960)*lt(t,0.1960)'", all[2])
        assertTrue("$all", all[3].startsWith("geq="))

        val one = RecreatorFilterBuilder.buildGlitchFilters(looks, atSec = 0.15)
        assertEquals("vflip", one[1])
        assertFalse("$one", one.any { "enable" in it || "lutrgb" in it })
        assertEquals(emptyList<String>(), RecreatorFilterBuilder.buildGlitchFilters(emptyList()))
    }
}
