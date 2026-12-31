package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/** Whole edits, drawn from formulas, matched the way the app matches real ones. */
class ShotMatcherTest {

    /** Red, green and blue at a point of the picture, across and down from 0 to 1. */
    private class Clip(val w: Int, val h: Int, val sec: Double, val colour: (x: Double, y: Double, t: Double) -> IntArray)

    private fun reader(clips: Map<String, Clip>) =
        ShotMatcher.FrameReader { path, w, h, fps, start, length, crop, _, max, onFrame ->
            val clip = clips.getValue(path)
            val box = crop ?: ActiveBox.full(clip.w, clip.h)
            val end = minOf(clip.sec, start + (length ?: clip.sec))
            for (i in 0 until max) {
                val t = start + if (fps > 0) i / fps else 0.0
                if (clip.sec > 0 && t >= end - 1e-6 || clip.sec == 0.0 && i > 0) break
                val shown = (t * 30 + 1e-6).toInt() / 30.0
                val data = ByteArray(w * h * 3)
                for (y in 0 until h) for (x in 0 until w) {
                    val c = clip.colour(
                        (box.x + (x + 0.5) * box.w / w) / clip.w, (box.y + (y + 0.5) * box.h / h) / clip.h, shown,
                    )
                    for (k in 0..2) data[(y * w + x) * 3 + k] = c[k].coerceIn(0, 255).toByte()
                }
                onFrame(RgbFrame(w, h, data))
            }
        }

    /** A dim scene, black down one side, with something bright crossing it. */
    private fun scene(seed: Int, x: Double, y: Double, t: Double): IntArray {
        val r = Random(seed)
        val a = 4 + r.nextDouble() * 10
        val b = 4 + r.nextDouble() * 10
        val c = r.nextDouble() * 6
        val row = 0.2 + r.nextDouble() * 0.6
        val from = r.nextDouble()
        val pace = (0.08 + r.nextDouble() * 0.15) * if (r.nextBoolean()) 1 else -1
        val size = 0.05 + r.nextDouble() * 0.06
        val dark = if (x < 0.25) 0.0 else 1.0
        val block = Random(seed * 7919 + (x * 14).toInt() * 31 + (y * 9).toInt()).nextInt(40)
        val base = dark * (34 + 26 * sin(a * x + c) * sin(b * y + 2 * c) + 8 * sin((a + 9) * x - (b + 7) * y) + block)
        val spot = if (hypot(x - 0.55 - 0.4 * sin(6 * (from + t * pace)), (y - row) * 0.56) < size) 120.0 else 0.0
        val l = base + spot
        return intArrayOf((l * 1.15).toInt(), (l * 0.95).toInt(), (l * 0.7).toInt())
    }

    private fun original(x: Double, y: Double, t: Double) = scene((t / 5).toInt() + 1, x, y, t % 5)

    private val og = Clip(640, 360, 40.0, ::original)
    private val ogMeta = SourceMeta(
        "og_0", "og", "og", 640, 360, 30.0, 40.0, hasAudio = true, activeBox = ActiveBox.full(640, 360), isImage = false,
    )

    private fun match(ref: Clip, original: Clip = og): ShotMatcher.Result = runBlocking {
        ShotMatcher(reader(mapOf("ref" to ref, "og" to original)))
            .match(VideoMeta("ref", ref.w, ref.h, 30.0, ref.sec, true, "aac", "h264"), listOf(ogMeta.copy(width = original.w, height = original.h, activeBox = ActiveBox.full(original.w, original.h), durationSec = original.sec)), autoTiming = true)
    }

    private fun ShotPlan.isAt(from: Double, to: Double, within: Double = 0.1) {
        assertFalse("$this", isMissing)
        assertEquals("$this", from, ogStartSec, within)
        assertEquals("$this", to, ogEndSec, within)
    }

    /** White letters-to-be on the black above the picture, which never move. */
    private fun caption(x: Double, y: Double): Boolean = y in 0.25..0.29 && x in 0.15..0.85 && (x * 40).toInt() % 3 != 0

