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
}
