package com.anydown.downloader.domain

import com.anydown.downloader.domain.FormatPlanner.Kind
import com.anydown.downloader.domain.FormatPlanner.RawFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QualityPrefTest {

    private fun options(vararg heights: Int) = FormatPlanner.withMp3(
        FormatPlanner.plan(
            heights.map { RawFormat("v$it", "mp4", it, "avc1", "none", 1000L * it, 100.0) } +
                RawFormat("140", "m4a", null, "none", "mp4a", 3_000, 129.0),
            60.0,
        ),
        canConvert = true,
    )

    @Test
    fun `stays within the chosen size`() {
        val options = options(1080, 720, 360)
        assertEquals(720, QualityPref.P720.pick(options)?.height)
        assertEquals(360, QualityPref.P480.pick(options)?.height)
        assertEquals(Kind.BEST, QualityPref.BEST.pick(options)?.kind)
        // Nothing that small: the smallest there is, not the largest.
        assertEquals(720, QualityPref.P480.pick(options(1080, 720))?.height)
        assertNull(QualityPref.P720.pick(emptyList()))
    }

    @Test
    fun `mp3 is offered once, only where it can be made`() {
        val options = options(720)
        val mp3 = QualityPref.MP3.pick(options)!!
        assertEquals("mp3", mp3.audioFormat)
        assertEquals(options, FormatPlanner.withMp3(options, canConvert = true))
        val plain = FormatPlanner.plan(listOf(RawFormat("1", "mp4", 720, "avc1", "mp4a", 1, 1.0)), 1.0)
        assertEquals(plain, FormatPlanner.withMp3(plain, canConvert = false))
        // Without ffmpeg the preference still gets audio, or failing that a file.
        assertEquals(plain.first(), QualityPref.MP3.pick(plain))
    }

    @Test
    fun `nothing to convert in a photo`() {
        val photos = FormatPlanner.plan(listOf(RawFormat("1", "jpg", 1080, "none", "none", 1, null)), null)
        assertEquals(photos, FormatPlanner.withMp3(photos, canConvert = true))
    }
}