    /** A phone-shaped meme: black, a caption, and the picture across the middle. */
    private fun meme(sec: Double, picture: (x: Double, y: Double, t: Double) -> IntArray) = Clip(360, 640, sec) { x, y, t ->
        val top = 218 / 640.0
        val height = 202 / 640.0
        when {
            y >= top && y < top + height -> picture(x, (y - top) / height, t)
            caption(x, y) -> intArrayOf(255, 255, 255)
            else -> intArrayOf(0, 0, 0)
        }
    }

    @Test
    fun `dark scenes under a caption are found where they are, and a foreign one isn't`() {
        val result = match(
            meme(8.0) { x, y, t ->
                when {
                    t < 2 -> original(x, y, 11 + t)
                    t < 4 -> scene(99, x, y, t)
                    t < 6 -> original(1 - x, y, 21 + t - 4)
                    else -> original(0.3 + x / 1.5, 0.2 + y / 1.5, 6.5 + t - 6)
                }
            },
        )

        assertEquals("${result.pictureBox}", 360.0, result.pictureBox.w.toDouble(), 12.0)
        assertEquals("${result.pictureBox}", 202.0, result.pictureBox.h.toDouble(), 12.0)
        assertEquals("${result.pictureBox}", 218.0, result.pictureBox.y.toDouble(), 8.0)

        assertEquals(listOf(0.0, 2.0, 4.0, 6.0), result.shots.map { (it.refStartSec * 10).roundToInt() / 10.0 })
        val (plain, foreign, mirrored, zoomed) = result.shots
        plain.isAt(11.0, 13.0)
        assertFalse(plain.flip)
        assertEquals(1.0, plain.crop.zoom, 0.05)
        assertEquals(RecreatorModels.ShotEffects(), plain.effects)

        assertTrue("$foreign", foreign.isMissing)
        assertEquals(RecreatorModels.ShotEffects(), foreign.effects)

        mirrored.isAt(21.0, 23.0)
        assertTrue(mirrored.flip)

        zoomed.isAt(6.5, 8.5)
        assertEquals(1.5, zoomed.crop.zoom, 0.08)
        assertEquals(0.3 + 0.5 / 1.5, zoomed.crop.centerXNorm, 0.03)
    }

    @Test
    fun `a big caption across the middle isn't taken for the picture`() {
        // Boxed letters, so the caption has edges as straight as a picture's.
        fun lettering(x: Double, y: Double) = y in 0.42..0.6 && x in 0.06..0.94 && ((x * 34).toInt() % 3 != 0 || (y * 60).toInt() % 4 == 0)
        val result = match(Clip(360, 640, 6.0) { x, y, t ->
            if (lettering(x, y)) intArrayOf(255, 255, 255) else original(0.42 + x * 0.316, y, 11 + t % 3 + if (t < 3) 0 else 15)
        })
        assertEquals("${result.pictureBox}", 640.0, result.pictureBox.h.toDouble(), 20.0)
        result.shots.first().isAt(11.0, 14.0)
        result.shots.last().isAt(26.0, 29.0)
    }

    @Test
    fun `a box that cuts through a moving picture is no option, one around it is`() {
        fun frames(picture: (Int, Int, Int) -> Int) = List(8) { f ->
            RgbFrame(90, 160, ByteArray(90 * 160 * 3) { i -> picture(i / 3 % 90, i / 3 / 90, f).toByte() })
        }
        fun lively(x: Int, y: Int, f: Int) = 130 + (60 * sin(x / 3.0 + f) * sin(y / 4.0 + 2 * f)).toInt()
        fun heights(frames: List<RgbFrame>) = ShotMatcher.pictureBoxes(frames, frames.map { ShotMatcher.Plane.of(it) }).map { it.h }

        val captioned = frames { x, y, f -> if (y in 66..94) (if (x % 4 < 3) 250 else 5) else lively(x, y, f) }
        assertTrue("${heights(captioned)}", heights(captioned).all { it > 150 })
        // Around this one is only a blur of it, which moves too.
        val framed = frames { x, y, f -> if (y in 50..109) lively(x, y, f) else 60 + (30 * sin(x / 30.0 + f)).toInt() }
        assertTrue("${heights(framed)}", heights(framed).any { it in 56..64 })
    }

