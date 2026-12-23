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
    fun `detectShotActiveBox trims letterbox bars on mixed-ratio shot`() {
        val sw = 80
        val sh = 120
        val rng = Random(42)
        val frames = List(8) {
            val d = ByteArray(sw * sh * 3)
            for (y in 20 until 100) {
                for (x in 0 until sw) {
                    val i = (y * sw + x) * 3
                    d[i] = rng.nextInt(40, 220).toByte()
                    d[i + 1] = rng.nextInt(40, 220).toByte()
                    d[i + 2] = rng.nextInt(40, 220).toByte()
                }
            }
            RgbFrame(sw, sh, d)
        }
        val box = RecreatorVision.detectShotActiveBox(frames, ActiveBox(0, 0, 720, 1280))
        assertTrue("Expected top bar trimmed, got $box", box.y in 180..250)
        assertTrue("Expected bottom bar trimmed, got $box", box.h in 800..900)
        assertEquals(720, box.w)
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

    @Test
    fun `matchTemplateMultiZoom finds horizontally flipped crop`() {
        val og = makePatternFrame(120, 72, seed = 9)
        val crop = RecreatorVision.crop(og, ActiveBox(24, 6, 60, 60))
        val flipped = RecreatorVision.flipHorizontal(crop)
        val res = RecreatorVision.matchTemplateMultiZoom(
            refFrame = flipped,
            mask = BooleanArray(flipped.width * flipped.height),
            ogFrame = og,
            scales = doubleArrayOf(1.0, 0.83),
        )
        assertTrue("Expected flipped=true, got $res", res.flipped)
        assertTrue("Expected strong NCC score > 0.75, got $res", res.score > 0.75f)
    }

    @Test
    fun `detectShots splits hard cut cleanly`() {
        val a = makePatternFrame(40, 40, seed = 1)
        val bData = ByteArray(40 * 40 * 3) { 230.toByte() }
        val b = RgbFrame(40, 40, bData)
        val frames = List(6) { a } + List(6) { b }
        val shots = RecreatorVision.detectShots(frames, fps = 6.0, mask = BooleanArray(40 * 40), minShotSec = 0.25)
        assertEquals(2, shots.size)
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
    fun `makeMaskedWeightedPair ignores masked meme text region`() {
        val og = makePatternFrame(48, 48, seed = 11)
        val withTextData = og.data.copyOf()
        val mask = BooleanArray(48 * 48)
        for (y in 0 until 12) for (x in 0 until 48) {
            mask[y * 48 + x] = true
            val i = (y * 48 + x) * 3
            withTextData[i] = 255.toByte(); withTextData[i + 1] = 0; withTextData[i + 2] = 0
        }
        val withText = RgbFrame(48, 48, withTextData)
        val sim = RecreatorVision.makeMaskedWeightedPair(withText, og, mask = mask, size = 32)
        assertTrue("Expected high masked similarity > 0.90, got $sim", sim > 0.90f)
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

    @Test
    fun `matchTemplateMultiZoom keeps zoom 1_0 when landscape ref is wider than square OG`() {
        val og = makePatternFrame(144, 144, seed = 21)
        // Crop a wider 1.23:1 slice centered vertically at y=60 (like Shot 1 in AnyDown v1.9.1 bug report)
        val wideRef = RecreatorVision.crop(og, ActiveBox(0, 12, 144, 117))
        val res = RecreatorVision.matchTemplateMultiZoom(
            refFrame = wideRef,
            mask = BooleanArray(wideRef.width * wideRef.height),
            ogFrame = og,
            scales = doubleArrayOf(1.0, 0.83, 0.69, 0.57, 0.48),
        )
        assertEquals("Expected full-width zoom=1.0, got $res", 1.0, res.zoom, 0.02)
        assertTrue("Expected centered cxNorm ~0.5, got $res", res.cxNorm in 0.45..0.55)
        assertTrue("Expected cyNorm near 0.49, got $res", res.cyNorm in 0.42..0.56)
        assertTrue("Expected strong NCC > 0.85, got $res", res.score > 0.85f)
    }
}
