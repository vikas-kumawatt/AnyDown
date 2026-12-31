package com.anydown.downloader.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ContrastTest {

    /** As the accessibility guidelines work it out. */
    private fun contrast(a: Color, b: Color): Double {
        fun light(c: Color): Double {
            fun part(v: Float) = if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            return 0.2126 * part(c.red) + 0.7152 * part(c.green) + 0.0722 * part(c.blue)
        }
        return (max(light(a), light(b)) + 0.05) / (min(light(a), light(b)) + 0.05)
    }

    private val surfaces = listOf(Palette.base, Palette.surface, Palette.surfaceRaised)

    @Test
    fun `all text can be read on everything it's put on`() {
        for (text in listOf(Palette.text, Palette.textSecondary, Palette.textTertiary, Palette.danger)) {
            for (surface in surfaces) assertTrue("$text on $surface: ${contrast(text, surface)}", contrast(text, surface) >= 4.5)
        }
    }

    @Test
    fun `an edge that says something can be seen`() {
        for (surface in surfaces) assertTrue("${contrast(Palette.borderStrong, surface)}", contrast(Palette.borderStrong, surface) >= 3)
    }
}