    @Test
    fun `a caption that changes partway through is ignored, and so is its colour`() {
        // Sits on the picture itself. Another one takes over from the third shot on.
        fun covered(x: Double, y: Double, t: Double) =
            if (t < 4) y in 0.55..0.68 && x in 0.3..0.75 && (x * 40).toInt() % 2 == 0
            else y in 0.62..0.85 && x in 0.28..0.8 && (x * 40).toInt() % 2 == 0
        val result = match(Clip(640, 360, 8.0) { x, y, t ->
            val (r, g, b) = original(x, y, listOf(11.0, 26.0, 1.0, 31.0)[(t / 2).toInt()] + t % 2)
            val grey = (r * 0.299 + g * 0.587 + b * 0.114)
            if (covered(x, y, t)) intArrayOf(255, 255, 255)
            else intArrayOf(r, g, b).map { ((grey + (it - grey) * 0.3) * 0.8).toInt() }.toIntArray()
        })

        assertEquals("${result.shots}", 4, result.shots.size)
        for ((shot, from) in result.shots.zip(listOf(11.0, 26.0, 1.0, 31.0))) {
            shot.isAt(from, from + 2)
            assertTrue("$shot", shot.confidence > 0.9)
            assertTrue("$shot", shot.effects != RecreatorModels.ShotEffects())
        }
    }

    @Test
    fun `a shot framed to show what the original cuts off is still found`() {
        val result = match(
            meme(6.0) { x, y, t ->
                when {
                    // Goes on past the right edge, then past the left one, mirrored.
                    t < 2 -> scene(3, x + 0.33, y, 1 + t)
                    t < 4 -> scene(6, 0.7 - x, y, t)
                    else -> scene(99, x + 0.33, y, t)
                }
            },
        )
        assertEquals("${result.shots}", 3, result.shots.size)
        val (right, left, foreign) = result.shots
        right.isAt(11.0, 13.0)
        assertFalse(right.flip)
        // As near as the original goes.
        assertEquals(1.0, right.crop.zoom, 0.05)
        assertTrue("$right", right.crop.centerXNorm > 0.75)

        left.isAt(27.0, 29.0)
        assertTrue(left.flip)
        assertTrue("$left", left.crop.centerXNorm < 0.25)

        assertTrue("$foreign", foreign.isMissing)
    }

    @Test
    fun `a scene the original cuts to a little late starts on its first frame`() {
        // Swaying faster and faster, so that only one moment fits.
        fun sway(seed: Int, x: Double, y: Double, t: Double) = place(seed, x + 0.1 * sin(2 * t * (1 + t)), y, t)
        val late = Clip(640, 360, 20.0) { x, y, t -> sway((t / 5).toInt() + 1, x, y, t % 5) }
        val shot = match(meme(3.0) { x, y, t -> sway(3, x + 0.33, y, t - 5 / 30.0) }, late).shots.single()

        // Rather than on the scene before it.
        shot.isAt(10.0, 12.83, within = 0.05)
        val hold = shot.freezeSegments.single()
        assertEquals("$shot", 0.0, hold.refOffsetSec, 0.0)
        assertEquals("$shot", 5 / 30.0, hold.durationSec, 0.07)
    }

    @Test
    fun `speed and direction are found`() {
        val result = match(
            meme(4.0) { x, y, t -> if (t < 2) original(x, y, 30.5 + t * 2) else original(x, y, 18.5 - (t - 2)) },
        )
        assertEquals(2, result.shots.size)
        val (fast, backwards) = result.shots
        fast.isAt(30.5, 34.5)
        assertEquals(2.0, fast.speed, 0.05)
        assertFalse(fast.reverse)
        backwards.isAt(16.5, 18.5)
        assertTrue("$backwards", backwards.reverse)
    }

