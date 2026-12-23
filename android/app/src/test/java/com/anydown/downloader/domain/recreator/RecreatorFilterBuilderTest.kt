package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecreatorFilterBuilderTest {

    @Test
    fun `squareCropExpr strips cinemascope bars and keeps exact 1 to 1`() {
        val expr = RecreatorFilterBuilder.squareCropExpr(
            ogW = 1920,
            ogH = 1080,
            cxNorm = 0.5,
            cyNorm = 0.5,
            flip = false,
            mode = CropMode.AUTO,
            size = 1080,
            activeBox = ActiveBox(0, 136, 1920, 808),
            zoom = 1.0,
        )
        assertEquals("crop=808:808:556:136,scale=1080:1080:flags=lanczos,setsar=1", expr)
    }

    @Test
    fun `squareCropExpr mirrors horizontal crop offset when flipped`() {
        val expr = RecreatorFilterBuilder.squareCropExpr(
            ogW = 1920,
            ogH = 1080,
            cxNorm = 0.25,
            cyNorm = 0.5,
            flip = true,
            mode = CropMode.AUTO,
            size = 720,
            activeBox = ActiveBox(0, 0, 1920, 1080),
            zoom = 1.0,
        )
        // Flipped cx = 0.75 * 1920 = 1440, side = 1080 -> x = 1440 - 540 = 900 -> clamped max 840
        assertEquals("crop=1080:1080:840:0,scale=720:720:flags=lanczos,setsar=1", expr)
    }

    @Test
    fun `squareCropExpr honors zoom in auto mode`() {
        val expr = RecreatorFilterBuilder.squareCropExpr(
            ogW = 1920,
            ogH = 1080,
            cxNorm = 0.5,
            cyNorm = 0.5,
            flip = false,
            mode = CropMode.AUTO,
            size = 1080,
            activeBox = ActiveBox(0, 0, 1920, 1080),
            zoom = 1.5,
        )
        assertEquals("crop=720:720:600:180,scale=1080:1080:flags=lanczos,setsar=1", expr)
    }

    @Test
    fun `atempoChain chains factors outside 0_5 to 2_0`() {
        assertEquals("atempo=2.0,atempo=1.5000", RecreatorFilterBuilder.atempoChain(3.0))
        assertEquals("atempo=0.5,atempo=0.5000", RecreatorFilterBuilder.atempoChain(0.25))
    }

    @Test
    fun `buildEffectFilters includes grayscale, eq, vignette and white flash`() {
        val filters = RecreatorFilterBuilder.buildEffectFilters(
            ShotEffects(
                grayscale = true,
                contrast = 1.25,
                brightness = 0.05,
                vignette = 0.4,
                fadeIn = FadeSpec("white", 0.2),
            ),
            shotDurSec = 2.0,
        )
        assertTrue(filters.contains("hue=s=0"))
        assertTrue(filters.any { it.startsWith("eq=contrast=1.250:brightness=0.050") })
        assertTrue(filters.any { it.startsWith("vignette=angle=0.400") })
        assertTrue(filters.any { it.startsWith("fade=t=in:st=0:d=0.200:color=white") })
    }

    @Test
    fun `buildMuxArgs stream-copies AAC reference audio losslessly`() {
        val args = RecreatorFilterBuilder.buildMuxArgs(
            videoOnlyPath = "v.mp4",
            refPath = "ref.mp4",
            refHasAudio = true,
            refAudioCodec = "aac",
            audioMode = AudioMode.REF,
            outputPath = "out.mp4",
        )
        assertTrue(args.contains("-c:a"))
        assertEquals("copy", args[args.indexOf("-c:a") + 1])
    }
}
