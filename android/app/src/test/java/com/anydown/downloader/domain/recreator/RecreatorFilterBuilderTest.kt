package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.FadeSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
    fun `a shot that wasn't found is black and silent, never a guess`() {
        val source = RecreatorModels.SourceMeta("og", "og", "/og.mp4", 1920, 1080, 30.0, 60.0, true)
        val missing = RecreatorModels.ShotPlan(0, 0.0, 2.0, "og", 10.0, 12.0, matchMethod = RecreatorModels.ShotPlan.NOT_FOUND)
        val args = RecreatorFilterBuilder.buildShotArgs(source, missing, RecreatorModels.RenderConfig(), "/out.mp4", 60)
        assertTrue("$args", "/og.mp4" !in args && args.any { it.startsWith("color=c=black:s=1080x1080") })
        assertEquals("60", args[args.indexOf("-frames:v") + 1])
        assertEquals(null, RecreatorFilterBuilder.buildShotAudioArgs(source, missing, 2.0, "/out.wav"))
    }

    @Test
    fun `a shot says its frame rate, or the phone's ffmpeg drops a frame at every join`() {
        val source = RecreatorModels.SourceMeta("og", "og", "/og.mp4", 1920, 1080, 24.0, 60.0, true)
        val shot = RecreatorModels.ShotPlan(0, 0.0, 2.0, "og", 10.0, 12.0)
        val args = RecreatorFilterBuilder.buildShotArgs(source, shot, RecreatorModels.RenderConfig(fps = 30.0), "/out.mp4", 60)
        assertTrue("$args", args.indexOf("-r") > args.indexOf("-vf"))
        assertEquals("30.0000", args[args.indexOf("-r") + 1])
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
            lengthSec = 4.0,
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
        // Frozen on its first frame, or whatever follows would jump back.
        assertTrue(subArgs.any { it.contains("trim=end_frame=1,") && it.contains("tpad=stop_mode=clone") })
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

    @Test
    fun `outputAspect computes exact even dimensions for all 7 presets`() {
        assertEquals(1080 to 1080, RecreatorModels.OutputAspect.SQUARE.dimensions(1080))
        assertEquals(1080 to 1350, RecreatorModels.OutputAspect.PORTRAIT_4_5.dimensions(1080))
        assertEquals(1080 to 1920, RecreatorModels.OutputAspect.VERTICAL_9_16.dimensions(1080))
        assertEquals(1920 to 1080, RecreatorModels.OutputAspect.LANDSCAPE_16_9.dimensions(1080))
        assertEquals(1080 to 1440, RecreatorModels.OutputAspect.PORTRAIT_3_4.dimensions(1080))
        assertEquals(1440 to 1080, RecreatorModels.OutputAspect.CLASSIC_4_3.dimensions(1080))
        assertEquals(1620 to 1080, RecreatorModels.OutputAspect.PHOTO_3_2.dimensions(1080))

        assertEquals(720 to 900, RecreatorModels.OutputAspect.PORTRAIT_4_5.dimensions(720))
        assertEquals(1280 to 720, RecreatorModels.OutputAspect.LANDSCAPE_16_9.dimensions(720))
        assertEquals(1080 to 720, RecreatorModels.OutputAspect.PHOTO_3_2.dimensions(720))
        assertEquals(RecreatorModels.OutputAspect.SQUARE, RecreatorModels.RenderConfig().aspect)
        assertEquals(1080, RecreatorModels.RenderConfig().size)
    }

    @Test
    fun `aspectCropExpr and buildShotArgs honor non-square ratios across auto, pad, and blur_pad`() {
        // Landscape 1920x1080 -> 9:16 (1080x1920)
        val expr9x16 = RecreatorFilterBuilder.aspectCropExpr(
            ogW = 1920, ogH = 1080, cxNorm = 0.5, cyNorm = 0.5,
            flip = false, mode = CropMode.AUTO, outW = 1080, outH = 1920, zoom = 1.0,
        )
        assertEquals("crop=608:1080:656:0,scale=1080:1920:flags=lanczos,setsar=1", expr9x16)

        // Portrait 1080x1920 -> 16:9 (1920x1080)
        val expr16x9 = RecreatorFilterBuilder.aspectCropExpr(
            ogW = 1080, ogH = 1920, cxNorm = 0.5, cyNorm = 0.5,
            flip = false, mode = CropMode.CENTER, outW = 1920, outH = 1080,
        )
        assertEquals("crop=1080:608:0:656,scale=1920:1080:flags=lanczos,setsar=1", expr16x9)

        // Square 720x720 -> 4:5 (1080x1350) with BLUR_PAD
        val src = RecreatorModels.SourceMeta("og_0", "og.mp4", "/tmp/og.mp4", 720, 720, 30.0, 10.0, false)
        val shot = RecreatorModels.ShotPlan(0, 0.0, 2.0, "og_0", 0.0, 2.0)
        val cfg = RecreatorModels.RenderConfig(
            size = 1080,
            aspect = RecreatorModels.OutputAspect.PORTRAIT_4_5,
            fps = 30.0,
            cropMode = CropMode.BLUR_PAD,
        )
        val blurArgs = RecreatorFilterBuilder.buildShotArgs(src, shot, cfg, "/tmp/seg.mp4")
        val fc = blurArgs[blurArgs.indexOf("-filter_complex") + 1]
        assertTrue("Expected 1080:1350 blur background: $fc", fc.contains("scale=1080:1350:force_original_aspect_ratio=increase"))
        assertTrue("Expected 1080:1350 crop: $fc", fc.contains("crop=1080:1350"))
        assertTrue("Expected 1080:1350 foreground: $fc", fc.contains("scale=1080:1350:force_original_aspect_ratio=decrease"))

        // PAD mode 1920x1080 -> 4:3 (1440x1080)
        val padExpr = RecreatorFilterBuilder.aspectCropExpr(
            ogW = 1920, ogH = 1080, cxNorm = 0.5, cyNorm = 0.5,
            flip = false, mode = CropMode.PAD, outW = 1440, outH = 1080,
        )
        assertTrue("Expected pad=1440:1080: $padExpr", padExpr.contains("pad=1440:1080:"))
    }

    /** On a computer without ffmpeg this is skipped. */
    @Test
    fun `sound shorter or longer than the video leaves every frame in`() {
        fun run(vararg args: String): String {
            val p = ProcessBuilder(*args).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            assertEquals(out, 0, p.waitFor())
            return out.trim()
        }
        assumeTrue(runCatching { run("ffmpeg", "-version"); run("ffprobe", "-version") }.isSuccess)
        val dir = Files.createTempDirectory("mux").toFile()
        try {
            fun file(name: String) = dir.resolve(name).path
            run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=size=160x90:rate=30:duration=4", "-pix_fmt", "yuv420p", file("v.mp4"))
            for ((name, seconds) in listOf("short" to "2.5", "long" to "7")) {
                run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=$seconds", file("$name.m4a"))
                run("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=duration=$seconds", file("$name.wav"))
                dir.resolve("$name.txt").writeText("file '${file("$name.wav")}'")
                fun mux(ranges: List<Pair<Double, Double>>) = RecreatorFilterBuilder.buildMuxArgs(
                    file("v.mp4"), file("$name.m4a"), true, "aac", AudioMode.REF, file("out.mp4"), ranges, seconds.toDouble(), 4.0,
                )
                val ways = mapOf(
                    "copied" to mux(emptyList()),
                    "cut" to mux(listOf(0.0 to 1.0, 1.5 to seconds.toDouble())),
                    "og" to RecreatorFilterBuilder.buildOgAudioMuxArgs(file("v.mp4"), file("$name.txt"), file("out.mp4"), 4.0),
                )
                for ((way, args) in ways) {
                    run("ffmpeg", *args.toTypedArray())
                    fun ask(what: String, stream: String) =
                        run("ffprobe", "-v", "error", "-count_packets", "-select_streams", stream, "-show_entries", "stream=$what", "-of", "csv=p=0", file("out.mp4")).trimEnd(',')
                    assertEquals("$name $way", "120", ask("nb_read_packets", "v"))
                    assertTrue("$name $way", ask("duration", "a").toDouble() < 4.1)
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a shot is reversed at whichever size takes less memory`() {
        val shot = RecreatorModels.ShotPlan(0, 0.0, 2.0, "v", 0.0, 2.0, reverse = true)
        fun filters(width: Int, height: Int): String {
            val src = RecreatorModels.SourceMeta("v", "v", "v.mp4", width, height, 30.0, 9.0, false)
            val args = RecreatorFilterBuilder.buildShotArgs(src, shot, RecreatorModels.RenderConfig(size = 720), "o.mp4")
            return args[args.indexOf("-vf") + 1]
        }
        val large = filters(3840, 2160)
        assertTrue(large, large.indexOf("reverse") > large.indexOf("scale="))
        val small = filters(320, 180)
        assertTrue(small, small.indexOf("reverse") in 0 until small.indexOf("scale="))
    }
}