    @Test
    fun `a clip played slightly fast ends up in the right place`() {
        val shot = match(meme(4.0) { x, y, t -> original(x, y, 10.2 + t * 1.06) }).shots.single()
        shot.isAt(10.2, 14.44)
        assertEquals(1.06, shot.speed, 0.015)
    }

    @Test
    fun `a clip played faster is lined up even when an edit keeps it from fitting well`() {
        // Something laid over all of it that the original doesn't have.
        fun stain(x: Double, y: Double) = (45 * sin(9 * x + 2) * sin(8 * y + 1)).toInt()
        // Little happens, apart from one quick move.
        val quiet = Clip(640, 360, 12.0) { x, y, t -> scene(5, x, y, t * 0.25 + 2 * ((t - 4.2) / 0.4).coerceIn(0.0, 1.0)) }
        val shot = match(
            meme(5.4) { x, y, t -> quiet.colour(x, y, 2.7 + t * 1.13).map { it + stain(x, y) }.toIntArray() }, quiet,
        ).shots.single()
        shot.isAt(2.7, 8.8)
        assertEquals(1.13, shot.speed, 0.015)
    }

    @Test
    fun `the start of a clip is found from the rest of it, when a flash cuts it off`() {
        // Too long to look at every moment of it, and the camera whips round to the scene.
        val long = Clip(640, 360, 240.0) { x, y, t ->
            place((t / 4).toInt() + 1, x + 3 * (1.65 - t % 4).coerceAtLeast(0.0), y, t % 4)
        }
        fun stain(x: Double, y: Double) = (12 * sin(9 * x + 2) * sin(8 * y + 1)).toInt()
        val shot = match(
            meme(2.4) { x, y, t -> long.colour(x, y, 121.35 + t).map { if (t < 0.3) it + 110 + stain(x, y) else it }.toIntArray() }, long,
        ).shots.single()
        shot.isAt(121.35, 123.75)
        assertTrue("$shot", shot.confidence > 0.9)
    }

    @Test
    fun `a shot starting just after the last one ended isn't taken for it playing on`() {
        // Scores from real edits. The first few frames here are still the old scene.
        assertFalse(ShotMatcher.playsOn(List(3) { 0.09f } + List(37) { 0.93f }))
        // Here only the join is a frame out.
        assertTrue(ShotMatcher.playsOn(listOf(0.23f, 0.98f, 0.97f, 0.98f, 0.96f, 0.98f, 0.95f)))
        assertFalse(ShotMatcher.playsOn(List(40) { 0.8f }))
    }

    @Test
    fun `several references share one reading of the original, and match as they would alone`() {
        val first = meme(2.0) { x, y, t -> original(x, y, 10.2 + t) }
        val second = meme(2.0) { x, y, t -> original(x, y, 26.5 + t) }
        val refs = mapOf("first" to first, "second" to second)
        val source = reader(refs + ("og" to og))
        val reads = mutableListOf<String>()
        val matcher = ShotMatcher({ path, w, h, fps, start, length, crop, skip, max, onFrame ->
            // Without a length it's the whole video, not a look at one shot.
            if (length == null) reads += path
            source.read(path, w, h, fps, start, length, crop, skip, max, onFrame)
        })
        val shots = refs.mapValues { (name, ref) ->
            runBlocking { matcher.match(VideoMeta(name, ref.w, ref.h, 30.0, ref.sec, true, "aac", "h264"), listOf(ogMeta), true) }.shots
        }
        assertEquals("$reads", 1, reads.count { it == "og" })
        assertEquals(match(first).shots, shots["first"])
        assertEquals(match(second).shots, shots["second"])
        shots.getValue("second").single().isAt(26.5, 28.5)
    }

