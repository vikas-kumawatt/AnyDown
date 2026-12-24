package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class GradeFitTest {

    /** Mostly dark and brown, like a scene lit by a lamp. */
    private val original = RgbFrame(
        96, 56,
        ByteArray(96 * 56 * 3) { i ->
            val x = i / 3 % 96
            val y = i / 3 / 96
            val l = 55 + 40 * sin(x / 9.0) + 25 * sin(y / 6.0 + x / 20.0)
            (l * doubleArrayOf(1.2, 0.85, 0.5 + x / 300.0)[i % 3]).toInt().coerceIn(0, 255).toByte()
        },
    )

    private fun changed(change: (r: Double, g: Double, b: Double) -> List<Double>) = RgbFrame(
        96, 56,
        ByteArray(96 * 56 * 3).also { out ->
            for (y in 0 until 56) for (x in 0 until 96) {
                val c = change(original.r(x, y) / 255.0, original.g(x, y) / 255.0, original.b(x, y) / 255.0)
                for (k in 0..2) out[(y * 96 + x) * 3 + k] = (c[k] * 255).toInt().coerceIn(0, 255).toByte()
            }
        },
    )

    private fun fit(ref: RgbFrame): ShotEffects = GradeFit.fit(listOf(ref to original), BooleanArray(96 * 56))

    @Test
    fun `an unchanged clip is left alone, brown or not`() {
        assertEquals(ShotEffects(), fit(original))
    }

    @Test
    fun `more contrast in a dark scene doesn't send it to black`() {
        // What ffmpeg's eq=contrast=1.3 does, in its own video levels.
        val ref = changed { r, g, b ->
            val y = 0.299 * r + 0.587 * g + 0.114 * b
            val lifted = (((16 + 219 * y) / 255 - 0.5) * 1.3 + 0.5 + 0.1) * 255 / 219 - 16.0 / 219
            listOf(r, g, b).map { it - y + lifted }
        }
        val effects = fit(ref)
        assertEquals(1.3, effects.contrast, 0.1)
        assertEquals(0.1, effects.brightness, 0.04)
        assertFalse(effects.sepia)
    }

    @Test
    fun `black and white and sepia are told apart`() {
        val gray = fit(changed { r, g, b -> (0.299 * r + 0.587 * g + 0.114 * b).let { listOf(it, it, it) } })
        assertTrue("$gray", gray.grayscale)
        val sepia = fit(
            changed { r, g, b ->
                listOf(
                    .393 * r + .769 * g + .189 * b, .349 * r + .686 * g + .168 * b, .272 * r + .534 * g + .131 * b,
                )
            },
        )
        assertTrue("$sepia", sepia.sepia)
    }

    @Test
    fun `a different picture gets no grade`() {
        val other = RgbFrame(96, 56, ByteArray(96 * 56 * 3) { i -> ((i / 3 % 96) * 7 % 200 + (i / 3 / 96) * 3 % 50).toByte() })
        assertEquals(ShotEffects(), fit(other))
    }
}
