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

    @Test
    fun `buildFreezePlan splits shot into moving freeze moving sub-clips`() {
        val shot = RecreatorModels.ShotPlan(
            id = 4,
            refStartSec = 8.0,
            refEndSec = 10.2,
            sourceId = "og_0",
            ogStartSec = 4.5,
            ogEndSec = 5.9,
            speed = 1.0,
            freezeSegments = listOf(RecreatorModels.FreezeSegment(refOffsetSec = 0.6, ogSec = 5.1, durationSec = 0.8)),
        )
        val parts = RecreatorFilterBuilder.buildFreezePlan(shot, ogTotalDurSec = 20.0)
        assertEquals(3, parts.size)
        assertEquals(false, parts[0].isFreeze)
        assertEquals(true, parts[1].isFreeze)
        assertEquals(false, parts[2].isFreeze)
        assertEquals(0.8, parts[1].targetDurSec, 0.01)

        val src = RecreatorModels.SourceMeta("og_0", "og.mp4", "/tmp/og.mp4", 1280, 720, 30.0, 20.0, false)
        val cfg = RecreatorModels.RenderConfig(size = 720, fps = 30.0)
        val subArgs = RecreatorFilterBuilder.buildFreezeSubClipArgs(src, shot, cfg, parts[1], "/tmp/sub.mp4")
        assertTrue(subArgs.any { it.contains("tpad=stop_mode=clone") })
        val catArgs = RecreatorFilterBuilder.buildFreezeConcatArgs("/tmp/list.txt", shot, cfg, "/tmp/seg.mp4")
        assertTrue(catArgs.contains("concat"))
        assertTrue(catArgs.contains("-t"))
    }

    @Test
    fun `buildShotArgs loops still image cleanly without seeking or audio`() {
        val imgSrc = RecreatorModels.SourceMeta(
            id = "og_0",
            displayName = "still.jpg",
            path = "/tmp/og_0.jpg",
            width = 1080,
            height = 1080,
            fps = 30.0,
            durationSec = 0.0,
            hasAudio = true, // even if mistakenly true, images must never map audio
            isImage = true,
        )
        assertTrue(imgSrc.isImage)
        assertTrue(RecreatorModels.isImageExtension("JPG"))
        assertTrue(RecreatorModels.isImageExtension("webp"))
        assertTrue(!RecreatorModels.isImageExtension("mp4"))

        val shot = RecreatorModels.ShotPlan(
            id = 0,
            refStartSec = 0.0,
            refEndSec = 2.7,
            sourceId = "og_0",
            ogStartSec = 0.0,
            ogEndSec = 2.7,
            speed = 1.5,
            reverse = true,
        )
        val cfg = RecreatorModels.RenderConfig(
            size = 1080,
            fps = 30.0,
            cropMode = CropMode.AUTO,
            audioMode = AudioMode.OG,
        )
        val args = RecreatorFilterBuilder.buildShotArgs(imgSrc, shot, cfg, "/tmp/seg_000.mp4")
        assertTrue("Expected -loop 1 for image source: $args", args.contains("-loop") && args[args.indexOf("-loop") + 1] == "1")
        assertTrue("Expected no -ss for image source: $args", !args.contains("-ss"))
        assertTrue("Expected -an for image source: $args", args.contains("-an"))
        val vf = args[args.indexOf("-vf") + 1]
        assertTrue("Expected no reverse in image vf: $vf", !vf.contains("reverse"))
        assertTrue("Expected no tpad in image vf: $vf", !vf.contains("tpad"))
        assertTrue("Expected trim=duration in image vf: $vf", vf.contains("trim=duration=2.7000"))

        val blurArgs = RecreatorFilterBuilder.buildShotArgs(
            imgSrc, shot, cfg.copy(cropMode = CropMode.BLUR_PAD), "/tmp/seg_000_b.mp4",
        )
        val fc = blurArgs[blurArgs.indexOf("-filter_complex") + 1]
        assertTrue("Expected clean [0:v]split=2 prefix: $fc", fc.startsWith("[0:v]split=2[bg0][fg0];"))
        assertTrue("Expected -an in blur_pad image args: $blurArgs", blurArgs.contains("-an"))
    }
}