    /** The picture right under a white panel with writing on it, which a lookalike could pass for part of. */
    private fun captioned(sec: Double, picture: (x: Double, y: Double, t: Double) -> IntArray) = Clip(360, 640, sec) { x, y, t ->
        val top = 218 / 640.0
        val height = 202 / 640.0
        when {
            y >= top && y < top + height -> picture(x, (y - top) / height, t)
            y in 0.2..top -> if (y in 0.24..0.3 && x in 0.2..0.8 && (x * 40).toInt() % 3 != 0) intArrayOf(0, 0, 0) else intArrayOf(255, 255, 255)
            else -> intArrayOf(0, 0, 0)
        }
    }

    /** A new place every 5 seconds, which the camera drifts across. */
    private fun place(seed: Int, x: Double, y: Double, t: Double): IntArray {
        val r = Random(seed)
        val l = 110 + List(6) { sin((r.nextDouble() - 0.5) * 40 * (x + t * 0.05) + (r.nextDouble() - 0.5) * 24 * y + r.nextDouble() * 6) }.sum() * 22
        return intArrayOf(l.toInt(), (l * 0.9).toInt(), (l * 0.8).toInt())
    }

    /** A film of [sec], a new scene every 5 seconds but a keyframe only every 8, and a note of what's read of it. */
    private inner class LongFilm(val sec: Double) {
        val colour = { x: Double, y: Double, t: Double -> place((t / 5).toInt() + 1, x, y, t % 5) }
        val stretches = mutableListOf<Double>()
        var timesReadThrough = 0
        private lateinit var source: ShotMatcher.FrameReader

        private val matcher = ShotMatcher({ path, w, h, fps, start, length, crop, skip, max, onFrame ->
            if (skip == "nokey") {
                // Each is repeated until the next.
                var last: RgbFrame? = null
                for (i in 0 until minOf(max, (sec * fps).toInt())) {
                    if (last == null || (i / fps / 8).toInt() != ((i - 1) / fps / 8).toInt()) {
                        source.read(path, w, h, 1.0, (i / fps / 8).toInt() * 8.0, 1.0, crop, null, 1) { last = it }
                    }
                    onFrame(last!!)
                }
            } else {
                if (path == "film" && length == null) timesReadThrough++
                else if (path == "film") stretches += length!!
                source.read(path, w, h, fps, start, length, crop, skip, max, onFrame)
            }
        })

        fun match(ref: Clip): List<ShotPlan> = runBlocking {
            source = reader(mapOf("ref" to ref, "film" to Clip(640, 360, sec, colour)))
            matcher.match(
                VideoMeta("ref", ref.w, ref.h, 30.0, ref.sec, true, "aac", "h264"),
                listOf(ogMeta.copy(path = "film", durationSec = sec, fps = 10.0)), true,
            ).shots
        }
    }

    @Test
    fun `scenes between a long film's keyframes are found without reading all of it`() {
        val film = LongFilm(1500.0)
        // The scene from 960 s has a keyframe. The one from 970 s doesn't.
        val shots = film.match(captioned(4.0) { x, y, t -> film.colour(x, y, if (t < 2) 960.2 + t else 970.5 + t - 2) })
        assertEquals("$shots", 2, shots.size)
        // To a frame, of which this film has 10 a second.
        shots[0].isAt(960.2, 962.2, within = 0.15)
        shots[1].isAt(970.5, 972.5, within = 0.15)
        assertEquals(0, film.timesReadThrough)
        assertTrue("${film.stretches}", film.stretches.max() <= 150)
    }

    @Test
    fun `scenes from all over a long film are found, and it's read through only once`() {
        val film = LongFilm(1300.0)
        // Only the first has a keyframe. The last isn't in the film.
        val shots = film.match(captioned(8.0) { x, y, t ->
            when {
                t < 2 -> film.colour(x, y, 960.2 + t)
                t < 4 -> film.colour(x, y, 130.5 + t - 2)
                t < 6 -> film.colour(x, y, 1210.4 + t - 4)
                else -> place(9001, x, y, t - 6)
            }
        })
        assertEquals("$shots", 4, shots.size)
        shots[0].isAt(960.2, 962.2, within = 0.15)
        shots[1].isAt(130.5, 132.5, within = 0.15)
        shots[2].isAt(1210.4, 1212.4, within = 0.15)
        assertTrue("$shots", shots[3].isMissing)

        val others = film.match(captioned(4.0) { x, y, t -> film.colour(x, y, if (t < 2) 610.8 + t else 330.3 + t - 2) })
        assertEquals("$others", 2, others.size)
        others[0].isAt(610.8, 612.8, within = 0.15)
        others[1].isAt(330.3, 332.3, within = 0.15)
        assertEquals(1, film.timesReadThrough)
    }

