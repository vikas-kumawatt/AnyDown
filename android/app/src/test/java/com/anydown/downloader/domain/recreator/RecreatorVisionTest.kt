package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RecreatorVisionTest {

    private fun makePatternFrame(w: Int, h: Int, seed: Int): RgbFrame {
        val rng = Random(seed)
        val data = ByteArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = (y * w + x) * 3
                val r = ((x * 5 + y * 2 + rng.nextInt(30)) % 255).toByte()
                val g = ((x * 2 + y * 7 + rng.nextInt(30)) % 255).toByte()
                val b = ((255 - x * 3 + y * 4 + rng.nextInt(30)) % 255).toByte()
                data[i] = r
                data[i + 1] = g
                data[i + 2] = b
            }
        }
        return RgbFrame(w, h, data)
    }

    @Test
    fun `detectActiveBox strips static white meme header banner`() {
        val sw = 80
        val sh = 120
        val rng = Random(7)
        val frames = List(8) {
            val d = ByteArray(sw * sh * 3)
            for (y in 0 until 24) {
                for (x in 0 until sw) {
                    val i = (y * sw + x) * 3
                    d[i] = 250.toByte(); d[i + 1] = 250.toByte(); d[i + 2] = 250.toByte()
                }
            }
            for (y in 24 until sh) {
                for (x in 0 until sw) {
                    val i = (y * sw + x) * 3
                    d[i] = rng.nextInt(20, 220).toByte()
                    d[i + 1] = rng.nextInt(20, 220).toByte()
                    d[i + 2] = rng.nextInt(20, 220).toByte()
                }
            }
            RgbFrame(sw, sh, d)
        }
        val box = RecreatorVision.detectActiveBox(frames, 400, 600)
        assertTrue("Expected white header trimmed, got $box", box.y in 100..140)
    }

    private fun makeSimMatrix(nRef: Int, nOg: Int, refTimes: DoubleArray, ogTimes: DoubleArray, mapFn: (Double) -> Double): Array<FloatArray> =
        Array(nRef) { i ->
            val target = mapFn(refTimes[i])
            FloatArray(nOg) { j ->
                val d = kotlin.math.abs(ogTimes[j] - target)
                (1.0 - d * 3.0).coerceIn(-0.2, 1.0).toFloat()
            }
        }

    @Test
    fun `fitTimingModel detects slow-mo 0_5x and fast-forward 2_0x`() {
        val nOg = 60
        val ogTimes = DoubleArray(nOg) { it * 0.1 }
        val refSlowTimes = DoubleArray(20) { it * 0.1 }
        val simSlow = makeSimMatrix(20, nOg, refSlowTimes, ogTimes) { r -> 1.0 + 0.5 * r }
        val slow = RecreatorVision.fitTimingModel(simSlow, refSlowTimes, ogTimes, BooleanArray(20) { true }, reverse = false, allowStatic = false)
        assertEquals(0.5, slow.speed, 0.06)
        assertTrue(slow.freezeSegments.isEmpty())

        val refFastTimes = DoubleArray(16) { it * 0.1 }
        val simFast = makeSimMatrix(16, nOg, refFastTimes, ogTimes) { r -> 1.0 + 2.0 * r }
        val fast = RecreatorVision.fitTimingModel(simFast, refFastTimes, ogTimes, BooleanArray(16) { true }, reverse = false, allowStatic = false)
        assertEquals(2.0, fast.speed, 0.08)
        assertTrue(fast.freezeSegments.isEmpty())
    }

    @Test
    fun `fitTimingModel detects reverse playback`() {
        val nOg = 50
        val ogTimes = DoubleArray(nOg) { it * 0.1 }
        val refTimes = DoubleArray(18) { it * 0.1 }
        val sim = makeSimMatrix(18, nOg, refTimes, ogTimes) { r -> 3.0 - 1.0 * r }
        val fwd = RecreatorVision.fitTimingModel(sim, refTimes, ogTimes, BooleanArray(18) { true }, reverse = false, allowStatic = false)
        val rev = RecreatorVision.fitTimingModel(sim, refTimes, ogTimes, BooleanArray(18) { true }, reverse = true, allowStatic = false)
        assertTrue("Expected reverse ($rev) to beat forward ($fwd)", rev.score > fwd.score + 0.2f)
        assertEquals(1.0, rev.speed, 0.06)
    }

    @Test
    fun `fitTimingModel DP detects mid-shot freeze frame plateau`() {
        val nOg = 50
        val ogTimes = DoubleArray(nOg) { it * 0.1 }
        val refTimes = DoubleArray(24) { it * 0.1 }
        val sim = makeSimMatrix(24, nOg, refTimes, ogTimes) { r ->
            when {
                r < 0.7 -> 1.0 + r
                r < 1.6 -> 1.7 // frozen for 0.9s
                else -> 1.7 + (r - 1.6)
            }
        }
        val model = RecreatorVision.fitTimingModel(sim, refTimes, ogTimes, BooleanArray(24) { true }, reverse = false, allowStatic = false)
        assertTrue("Expected freeze segment detected, got $model", model.freezeSegments.isNotEmpty())
        val fr = model.freezeSegments.first()
        assertTrue("Expected freeze duration ~0.8-1.0s, got $fr", fr.durationSec in 0.5..1.2)
    }

    @Test
    fun `pickInformativeIndices skips white flash frames`() {
        val flash = RgbFrame(40, 40, ByteArray(40 * 40 * 3) { 250.toByte() })
        val rich = makePatternFrame(40, 40, seed = 5)
        val idxs = RecreatorVision.pickInformativeIndices(listOf(flash, rich, rich, flash), k = 2)
        assertEquals(listOf(1, 2), idxs)
    }

    @Test
    fun `detectShotEffects detects white flash IN and black fade OUT against OG`() {
        val base = makePatternFrame(48, 48, seed = 3)
        val og = List(12) { base }
        val white = RgbFrame(48, 48, ByteArray(48 * 48 * 3) { 250.toByte() })
        val black = RgbFrame(48, 48, ByteArray(48 * 48 * 3) { 5.toByte() })
        val ref = listOf(white, white) + List(8) { base } + listOf(black, black)
        val eff = RecreatorVision.detectShotEffects(ref, og, BooleanArray(48 * 48), refFps = 10.0)
        assertEquals("white", eff.fadeIn.type)
        assertEquals("black", eff.fadeOut.type)
    }

    @Test
    fun `a dark scene fading out is told from one that just gets darker`() {
        val base = makePatternFrame(48, 48, seed = 3)
        fun lit(share: Double) = RgbFrame(48, 48, ByteArray(base.data.size) { ((base.data[it].toInt() and 0xFF) * 0.13 * share).toInt().toByte() })
        val fading = List(10) { lit(1.0) } + listOf(0.8, 0.6, 0.4, 0.2).map(::lit)
        val steady = List(14) { lit(1.0) }
        fun effects(ref: List<RgbFrame>, og: List<RgbFrame>) = RecreatorVision.detectShotEffects(ref, og, BooleanArray(48 * 48), refFps = 6.0)

        val out = effects(fading, steady).fadeOut
        assertEquals("black", out.type)
        assertEquals(4 / 6.0, out.durationSec, 0.01)
        assertEquals("none", effects(fading, steady).fadeIn.type)
        assertEquals("black", effects(fading.reversed(), steady).fadeIn.type)

        assertEquals("none", effects(fading, fading).fadeOut.type)
        // The first frame of the next shot, rather than a fade.
        assertEquals("none", effects(List(13) { lit(1.0) } + lit(0.1), steady).fadeOut.type)
        assertEquals("none", effects(List(11) { lit(1.0) } + List(3) { lit(0.1) }, steady).fadeOut.type)
    }

    @Test
    fun `fitTimingModel rejects false freeze on moving reference frames`() {
        val nOg = 50
        val ogTimes = DoubleArray(nOg) { it * 0.1 }
        val refTimes = DoubleArray(24) { it * 0.1 }
        // Even if simMat looks plateaued, real moving ref frames (motion=8.5) must NOT freeze!
        val sim = makeSimMatrix(24, nOg, refTimes, ogTimes) { r ->
            when {
                r < 0.7 -> 1.0 + r
                r < 1.6 -> 1.7
                else -> 1.7 + (r - 1.6)
            }
        }
        val moving = DoubleArray(24) { 8.5 }
        val model = RecreatorVision.fitTimingModel(
            simMat = sim,
            refTimes = refTimes,
            ogTimes = ogTimes,
            usableMask = BooleanArray(24) { true },
            reverse = false,
            allowStatic = false,
            refFrameMotion = moving,
        )
        assertTrue("Expected no false freeze on moving shot, got $model", model.freezeSegments.isEmpty())
    }

    @Test
    fun `fitTimingModel keeps 1_0x when another speed barely beats it`() {
        val nOg = 40
        val ogTimes = DoubleArray(nOg) { it * 0.1 }
        val refTimes = DoubleArray(16) { it * 0.1 }
        // Build a nearly flat matrix where 1.0x scores well and 0.5x is only +0.02 higher (noise)
        val sim = Array(16) { i ->
            FloatArray(nOg) { j ->
                val target1x = 1.0 + refTimes[i]
                val d1 = kotlin.math.abs(ogTimes[j] - target1x)
                val targetHalf = 1.0 + 0.5 * refTimes[i]
                val dHalf = kotlin.math.abs(ogTimes[j] - targetHalf)
                val s1 = if (d1 < 0.08) 0.80f else 0.30f
                val sHalf = if (dHalf < 0.08) 0.82f else 0.30f
                maxOf(s1, sHalf)
            }
        }
        val model = RecreatorVision.fitTimingModel(
            simMat = sim,
            refTimes = refTimes,
            ogTimes = ogTimes,
            usableMask = BooleanArray(16) { true },
            reverse = false,
            allowStatic = false,
        )
        assertEquals("Expected 1.0x preserved within noise margin", 1.0, model.speed, 0.01)
    }

}
