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
        assertEquals(720, QualityPref.P720.pick(options)?.quality)
        assertEquals(360, QualityPref.P480.pick(options)?.quality)
        assertEquals(Kind.BEST, QualityPref.BEST.pick(options)?.kind)
        // Nothing that small: the smallest there is, not the largest.
        assertEquals(720, QualityPref.P480.pick(options(1080, 720))?.quality)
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

    /** (width, height) of each video on offer. */
    private fun shaped(vararg sizes: Pair<Int, Int>) = FormatPlanner.plan(
        sizes.map { (w, h) -> RawFormat("${w}x$h", "mp4", h, "avc1", "mp4a", 1000L * h, 100.0, width = w) }, 60.0,
    )

    @Test
    fun `a video filmed upright goes by its shorter side`() {
        val upright = shaped(1080 to 1920, 720 to 1280, 480 to 854)
        assertEquals("p-1080x1920", QualityPref.P1080.pick(upright)?.id)
        assertEquals("p-720x1280", QualityPref.P720.pick(upright)?.id)
        assertEquals("p-480x854", QualityPref.P480.pick(upright)?.id)
        assertEquals(listOf("Best available", "1080p MP4", "720p MP4", "480p MP4"), upright.map { it.label })
    }

    @Test
    fun `square and wide videos are named as before`() {
        assertEquals("p-1080x1080", QualityPref.P1080.pick(shaped(1080 to 1080, 640 to 640))?.id)
        val wide = shaped(1920 to 1080, 1280 to 720)
        assertEquals("p-1280x720", QualityPref.P720.pick(wide)?.id)
        assertEquals("1080p MP4", wide[1].label)
    }
}