    @Test
    fun `a moment of black is a blink, a longer one isn't`() {
        fun frames(isBlack: (Int) -> Boolean) = List(30) { f ->
            ShotMatcher.Plane(16, 16, FloatArray(256) { if (isBlack(f)) 2f else (it * 37 + f * 5) % 200f })
        }
        val open = BooleanArray(256)
        assertEquals(setOf(5, 11, 12), ShotMatcher.blinks(frames { it == 5 || it in 11..12 }, open, 30.0))
        // Black for a while, or from the start, or to the end, is how an edit goes dark.
        assertEquals(emptySet<Int>(), ShotMatcher.blinks(frames { it < 2 || it in 10..16 || it > 27 }, open, 30.0))
    }

    @Test
    fun `black is left black, also when a scene fades into it`() {
        val shots = match(
            meme(5.0) { x, y, t ->
                when {
                    t < 1.5 -> original(x, y, 11 + t)
                    t < 1.8 -> intArrayOf(0, 0, 0)
                    else -> original(x, y, 21.5 + t - 1.8).map { (it * (1 - (t - 3) / 0.5).coerceIn(0.0, 1.0)).toInt() }.toIntArray()
                }
            },
        ).shots
        assertEquals("$shots", 4, shots.size)
        shots[0].isAt(11.0, 12.5)
        shots[2].isAt(21.5, 21.5 + shots[2].refDurationSec)
        assertEquals("$shots", 3.4, shots[2].refEndSec, 0.15)
        for (i in listOf(1, 3)) {
            assertEquals("$shots", ShotPlan.BLACK, shots[i].matchMethod)
            assertFalse("$shots", shots[i].isMissing)
        }
    }

    @Test
    fun `scenes flashing by a frame or two each are found one by one`() {
        val moments = listOf(3.2, 27.1, 8.3, 36.6, 18.5, 31.2)
        fun film(x: Double, y: Double, t: Double) = place((t / 5).toInt() + 1, x, y, t % 5)
        val shots = match(
            meme(4.0) { x, y, t ->
                val flash = ((t - 2) * 15 + 1e-3).toInt()
                when {
                    t < 2 - 1e-3 -> film(x, y, 11 + t)
                    flash < moments.size -> film(x, y, moments[flash])
                    else -> film(x, y, 21.2 + t - 2)
                }
            },
            Clip(640, 360, 40.0, ::film),
        ).shots
        assertEquals("$shots", moments.size + 2, shots.size)
        shots.first().isAt(11.0, 13.0)
        moments.forEachIndexed { i, at ->
            assertEquals("$shots", 2 + i / 15.0, shots[i + 1].refStartSec, 0.01)
            // The camera hardly moves, so one picture says little about the exact moment.
            shots[i + 1].isAt(at, at + 1 / 15.0, within = 0.4)
        }
        assertEquals("$shots", 4.0, shots.last().refEndSec, 0.01)
        assertEquals("$shots", 21.2 + 2, shots.last().ogEndSec, 0.3)
    }

    @Test
    fun `a scene the original only cuts to halfway through is held until then`() {
        // Sped up as well, and the camera moves in first, which the original doesn't show.
        fun sway(seed: Int, x: Double, y: Double, t: Double) = place(seed, x + 0.1 * sin(4 * t) , y + 0.3 * t.coerceAtMost(0.0), t)
        val late = Clip(640, 360, 20.0) { x, y, t -> sway((t / 5).toInt() + 1, x, y, t % 5) }
        val shot = match(meme(1.6) { x, y, t -> sway(4, x, y, (t - 0.6) * 1.8) }, late).shots.single()
        assertFalse("$shot", shot.isMissing)
        val hold = shot.freezeSegments.single()
        assertEquals("$shot", 0.6, hold.durationSec, 0.12)
        assertEquals("$shot", 15.0, hold.ogSec, 0.12)
        assertEquals("$shot", 1.8, shot.speed, 0.15)
    }

    @Test
    fun `the end of a glitch isn't the start of the scene after it`() {
        fun frame(light: (Int) -> Int) = RgbFrame(16, 16, ByteArray(16 * 16 * 3) { light(it / 3).toByte() })
        val scene = List(4) { f -> frame { (it * 5 + f) % 120 } }
        val mask = BooleanArray(256)
        val torn = frame { if (it % 7 < 3) 120 else 0 }
        assertTrue(ShotMatcher.isSteady(scene, mask))
        // A last frame of the shot before isn't a glitch.
        assertTrue(ShotMatcher.isSteady(listOf(torn) + scene, mask))
        assertFalse(ShotMatcher.isSteady(listOf(torn, frame { 200 }) + scene, mask))
    }

    @Test
    fun `only a run of jumps is a burst`() {
        fun changes(vararg jumps: Int) = List(90) { if (it in jumps) 0.9 else 0.05 }
        assertEquals(listOf(20 until 26), ShotMatcher.findBursts(changes(20, 22, 23, 26), 30.0))
        // Three cuts, cuts further apart, and a video that never stops.
        assertEquals(emptyList<IntRange>(), ShotMatcher.findBursts(changes(20, 22, 24), 30.0))
        assertEquals(emptyList<IntRange>(), ShotMatcher.findBursts(changes(10, 20, 30, 40, 50), 30.0))
        assertEquals(emptyList<IntRange>(), ShotMatcher.findBursts(changes(*IntArray(80) { it + 5 }), 30.0))
    }

    @Test
    fun `a clip fading in from black stays one shot`() {
        val result = match(
            meme(4.0) { x, y, t ->
                val light = (t / 1.5).coerceAtMost(1.0).pow(2)
                // A name along the bottom doesn't fade with the picture.
                if (y in 0.88..0.92 && x in 0.4..0.6) intArrayOf(200, 200, 200)
                else original(x, y, 10.5 + t).let { c -> IntArray(3) { (c[it] * light).toInt() } }
            },
        )
        assertEquals("${result.shots}", 1, result.shots.size)
        result.shots.single().isAt(10.5, 14.5)
        assertEquals("black", result.shots.single().effects.fadeIn.type)
    }

    @Test
    fun `a clip playing on through a flash stays one shot`() {
        val result = match(
            meme(4.0) { x, y, t ->
                if (t in 1.5..1.62) intArrayOf(255, 255, 255) else original(x, y, 25.4 + t)
            },
        )
        assertEquals("${result.shots}", 25.4, result.shots.first().ogStartSec, 0.1)
        assertTrue("${result.shots}", result.shots.filterNot { it.isMissing }.all { it.ogStartSec - it.refStartSec in 25.3..25.5 })
    }

    @Test
    fun `a still picture is found among videos`() {
        val still = Clip(400, 300, 0.0) { x, y, _ -> scene(77, x, y, 1.0) }
        val stillMeta = SourceMeta(
            "og_1", "photo", "still", 400, 300, 30.0, 0.0, hasAudio = false, activeBox = ActiveBox.full(400, 300), isImage = true,
        )
        val ref = meme(3.0) { x, y, t -> if (t < 1.5) original(x, y, 16 + t) else scene(77, x, 0.125 + y * 0.75, 1.0) }
        val shots = runBlocking {
            ShotMatcher(reader(mapOf("ref" to ref, "og" to og, "still" to still)))
                .match(VideoMeta("ref", 360, 640, 30.0, 3.0, true, "aac", "h264"), listOf(ogMeta, stillMeta), autoTiming = true)
        }.shots
        assertEquals("$shots", listOf("og_0", "og_1"), shots.map { it.sourceId })
        assertTrue("$shots", shots.none { it.isMissing })
        assertEquals("image_match", shots[1].matchMethod)
    }

    @Test
    fun `bars are cut off an original, dark scenes aren't`() {
        fun frames(picture: (Int, Int, Int) -> Int) = List(12) { f ->
            RgbFrame(96, 54, ByteArray(96 * 54 * 3) { picture(it / 3 % 96, it / 3 / 96, f).toByte() })
        }
        // A stray line along the bottom, which some encoders leave.
        val barred = frames { x, y, f -> if (y == 53) 36 else if (y < 6 || y >= 48) 0 else 40 + (x * 3 + f * 20) % 90 }
        assertEquals(ActiveBox(0, 140, 1920, 800), ShotMatcher.sourceBox(barred, 1920, 1080))

        // A logo sitting in the bar beside the picture isn't part of the picture.
        val logo = frames { x, y, f ->
            if (x in 88..93 && y in 44..48) 60 + x % 2 * 150 else if (x < 8 || x >= 84) 0 else 40 + (x * 3 + y + f * 20) % 90
        }
        assertEquals(ActiveBox(180, 0, 1480, 1080), ShotMatcher.sourceBox(logo, 1920, 1080))

        val dark = frames { x, y, f -> if (f % 4 == 0 || (y > 20 && x > 30)) 20 + (x + y + f) % 40 else 0 }
        assertEquals(ActiveBox.full(1920, 1080), ShotMatcher.sourceBox(dark, 1920, 1080))
        assertEquals(ActiveBox.full(1920, 1080), ShotMatcher.sourceBox(emptyList(), 1920, 1080))
    }

    @Test
    fun `cuts in a long reference are on the frame they're on`() {
        // At this size it's only looked at 15 times a second.
        val cuts = listOf(361, 824, 1093).map { it / 30.0 }
        val film = Clip(360, 640, 60.0) { x, y, t -> place((t / 15).toInt() + 1, x + 0.25 * sin(2 * t), y, t % 15) }
        val from = listOf(1.0, 16.0, 31.0, 46.0)
        val shots = match(
            Clip(360, 640, 45.0) { x, y, t ->
                val i = cuts.count { t >= it - 1e-6 }
                film.colour(x, y, from[i] + if (i == 0) t else t - cuts[i - 1])
            },
            film,
        ).shots
        assertEquals("$shots", 4, shots.size)
        for (i in cuts.indices) {
            assertEquals("$shots", cuts[i], shots[i + 1].refStartSec, 0.002)
            assertEquals("$shots", cuts[i], shots[i].refEndSec, 0.002)
            assertEquals("$shots", from[i + 1], shots[i + 1].ogStartSec, 0.035)
        }
    }

    @Test
    fun `short scenes are found however long the original is`() {
        for (minutes in listOf(10, 19)) {
            val sec = minutes * 60.0
            val film = Clip(640, 360, sec) { x, y, t -> place((t / 1.3).toInt() + 1, x + 0.3 * sin(3 * t), y, t) }
            // Scenes that would be missed by looking 400 times, or the first ones if none would.
            val looks = List(400) { (it * sec / 400 / 1.3).toInt() }.toSet()
            val scenes = (100..400).filter { it !in looks }.ifEmpty { listOf(200, 203) }.let { listOf(it.first(), it.last()) }.map { it * 1.3 + 0.05 }
            val shots = match(captioned(2.4) { x, y, t -> film.colour(x, y, if (t < 1.2) scenes[1] + t else scenes[0] + t - 1.2) }, film).shots
            assertEquals("$minutes minutes: $shots", 2, shots.size)
            for ((shot, at) in shots.zip(scenes.reversed())) shot.isAt(at, at + 1.2, within = 0.15)
        }
    }
}
