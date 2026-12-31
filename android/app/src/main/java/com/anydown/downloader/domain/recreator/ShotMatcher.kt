package com.anydown.downloader.domain.recreator

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.CropSpec
import com.anydown.downloader.domain.recreator.RecreatorModels.FreezeSegment
import com.anydown.downloader.domain.recreator.RecreatorModels.RgbFrame
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotEffects
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.VideoMeta
import com.anydown.downloader.domain.recreator.RecreatorModels.even
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Works out which part of which original each shot of a reference came from.
 *
 * Nothing about a picture says for certain where its bars and captions end: a
 * dark scene looks like a black bar, and a caption on a bar looks like picture.
 * So every plausible answer is tried, and the one the originals agree with wins.
 *
 * One matcher can do several references cut from the same originals, and then
 * only reads the originals through once.
 *
 * Frames arrive through [FrameReader], which keeps this free of Android and lets
 * the whole thing be tested on the JVM.
 */
class ShotMatcher(
    private val reader: FrameReader,
    private val log: (percent: Float, stage: String, line: String) -> Unit = { _, _, _ -> },
) {

    private val indexes = HashMap<SourceMeta, Indexed>()

    fun interface FrameReader {
        /** Passes on each frame; frame `i` is what's on screen at [startSec] + i / [fps]. */
        suspend fun read(
            path: String,
            width: Int,
            height: Int,
            fps: Double,
            startSec: Double,
            durationSec: Double?,
            crop: ActiveBox?,
            skipFrame: String?,
            maxFrames: Int,
            onFrame: (RgbFrame) -> Unit,
        )
    }

    private suspend fun read(
        path: String,
        width: Int,
        height: Int,
        fps: Double,
        startSec: Double,
        durationSec: Double?,
        crop: ActiveBox?,
        skipFrame: String?,
        maxFrames: Int,
    ): List<RgbFrame> = mutableListOf<RgbFrame>().also { list ->
        reader.read(path, width, height, fps, startSec, durationSec, crop, skipFrame, maxFrames) { list += it }
    }

    data class Result(val shots: List<ShotPlan>, val pictureBox: ActiveBox, val textMaskRatio: Double)

    /** Where the reference's picture sits in an original. Centre is before mirroring. */
    internal data class Placement(val cx: Double, val cy: Double, val zoom: Double, val flip: Boolean)

    /** A piece of the reference's picture, from 0 to 1. */
    internal class Part(val x: Double, val y: Double, val w: Double, val h: Double)

    private class Candidate(val source: Indexed, val atSec: Double, val refSec: Double, val place: Placement, val score: Float)

    private class Indexed(
        val meta: SourceMeta,
        val box: ActiveBox,
        /** Small pictures to look for a shot in, taken at [times]. */
        val frames: Stills,
        val times: List<Double>,
        val detail: Detail,
        val film: Film?,
    ) {
        /** Too long to look through in full. */
        val isLong: Boolean get() = detail != Detail.ALL
    }

    /** How much of an original has been read. */
    private enum class Detail(
        /** How far off, in seconds, a picture that looks right may be from the moment that is. */
        val slack: Double,
    ) { ALL(0.8), MOMENTS(1.2), KEYFRAMES(6.0) }

    /** Pictures in brightness only, a byte a pixel, so that thousands fit in memory. */
    private class Stills(val w: Int, val h: Int, val data: List<ByteArray>) {
        fun plane(i: Int): Plane = data[i].let { b -> Plane(w, h, FloatArray(b.size) { (b[it].toInt() and 0xFF).toFloat() }) }
    }

    /**
     * An original, or a stretch of a long one from [startSec]. Every shot looks at
     * it many times over, and decoding is by far the slowest part of looking.
     */
    private class Film(val fps: Double, val stills: Stills, val startSec: Double = 0.0) {
        val lastIndex: Int get() = stills.data.lastIndex
        val endSec: Double get() = startSec + stills.data.size / fps
        fun index(sec: Double): Int = ((sec - startSec) * fps).roundToInt().coerceIn(0, lastIndex)
        fun time(i: Int): Double = startSec + i / fps
    }

    private class Matched(
        val candidate: Candidate,
        val place: Placement,
        val startSec: Double,
        val endSec: Double,
        val speed: Double,
        val reverse: Boolean,
        val freezes: List<FreezeSegment>,
        /** How well each sampled reference frame matches the original at its time. */
        val fit: List<Float>,
        /** Whether things happen when they should, from -1 to 1. 0 when nothing does. */
        val motion: Float = 0f,
        val at: (Double) -> Double,
    ) {
        val confidence: Float = typical(fit)

        /** Settled already, though perhaps too short to be sure of by itself: it's right beside a scene that is. */
        var isGap = false

        /**
         * Extra certainty needed. With enough zooming, slowing and reversing,
         * something can be made to look like nearly anything.
         */
        private val doubt: Float = 0.05f *
            listOf(abs(speed - 1) > 0.12, reverse, freezes.isNotEmpty(), place.zoom > 1.7).count { it }

        val isFound: Boolean get() = isGap || confidence >= FOUND + doubt

        /** Originals often return to the same still scene, and then only movement tells which. */
        val rank: Float get() = confidence - doubt + 0.12f * motion
    }

    suspend fun match(ref: VideoMeta, sources: List<SourceMeta>, autoTiming: Boolean): Result =
        withContext(Dispatchers.Default) { matchAll(ref, sources, autoTiming) }

    private suspend fun matchAll(ref: VideoMeta, sources: List<SourceMeta>, autoTiming: Boolean): Result {
        log(20f, "Analyzing reference…", "[2/5] Finding the picture, captions & cuts…")
        val layoutH = even((ref.height * LAYOUT_W / ref.width.toDouble()).roundToInt()).coerceAtLeast(48)
        val layout = read(
            ref.path, LAYOUT_W, layoutH, RecreatorSampling.evenFps(ref.durationSec, 40, 8.0), 0.0, null, null, null, 40,
        )
        if (layout.isEmpty()) error("Couldn't read any frames from the reference video.")

        log(26f, "Indexing OG source(s)…", "[3/5] Indexing OG frames & matching shots…")
        val indexed = sources.mapIndexed { i, src -> indexes.getOrPut(src) { index(src, sources) }.also {
            log(28f + 6f * (i + 1) / sources.size, "Indexed ${src.id}", "      Indexed ${it.times.size} frame(s) for ${src.id}")
        } }

        val captions = captions(ref)
        val box = choosePictureBox(layout, ref, indexed, captions)
        val refH = even((box.h * REF_W / box.w.toDouble()).roundToInt()).coerceIn(24, REF_W * 3)
        val budget = RecreatorSampling.frameBudget(REF_W, refH, REF_BYTES, min = 300, max = 3600)
        val refFps = RecreatorSampling.evenFps(ref.durationSec, budget, maxFps = ref.fps.coerceIn(10.0, 30.0))
        val refFrames = read(ref.path, REF_W, refH, refFps, 0.0, null, box, null, budget)
        if (refFrames.isEmpty()) error("Couldn't read any frames from the reference video.")
        val always = either(RecreatorVision.buildTextIgnoreMask(refFrames), captions.within(box, ref.width, ref.height, refFrames.first()))
        val cuts = Made(refFrames.size) { Plane.of(refFrames[it]) }.let { splitBlack(findCuts(it, always, refFps), it, always, refFps) }
        val masks = captionMasks(refFrames, cuts, always, captionsAcross(ref, box, cuts, refFps).map { it.within(ActiveBox.full(box.w, box.h), box.w, box.h, refFrames.first()) })
        val maskRatio = masks.maxOf { mask -> mask.count { it }.toDouble() / mask.size }
        log(
            40f, "Found ${cuts.size} shot(s)",
            "      Found ${cuts.size} shot(s), picture=${box.w}x${box.h} @ ${box.x},${box.y}, mask=${"%.1f".format(maskRatio * 100)}%",
        )

        fun cut(range: IntRange) = Cut(
            range.first / refFps,
            if (range.last == refFrames.lastIndex) max(ref.durationSec, range.first / refFps + 0.04) else (range.last + 1) / refFps,
            RefShot(refFrames.subList(range.first, range.last + 1), masks[cuts.indexOfFirst { range.first in it }], refFps),
        )
        var films = indexed.filter { it.isLong }
        // Once a film has been read through, there's no need to guess.
        var near = if (films.none { it.detail == Detail.KEYFRAMES }) indexed else {
            log(40f, "Finding the scene…", "      Looking for where in the film this came from…")
            val place = likelyPlace(cuts.map(::cut), films)
            if (place != null) {
                log(41f, "Reading around ${clock(place.startSec + place.lengthSec / 2)}…", "      Most likely from ${clock(place.startSec)} on")
            }
            indexed - films.toSet() + listOfNotNull(place?.let { read(it) })
        }
        val matches = mutableListOf<Pair<Cut, Matched?>>()
        val pending = ArrayDeque(cuts)
        val pieces = mutableSetOf<Cut>()
        val pieceRanges = mutableSetOf<IntRange>()
        while (pending.isNotEmpty()) {
            val range = pending.removeFirst()
            val cut = cut(range)
            if (range in pieceRanges) pieces += cut
            val previous = matches.lastOrNull()?.second?.takeIf { it.isFound }
            val found = matchShot(cut, near, previous, autoTiming)

            // Part of the shot fits and the rest is somewhere else: a cut was missed.
            val split = found?.let { missedCut(cut.shot, it) }
            if (split != null && pieceRanges.size < 2 * MAX_SPLITS) {
                val halves = listOf(range.first until range.first + split, range.first + split..range.last)
                pieceRanges += halves
                pending.addAll(0, halves)
                continue
            }
            matches += cut to found
            log(
                42f + 26f * (range.last + 1) / refFrames.size, "Matched shot ${matches.size}",
                "      Shot ${matches.size} (${"%.2f".format(cut.startSec)}s): ${describe(found)}",
            )
        }
        leadIn(matches)
        for (i in matches.indices) matches[i] = matches[i].first to matches[i].second?.onWhole(films)
        if (films.isEmpty()) holdUntilThere(matches, pieces, autoTiming)
        if (films.isEmpty()) matchParts(matches, near, films, autoTiming)
        else {
            near = emptyList()
            val before = films
            // An edit can jump all over a film, and plenty of a film's scenes have no keyframe that shows them well.
            // It takes minutes though, so not for a flash or a glitch between two scenes.
            if (matches.any { (cut, m) -> m?.isFound != true && cut.durationSec > MAX_GAP && !cut.shot.isBlack }) films = films.map { film ->
                if (film.detail == Detail.MOMENTS) film else readThrough(film, films.size).also { indexes[film.meta] = it }
            }
            lookCloser(matches, pieces, films, films != before || films.any { it.detail == Detail.KEYFRAMES }, autoTiming)
        }
        for (burst in bursts(ref, box)) splitBurst(burst, ref, box, matches, indexed.map { src -> films.firstOrNull { it.meta === src.meta } ?: src }, autoTiming)

        val shots = mutableListOf<ShotPlan>()
        for ((cut, rough) in matches) {
            val found = rough?.takeIf { it.isFound }?.let { if (it.isGap) it else lineUp(cut.shot, cut.durationSec, it) }
            val joined = shots.lastOrNull()?.takeIf { found != null && !found.candidate.source.meta.isImage && continues(it, found, cut.placed(found)) }
            if (joined != null) {
                // The colours come from whichever half is surer.
                val surer = if (found!!.confidence <= joined.confidence) joined else toPlan(joined.id, cut, box, found, true, sources)
                shots[shots.lastIndex] = surer.copy(
                    refStartSec = joined.refStartSec, ogStartSec = joined.ogStartSec, refEndSec = cut.endSec, ogEndSec = found.endSec,
                )
            } else {
                shots += toPlan(shots.size, cut, box, found ?: rough, found != null, sources)
            }
        }
        val filled = Glitch.fill(shots, sources, refFrames, refFps) { f -> masks[cuts.indexOfFirst { f in it }] }
        val black = matches.map { it.first }.filter { it.shot.isBlack }
        val named = filled.map { shot ->
            if (shot.isMissing && black.any { it.startSec == shot.refStartSec }) shot.copy(matchMethod = ShotPlan.BLACK, confidence = 1.0) else shot
        }
        val starts = exactStarts(named, ref, box, refFrames.first(), refFps) { sec -> masks[cuts.indexOfFirst { min((sec * refFps).toInt(), refFrames.lastIndex) in it }] }
        return Result(ExactCuts.move(named, sources, starts), box, maskRatio)
    }

    /** Where the cuts are among all of the reference's frames, when only some were looked at. By shot. */
    private suspend fun exactStarts(
        shots: List<ShotPlan>, ref: VideoMeta, box: ActiveBox, like: RgbFrame, refFps: Double, maskAt: (sec: Double) -> BooleanArray,
    ): Map<Int, Double> {
        val fps = min(ref.fps, 60.0)
        if (fps < refFps * 1.02) return emptyMap()
        // Each frame from [looks] looks ahead of where the cut seems to be, to just behind it.
        fun around(i: Int, looks: Int): IntRange = shots[i].refStartSec.let { seen ->
            max(0, ((seen - looks / refFps) * fps).toInt() - 1)..((seen + (looks - 1) / refFps) * fps).roundToInt() + 1
        }
        // In a lively scene a cut is only noticed from the original no longer fitting, a little later.
        val near = (1..shots.lastIndex).filter { ExactCuts.isCut(shots[it - 1], shots[it]) }.associateWith { around(it, 3) }
        if (near.isEmpty()) return emptyMap()
        val frames = near.mapValues { mutableListOf<Plane>() }
        val last = near.values.maxOf { it.last }
        var count = 0
        // From half a frame in, or rounding could make it the frame before.
        reader.read(ref.path, like.width, like.height, fps, 0.5 / fps, null, box, null, last + 1) { frame ->
            val wanted = near.filterValues { count in it }.keys
            if (wanted.isNotEmpty()) Plane.of(frame).let { plane -> wanted.forEach { frames.getValue(it) += plane } }
            count++
        }
        return near.mapNotNull { (i, range) ->
            val masks = listOf(maskAt(shots[i].refStartSec - 0.5 / refFps), maskAt(shots[i].refStartSec + 0.5 / refFps))
            val open = like.data.indices.step(3).map { it / 3 }.filter { p -> masks.none { it[p] } }.toIntArray()
            if (open.isEmpty()) return@mapNotNull null
            val changes = frames.getValue(i).zipWithNext { a, b -> change(a, b, open) }
            fun cutIn(part: IntRange): Int? {
                val from = part.first - range.first
                return ExactCuts.find(changes.drop(from).take(part.last - part.first), JUMP)?.let { part.first + it + 1 }
            }
            (cutIn(range) ?: cutIn(around(i, 1)))?.let { i to it / fps }
        }.toMap()
    }

    /** Finds shots that the next one is only playing on from. */
    private suspend fun leadIn(matches: MutableList<Pair<Cut, Matched?>>) {
        for (i in matches.indices.reversed().drop(1)) {
            val (cut, found) = matches[i]
            val next = matches[i + 1].second
            if (next?.isFound != true || next.candidate.source.meta.isImage || next.reverse || next.freezes.isNotEmpty()) continue
            // In a whole film, somewhere else can look nearly the same.
            if (found?.isFound == true && (!found.candidate.source.isLong || abs(found.endSec - next.startSec) < 0.1)) continue
            val led = carryOn(cut.shot, cut.durationSec, next, next.startSec - cut.durationSec * next.speed)
                ?.let { lineUp(cut.shot, cut.durationSec, it) }?.takeIf { it.isFound } ?: continue
            if (found?.isFound == true && found.rank >= led.rank) continue
            matches[i] = cut to led
            log(68f, "Matched shot ${i + 1}", "      Shot ${i + 1}, leading into the next: ${describe(led)}")
        }
    }

    /**
     * Finds shots that the original only cuts to well after the reference does, by their second half.
     *
     * The edit may have been made from a longer version of the scene. What's there of
     * it is right, and its first frame is the nearest there is to what came before.
     */
    private suspend fun holdUntilThere(matches: MutableList<Pair<Cut, Matched?>>, pieces: Set<Cut>, autoTiming: Boolean) {
        for (i in matches.lastIndex - 1 downTo 0) {
            val (cut, m) = matches[i]
            val (next, there) = matches[i + 1]
            // The part that's there was found, and the rest taken for another scene.
            if (cut !in pieces || next !in pieces || m?.isFound == true || cut.shot.isBlack || next.part != null || cut.durationSec > MAX_WAIT) continue
            if (there?.isFound != true || there.candidate.source.meta.isImage || there.reverse || there.freezes.isNotEmpty()) continue
            if (!isSteady(cut.shot.frames + next.shot.frames.take(1), cut.shot.mask)) continue
            val whole = Cut(cut.startSec, next.endSec, RefShot(cut.shot.frames + next.shot.frames, cut.shot.mask, cut.shot.fps))
            matches[i] = whole to there.heldFor(cut.durationSec)
            matches.removeAt(i + 1)
            log(69f, "Matched shot ${i + 1}", "      Shot ${i + 1}, once it's there: ${describe(matches[i].second)}")
        }
        for ((i, match) in matches.withIndex()) {
            val (cut, rough) = match
            if (rough == null || rough.isFound || rough.confidence < MAYBE || rough.candidate.source.meta.isImage || rough.reverse || cut.shot.isBlack) continue
            val middle = cut.shot.frames.size / 2
            if (middle / cut.shot.fps < MIN_HALF) continue
            val half = cut.from(middle)
            val offset = half.startSec - cut.startSec
            val near = Candidate(rough.candidate.source, rough.at(offset + half.durationSec / 2), half.durationSec / 2, rough.place, rough.confidence)
            val there = refine(half.shot, half.durationSec, near, autoTiming, thoroughly = true)
                ?.let { lineUp(half.shot, half.durationSec, it) }?.takeIf { it.confidence >= SURE && !it.reverse && it.freezes.isEmpty() && it.speed > 0.2 } ?: continue
            val whole = carryOn(cut.shot, cut.durationSec, there, max(0.0, there.startSec - offset * there.speed)) ?: continue
            // The start of what fits from there to the end, but for the odd frame.
            val first = (whole.fit.indexOfLast { it < NEARLY } + 1).takeIf { it in 1..<whole.fit.size } ?: continue
            val late = cut.from(cut.shot.picks[first])
            if (late.startSec > half.startSec + 0.1 || late.startSec - cut.startSec > MAX_WAIT) continue
            if (!isSteady(cut.shot.frames.take(cut.shot.picks[first] + 1), cut.shot.mask)) continue
            val start = there.startSec - (half.startSec - late.startSec) * there.speed
            val seen = carryOn(late.shot, late.durationSec, there, start) ?: continue
            matches[i] = cut to seen.heldFor(late.startSec - cut.startSec)
            log(69f, "Matched shot ${i + 1}", "      Shot ${i + 1}, once it's there: ${describe(matches[i].second)}")
        }
    }

    private fun describe(m: Matched?): String = if (m?.isFound == true) {
        "${m.candidate.source.meta.id} ${"%.2f".format(m.startSec)}-${"%.2f".format(m.endSec)}s spd=${m.speed}x " +
            "z=${"%.2f".format(m.place.zoom)} flip=${m.place.flip} rev=${m.reverse} frz=${m.freezes.size} conf=${"%.2f".format(m.confidence)}"
    } else {
        "not found so far, best conf=${"%.2f".format(m?.confidence ?: 0f)}"
    }

    /** A stretch of a film that's worth reading in full. */
    private class Place(val film: Indexed, val startSec: Double, val lengthSec: Double) {
        fun has(sec: Double) = sec in startSec + 10..startSec + lengthSec - 10
    }

    /** As much as fits in memory, with [sec] in the middle. */
    private fun placeAround(film: Indexed, sec: Double): Place {
        val length = min(MAX_STRETCH_SEC, budget(STRETCH_BYTES) / (filmFps(film.meta) * FINE_W * planeHeight(film.box, FINE_W)))
        return Place(film, (sec - length / 2).coerceIn(0.0, max(0.0, film.meta.durationSec - length)), length)
    }

    private suspend fun read(place: Place): Indexed? =
        film(place.film.meta, place.film.box, place.startSec, place.lengthSec)?.let { indexed(place.film.meta, place.film.box, it) }

    /**
     * Where in [films] these shots most likely came from, going by the keyframes.
     *
     * One keyframe that looks like one shot means little. But an edit mostly uses
     * a single scene, so the place where several of its shots have a lookalike is
     * nearly always it, even when none of them is certain.
     */
    private suspend fun likelyPlace(cuts: List<Cut>, films: List<Indexed>): Place? {
        var best = 0.0
        var place: Place? = null
        for (film in films) {
            val length = placeAround(film, 0.0).lengthSec
            val scores = cuts.mapIndexed { i, cut ->
                cut.looks.getOrPut(film) {
                    log(40f, "Finding the scene… shot ${i + 1} of ${cuts.size}", "      Comparing shot ${i + 1} with the film…")
                    looks(cut.shot, film)
                }
            }
            var from = 0.0
            while (from < film.meta.durationSec) {
                val within = film.times.indices.filter { film.times[it] in from..from + length * 0.8 }
                val tops = if (within.isEmpty()) emptyList() else scores.map { s -> within.maxBy { s[it] } to s }
                val total = tops.sumOf { (i, s) -> s[i].toDouble() }
                val middle = tops.filter { (i, s) -> s[i] > 0 }.map { (i, _) -> film.times[i] }.let { if (it.isEmpty()) 0.0 else (it.min() + it.max()) / 2 }
                if (total > best) {
                    best = total
                    place = placeAround(film, middle)
                }
                from += length / 4
            }
        }
        return place
    }

    /**
     * How much more each of the film's keyframes looks like the shot than most do.
     * A dark or blurry shot looks a bit like half the film, which says nothing.
     */
    private suspend fun looks(shot: RefShot, film: Indexed): FloatArray {
        val best = FloatArray(film.times.size)
        for (i in RecreatorVision.pickInformativeIndices(shot.frames, shot.mask, k = 2)) {
            bestOverFrames(Template(shot.frames[i], shot.mask), film, QUICK_ZOOMS).forEachIndexed { f, (_, score) -> best[f] = max(best[f], score) }
        }
        if (best.isEmpty()) return best
        val usual = max(0.5f, best.sorted()[(best.size - 1) * 19 / 20])
        return FloatArray(best.size) { max(0f, best[it] - usual) }
    }

    /**
     * Goes back for shots that weren't found in the first place looked at, or not surely,
     * if [films] have been read further since. [pieces] are those split off another shot.
     */
    private suspend fun lookCloser(
        matches: MutableList<Pair<Cut, Matched?>>, pieces: MutableSet<Cut>, films: List<Indexed>, isNew: Boolean, autoTiming: Boolean,
    ) {
        // Not found, or possibly only a lookalike.
        val left = ArrayDeque(matches.filter { (_, m) -> isNew && (m == null || !m.isFound || m.confidence < SURE) }.map { it.first })
        while (left.isNotEmpty()) {
            val cut = left.removeFirst()
            val i = matches.indexOfFirst { it.first === cut }
            log(70f, "Looking closer at shot ${i + 1}…", "      Looking closer at shot ${i + 1}…")
            val previous = matches.getOrNull(i - 1)?.second?.takeIf { it.isFound }
            val found = matchShot(cut, films, previous, autoTiming, matches[i].second)
            val split = found?.let { missedCut(cut.shot, it) }
            if (split != null && pieces.size < 2 * MAX_SPLITS) {
                val halves = listOf(cut.until(split), cut.from(split))
                pieces += halves
                matches[i] = halves[0] to null
                matches.add(i + 1, halves[1] to null)
                left.addAll(0, halves)
                continue
            }
            matches[i] = cut to found?.onWhole(films)
            log(70f, "Looking closer at shot ${i + 1}…", "      Shot ${i + 1}, looking closer: ${describe(found)}")
        }

        leadIn(matches)
        for (i in matches.indices) {
            val (cut, m) = matches[i]
            if (cut !in pieces || m?.isFound == true || cut.durationSec > MAX_GAP || cut.shot.isBlack) continue
            matches[i] = cut to (playThrough(cut, matches.getOrNull(i - 1)?.second, matches.getOrNull(i + 1)?.second) ?: continue)
        }
        holdUntilThere(matches, pieces, autoTiming)
        // By part of the picture takes three times as long, so only next to what was found.
        val been = mutableListOf<Place>()
        repeat(MAX_LOOKS) {
            fun found(i: Int) = matches.getOrNull(i)?.second?.takeIf { it.isFound }
            val place = matches.indices.filter { found(it) == null && !matches[it].first.shot.isBlack }.flatMap { listOfNotNull(found(it - 1), found(it + 1)) }.firstNotNullOfOrNull { m ->
                films.firstOrNull { it.meta === m.candidate.source.meta }?.takeIf { film -> been.none { it.film === film && it.has(m.startSec) } }
                    ?.let { placeAround(it, m.startSec) }
            } ?: return
            been += place
            log(70f, "Looking closer around ${clock(place.startSec + place.lengthSec / 2)}…", "      Looking from ${clock(place.startSec)}…")
            fun isHere(i: Int) = found(i)?.let { it.candidate.source.meta === place.film.meta && place.has(it.startSec) } == true
            matchParts(matches, listOf(read(place) ?: return@repeat), films, autoTiming) { isHere(it - 1) || isHere(it + 1) }
        }
    }

    /** A moment too short to go by, as whichever is found [before] or [after] it playing on. */
    private suspend fun playThrough(cut: Cut, before: Matched?, after: Matched?): Matched? {
        fun plain(m: Matched?) = m?.takeIf { it.isFound && !it.candidate.source.meta.isImage && !it.reverse && it.freezes.isEmpty() }
        return listOfNotNull(
            plain(before)?.let { carryOn(cut.shot, cut.durationSec, it) },
            plain(after)?.let { carryOn(cut.shot, cut.durationSec, it, it.startSec - cut.durationSec * it.speed) },
        ).maxByOrNull { it.confidence }?.apply { isGap = true }
    }

    /**
     * Goes by only part of the picture for shots that weren't found as a whole.
     *
     * The reference and the original are often two different crops of the same
     * wide shot, and then each shows some that the other doesn't.
     */
    private suspend fun matchParts(
        matches: MutableList<Pair<Cut, Matched?>>, sources: List<Indexed>, films: List<Indexed>, autoTiming: Boolean, isLikely: (Int) -> Boolean = { true },
    ) {
        val left = matches.indices.filter { matches[it].second?.isFound != true }.toMutableList()
        while (true) {
            // Finding one can make those on either side of it likely.
            val i = left.firstOrNull(isLikely) ?: return
            left -= i
            val cut = matches[i].first
            log(69f, "Looking for part of shot ${i + 1}…", "      Looking for part of shot ${i + 1}…")
            val (part, found) = matchPart(cut, sources, autoTiming) ?: continue
            matches[i] = part to found.onWhole(films)
            log(69f, "Looking for part of shot ${i + 1}…", "      Shot ${i + 1}, by part of it: ${describe(found)}")
        }
    }

    private suspend fun matchPart(whole: Cut, sources: List<Indexed>, autoTiming: Boolean): Pair<Cut, Matched>? {
        // In a fast move, being half a frame out looks like another place.
        suspend fun find(cut: Cut): Matched? = tryAll(cut, sources, null, autoTiming)?.takeIf { it.confidence >= MAYBE_PART }
            ?.let { settleExactly(cut.shot, lineUp(cut.shot, cut.durationSec, it)) }?.takeIf { it.confidence >= SURE_PART }
        for (part in PARTS) {
            val cut = whole.only(part)
            val m = find(cut) ?: continue
            // The original can cut to the scene a few frames later than the reference does.
            val first = if (m.fit[0] >= NEARLY) 0 else m.fit.indexOfFirst { it >= SURE_PART }
            if (first < 1 || cut.shot.times[first] !in MIN_HOLD..MAX_HOLD || fades(cut.shot, 0 until first)) return cut to m
            return cut to (find(cut.from(cut.shot.picks[first]))?.heldFor(cut.shot.times[first]) ?: m)
        }
        return null
    }

    /** [m] with its crop settled again, on the very frames of the original it was lined up with. */
    private suspend fun settleExactly(shot: RefShot, m: Matched): Matched {
        val src = m.candidate.source
        if (src.meta.isImage) return m
        val at = shot.times.map(m.at)
        val (planes, times) = window(src, (at.min() - 0.1).coerceAtLeast(0.0), at.max() + 0.1, src.meta.fps.coerceIn(10.0, 60.0), 300)
        if (planes.size < 2) return m
        val og = Made(at.size) { Sums(planes[nearest(times, at[it])]) }
        val fitting = shot.times.indices.filter { m.fit[it] >= NEARLY }.ifEmpty { return m }
        val used = List(min(6, fitting.size)) { fitting[it * fitting.size / min(6, fitting.size)] }
        val place = settle(shot, used, used.map(og::get), m.place)
        val fit = shot.times.indices.map { shot.fit(it, shot.grid.original(og[it], place, shot.gridMask)) }
        val settled = Matched(m.candidate, place, m.startSec, m.endSec, m.speed, m.reverse, m.freezes, fit, m.motion, m.at)
        return maxOf(m, settled, compareBy { it.confidence })
    }

    /** This, after its first frame has been shown for [sec]. */
    private fun Matched.heldFor(sec: Double): Matched {
        if (reverse || freezes.isNotEmpty()) return this
        return Matched(
            candidate, place, startSec, endSec, speed, reverse, listOf(FreezeSegment(0.0, startSec, sec)), fit, motion,
        ) { at(max(0.0, it - sec)) }
    }

    /** The same, with the original from [from] to [to] at hand, unless all of it already is. */
    private suspend fun Matched.reading(from: Double, to: Double): Matched {
        val src = candidate.source
        val start = from.coerceAtLeast(0.0)
        val film = (if (src.film == null) film(src.meta, src.box, start, to - start) else null) ?: return this
        return onWhole(listOf(Indexed(src.meta, src.box, src.frames, src.times, src.detail, film)))
    }

    /** Lets go of the stretch of film this was found in, which is big. */
    private fun Matched.onWhole(films: List<Indexed>): Matched {
        val whole = films.firstOrNull { it.meta === candidate.source.meta } ?: return this
        val c = Candidate(whole, candidate.atSec, candidate.refSec, candidate.place, candidate.score)
        return Matched(c, place, startSec, endSec, speed, reverse, freezes, fit, motion, at)
    }

    /** The same clip playing on, so really one shot. */
    private fun continues(before: ShotPlan, m: Matched, place: Placement): Boolean =
        !before.isMissing && before.sourceId == m.candidate.source.meta.id && before.speed == m.speed &&
            !before.reverse && !m.reverse && before.flip == place.flip &&
            before.freezeSegments.isEmpty() && m.freezes.isEmpty() &&
            abs(before.ogEndSec - m.startSec) < 0.02 && abs(before.crop.zoom / place.zoom - 1) < 0.04 &&
            abs(before.crop.centerXNorm - place.cx) < 0.04 && abs(before.crop.centerYNorm - place.cy) < 0.04

    // ------------------------------------------------------------------
    // Originals
    // ------------------------------------------------------------------

    private suspend fun index(src: SourceMeta, all: List<SourceMeta>): Indexed {
        val box = src.activeBox ?: ActiveBox.full(src.width, src.height)
        val h = planeHeight(box, COARSE_W)
        if (src.isImage) {
            val fineH = planeHeight(box, FINE_W)
            val frame = read(src.path, FINE_W, fineH, 0.0, 0.0, null, null, null, 1).map { Plane.of(it) }
            return Indexed(
                src, box, Stills(COARSE_W, h, frame.map { bytes(it.resized(COARSE_W, h)) }), frame.map { 0.0 }, Detail.ALL,
                Film(1.0, Stills(FINE_W, fineH, frame.map(::bytes))),
            )
        }
        val seconds = all.filter { !it.isImage }.sumOf { it.durationSec * filmFps(it) }
        if (seconds * FINE_W * planeHeight(box, FINE_W) <= budget(FILM_BYTES)) {
            film(src, box, 0.0, null)?.let { return indexed(src, box, it) }
        }
        val long = src.durationSec >= LONG_SEC
        if (!long) {
            val most = looks(src.durationSec)
            val fps = RecreatorSampling.evenFps(src.durationSec, most, maxFps = 4.0)
            val frames = read(src.path, COARSE_W, h, fps, 0.0, null, box, null, most).map { bytes(Plane.of(it)) }
            return Indexed(
                src, box, Stills(COARSE_W, h, frames),
                RecreatorSampling.frameTimes(frames.size, fps, 0.0, src.durationSec), Detail.ALL, null,
            )
        }

        // Decoding every frame of a film would take longer than the rest put together,
        // but its keyframes are quick. Every one is kept: they tend to fall on cuts,
        // so leaving some out means whole scenes are never seen.
        val films = all.count { !it.isImage && it.durationSec >= LONG_SEC }
        val budget = (budget(INDEX_BYTES) / films / (COARSE_W * h)).toInt()
        val fps = RecreatorSampling.evenFps(src.durationSec, budget, maxFps = 2.0)
        val frames = ArrayList<ByteArray>()
        val times = ArrayList<Double>()
        var last: ByteArray? = null
        var count = 0
        val tenth = max(1, (src.durationSec * fps / 10).toInt())
        reader.read(src.path, COARSE_W, h, fps, 0.0, null, box, "nokey", budget) { frame ->
            // Each is repeated until the next one.
            if (last?.contentEquals(frame.data) != true) {
                frames += bytes(Plane.of(frame))
                times += count / fps
            }
            last = frame.data
            if (++count % tenth == 0) log(28f, "Reading the film… ${min(100, count / tenth * 10)}%", "      Read up to ${clock(count / fps)}")
        }
        return Indexed(src, box, Stills(COARSE_W, h, frames), times, Detail.KEYFRAMES, null)
    }

    /**
     * All of a [film], down to its shortest scenes.
     *
     * Takes minutes, but only once however many references there are. Frames that no
     * others build on are left out, which nearly halves the work.
     */
    private suspend fun readThrough(film: Indexed, films: Int): Indexed {
        val src = film.meta
        val h = film.frames.h
        val budget = (budget(MOMENTS_BYTES) / films / (COARSE_W * h)).toInt()
        val frames = ArrayList<ByteArray>()
        val times = ArrayList<Double>()
        var least = 2.0
        fun differs(a: ByteArray, b: ByteArray) = a.indices.sumOf { abs((a[it].toInt() and 0xFF) - (b[it].toInt() and 0xFF)) } > least * a.size
        val fps = 2.0
        var count = 0
        val tenth = max(1, (src.durationSec * fps / 10).toInt())
        reader.read(src.path, COARSE_W, h, fps, 0.0, null, film.box, "noref", Int.MAX_VALUE) { frame ->
            val picture = bytes(Plane.of(frame))
            if (frames.isEmpty() || differs(frames.last(), picture)) {
                frames += picture
                times += count / fps
            }
            // Out of room, so scenes where little changes make do with fewer.
            while (frames.size > budget) {
                least *= 1.3
                val kept = mutableListOf(0)
                for (i in 1..frames.lastIndex) if (differs(frames[kept.last()], frames[i])) kept += i
                for ((to, from) in kept.withIndex()) {
                    frames[to] = frames[from]
                    times[to] = times[from]
                }
                frames.subList(kept.size, frames.size).clear()
                times.subList(kept.size, times.size).clear()
            }
            if (++count % tenth == 0) log(69f, "Looking through the whole film, which takes a few minutes… ${min(100, count / tenth * 10)}%", "      Read through to ${clock(count / fps)}")
        }
        return if (frames.isEmpty()) film else Indexed(src, film.box, Stills(COARSE_W, h, frames), times, Detail.MOMENTS, null)
    }

    private fun filmFps(src: SourceMeta) = src.fps.coerceIn(5.0, 30.0)

    /** All of [src], or a stretch of it. */
    private suspend fun film(src: SourceMeta, box: ActiveBox, from: Double, lengthSec: Double?): Film? {
        val h = planeHeight(box, FINE_W)
        val fps = filmFps(src)
        val frames = ArrayList<ByteArray>()
        // Whether it fits was worked out from its length, and files can be wrong about that.
        val most = (budget(FILM_BYTES) / (FINE_W * h)).toInt() + 1
        reader.read(src.path, FINE_W, h, fps, from, lengthSec, box, null, most) { frames += bytes(Plane.of(it)) }
        return if (frames.isEmpty()) null else Film(fps, Stills(FINE_W, h, frames), from)
    }

    private fun indexed(src: SourceMeta, box: ActiveBox, film: Film): Indexed {
        val h = planeHeight(box, COARSE_W)
        val length = film.endSec - film.startSec
        val fps = min(4.0, looks(length) / length.coerceAtLeast(0.1))
        val picks = generateSequence(0.0) { it + 1 / fps }.takeWhile { it < length }.map { film.index(film.startSec + it) }.toList()
        val frames = picks.map { bytes(film.stills.plane(it).resized(COARSE_W, h)) }
        return Indexed(src, box, Stills(COARSE_W, h, frames), picks.map(film::time), Detail.ALL, film)
    }

    /** Brightness between two moments, as close to [fps] as there is. */
    private suspend fun window(src: Indexed, from: Double, to: Double, fps: Double, maxFrames: Int): Pair<List<Plane>, DoubleArray> {
        val film = src.film
        // A stretch of a film may not reach far enough; the whole of a short one always does.
        val covers = film != null && (film.startSec == 0.0 || from >= film.startSec) &&
            (to <= film.endSec || film.endSec >= src.meta.durationSec - 0.5)
        if (film != null && covers) {
            val step = max(1, (film.fps / fps).roundToInt())
            val picks = (film.index(from)..film.index(to) step step).take(maxFrames)
            return Made(picks.size) { film.stills.plane(picks[it]) } to DoubleArray(picks.size) { film.time(picks[it]) }
        }
        val frames = ArrayList<Plane>()
        reader.read(src.meta.path, FINE_W, planeHeight(src.box, FINE_W), fps, from, to - from, src.box, null, maxFrames) { frames += Plane.of(it) }
        return frames to DoubleArray(frames.size) { from + it / fps }
    }

    // ------------------------------------------------------------------
    // Finding the captions
    // ------------------------------------------------------------------

    /**
     * Where a caption is, on a larger picture than anything else here needs: thin
     * letters blur into what's behind them when shrunk, and then count as picture.
     */
    private class Captions(val w: Int, val h: Int, val mask: BooleanArray) {
        /** What [box], of a [fullW] x [fullH] frame, has of it, on a picture the size of [like]. */
        fun within(box: ActiveBox, fullW: Int, fullH: Int, like: RgbFrame): BooleanArray = BooleanArray(like.width * like.height) { i ->
            val x0 = ((box.x + i % like.width * box.w / like.width.toDouble()) * w / fullW).toInt()
            val x1 = ((box.x + (i % like.width + 1) * box.w / like.width.toDouble()) * w / fullW).roundToInt().coerceIn(x0 + 1, max(x0 + 1, w))
            val y0 = ((box.y + i / like.width * box.h / like.height.toDouble()) * h / fullH).toInt()
            val y1 = ((box.y + (i / like.width + 1) * box.h / like.height.toDouble()) * h / fullH).roundToInt().coerceIn(y0 + 1, max(y0 + 1, h))
            var covered = 0
            for (y in y0 until min(y1, h)) for (x in x0 until min(x1, w)) if (mask[y * w + x]) covered++
            covered > 0
        }
    }

    /** The captions there from start to end. */
    private suspend fun captions(ref: VideoMeta): Captions {
        val w = min(TEXT_W, even(ref.width))
        val h = even(ref.height * w / ref.width)
        val finder = RecreatorVision.CaptionFinder(w, h, brightOnly = true)
        reader.read(ref.path, w, h, RecreatorSampling.evenFps(ref.durationSec, 40, 8.0), 0.0, null, null, null, 40, finder::add)
        return Captions(w, h, finder.mask())
    }

    /** The captions that stay from each of [cuts] to the next. */
    private suspend fun captionsAcross(ref: VideoMeta, box: ActiveBox, cuts: List<IntRange>, refFps: Double): List<Captions> {
        val w = min(TEXT_W, even(box.w))
        val h = even(box.h * w / box.w)
        val fps = min(refFps, 10.0)
        val near = cuts.map { cut -> (cut.first / refFps * fps + 0.999).toInt()..((cut.last - 0.5) / refFps * fps).toInt() }
        val picks = near.zipWithNext { a, b ->
            // Close to the cut, as captions can fade in or change during a shot. And as many
            // from either side, or a longer shot would decide by itself.
            val before = max(a.first, a.last - (2 * fps).toInt())..a.last
            val after = b.first..min(b.last, b.first + (2 * fps).toInt())
            val n = min(10, min(before.count(), after.count()))
            listOf(before, after).flatMap { near -> List(n) { near.first + it * near.count() / n } }.toSet()
        }
        val masks = arrayOfNulls<BooleanArray>(picks.size)
        // One frame counts for two of them at most, so no more are ever under way.
        val finders = HashMap<Int, RecreatorVision.CaptionFinder>()
        var i = 0
        reader.read(ref.path, w, h, fps, 0.0, null, box, null, Int.MAX_VALUE) { frame ->
            for (k in picks.indices) if (i in picks[k]) {
                val finder = finders.getOrPut(k) { RecreatorVision.CaptionFinder(w, h, brightOnly = true) }
                finder.add(frame)
                if (i == picks[k].max()) masks[k] = finders.remove(k)!!.mask()
            }
            i++
        }
        return masks.map { Captions(w, h, it ?: BooleanArray(w * h)) }
    }

    // ------------------------------------------------------------------
    // Finding the picture
    // ------------------------------------------------------------------

    private suspend fun choosePictureBox(layout: List<RgbFrame>, ref: VideoMeta, indexed: List<Indexed>, captions: Captions): ActiveBox {
        val planes = layout.map { Plane.of(it) }
        val options = pictureBoxes(layout, planes)
        val picked = if (options.size == 1) options.single() else {
            val step = max(1, layout.size / 6)
            val chosen = layout.indices.filter { it % step == step / 2 }.take(6)
            val spotted = lookalikes(chosen.map { layout[it] }, options, indexed, captions)
            options.map { b ->
                val crops = layout.map { RecreatorVision.crop(it, b) }
                val mask = either(RecreatorVision.buildTextIgnoreMask(crops), captions.within(b, layout.first().width, layout.first().height, crops.first()))
                // Summed, not averaged: a reference may well contain shots that
                // aren't in the originals, and those say nothing about the box.
                val shot = RefShot(chosen.map { crops[it] }, mask, 1.0)
                val evidence = chosen.indices.sumOf { i ->
                    val tpl = Template(shot.frames[i], mask)
                    // At a glance even the wrong box looks like something in a film.
                    // Up close only the right one does.
                    val best = spotted[i].flatMap { (src, at) ->
                        bestOverFrames(tpl, src, QUICK_ZOOMS, at).mapIndexed { f, (place, score) ->
                            Candidate(src, src.times[at[f]], i.toDouble(), place, score)
                        }.sortedByDescending { it.score }.take(SHORTLIST)
                    }.maxOfOrNull { closeness(shot, it) } ?: 0f
                    // Most frames aren't near any keyframe of a film, so two that surely
                    // fit have to outweigh six that vaguely do.
                    max(0.0, best - 0.5).pow(3)
                }
                b to evidence
            }.sortedByDescending { it.first.w * it.first.h }
                // The largest that does about as well as the best. Cutting off
                // picture is a loss; a smaller piece always matches a little easier.
                .let { scored ->
                    val top = scored.maxOf { it.second }
                    scored.first { it.second >= top * 0.75 }.first
                }
        }
        val sx = ref.width.toDouble() / layout.first().width
        val sy = ref.height.toDouble() / layout.first().height
        val x = (picked.x * sx).roundToInt().let { it - it % 2 }.coerceIn(0, max(0, ref.width - 16))
        val y = (picked.y * sy).roundToInt().let { it - it % 2 }.coerceIn(0, max(0, ref.height - 16))
        return ActiveBox(x, y, even((picked.w * sx).roundToInt().coerceIn(16, ref.width - x)), even((picked.h * sy).roundToInt().coerceIn(16, ref.height - y)))
    }

    /**
     * The few pictures of each original that look most like each of [frames].
     *
     * Goes by the part all the [boxes] share, which is picture whichever is right,
     * so that a long film has to be searched only once rather than for every box.
     */
    private suspend fun lookalikes(
        frames: List<RgbFrame>, boxes: List<ActiveBox>, indexed: List<Indexed>, captions: Captions,
    ): List<List<Pair<Indexed, List<Int>>>> {
        val x = boxes.maxOf { it.x }
        val y = boxes.maxOf { it.y }
        val shared = ActiveBox(x, y, boxes.minOf { it.x + it.w } - x, boxes.minOf { it.y + it.h } - y)
            .takeIf { it.w >= frames.first().width * 0.25 && it.h >= frames.first().height * 0.12 }
            ?: boxes.minBy { it.w * it.h }
        val crops = frames.map { RecreatorVision.crop(it, shared) }
        val mask = either(RecreatorVision.buildTextIgnoreMask(crops), captions.within(shared, frames.first().width, frames.first().height, crops.first()))
        return crops.map { crop ->
            val tpl = Template(crop, mask)
            indexed.map { src ->
                val scores = bestOverFrames(tpl, src, QUICK_ZOOMS).map { it.second }
                src to scores.indices.sortedByDescending { scores[it] }.take(LONGLIST)
            }
        }
    }

    // ------------------------------------------------------------------
    // Scenes that flash by
    // ------------------------------------------------------------------

    /** From when to when scenes flash by a frame or a few each, or two take turns. In whole frames of the output. */
    private suspend fun bursts(ref: VideoMeta, box: ActiveBox): List<ClosedFloatingPointRange<Double>> {
        val w = 48
        val h = planeHeight(box, w)
        // All of the reference's own frames, or some of the scenes wouldn't be seen.
        val fps = ref.fps.coerceIn(10.0, 60.0)
        val open = IntArray(w * h) { it }
        val changes = mutableListOf<Double>()
        var last: Plane? = null
        reader.read(ref.path, w, h, fps, 0.0, null, box, null, Int.MAX_VALUE) { frame ->
            val plane = Plane.of(frame)
            // A scene fading out changes a lot for how little there's left of it.
            changes += last?.takeIf { a -> open.sumOf { abs(a.v[it] - plane.v[it]).toDouble() } / open.size >= 5 }?.let { change(it, plane, open) } ?: 0.0
            last = plane
        }
        return findBursts(changes, fps).map { (it.first / fps * OUT_FPS).roundToInt() / OUT_FPS..((it.last + 1) / fps * OUT_FPS).roundToInt() / OUT_FPS }
    }

    /**
     * Finds each of the scenes in [burst] by itself, and puts them in [matches].
     *
     * Leaves it alone when they aren't in the originals. Then it's a glitch, or
     * a clip that was never added.
     */
    private suspend fun splitBurst(
        burst: ClosedFloatingPointRange<Double>, ref: VideoMeta, box: ActiveBox, matches: MutableList<Pair<Cut, Matched?>>,
        sources: List<Indexed>, autoTiming: Boolean,
    ) {
        val (from, to) = burst.start to burst.endInclusive
        val around = matches.filter { (cut, _) -> cut.endSec > from + 0.01 && cut.startSec < to - 0.01 }
        // Halving one of these isn't as simple as the rest.
        if (around.isEmpty() || around.any { (_, m) -> m?.isFound == true && (m.reverse || m.freezes.isNotEmpty() || m.candidate.source.meta.isImage) }) return
        val first = around.first().first.shot
        val mask = around.map { it.first.shot.mask }.filter { it.size == first.mask.size }.reduce(::either)
        val w = first.frames.first().width
        val h = first.frames.first().height
        val open = mask.indices.filter { !mask[it] }.toIntArray()
        if (open.isEmpty() || around.any { it.first.part != null }) return

        // Two frames of the reference for each of the output when it has that many, as scenes
        // can take turns on every one of them. Always taking the first would only show one scene.
        val each = if (ref.fps > 1.5 * OUT_FPS) 2 else 1
        val count = ((to - from) * OUT_FPS).roundToInt()
        val all = read(ref.path, w, h, OUT_FPS * each, from, to - from, box, null, count * each)
        val shown = mutableListOf<RgbFrame>()
        for (pair in all.chunked(each)) {
            val previous = shown.lastOrNull()?.let { Plane.of(it) }
            shown += if (previous == null || change(previous, Plane.of(pair[0]), open) >= JUMP) pair[0] else pair.last()
        }
        val flashes = mutableListOf<Cut>()
        var start = 0
        for (i in 1..shown.size) {
            if (i < shown.size && change(Plane.of(shown[i - 1]), Plane.of(shown[i]), open) < JUMP) continue
            // Any scrap of less than half a frame beside them goes with the first and last.
            val begins = if (start == 0) around.first().first.startSec.takeIf { abs(it - from) < 0.5 / OUT_FPS } else null
            val ends = if (i == shown.size) around.last().first.endSec.takeIf { abs(it - to) < 0.5 / OUT_FPS } ?: to else null
            flashes += Cut(begins ?: (from + start / OUT_FPS), ends ?: (from + i / OUT_FPS), RefShot(shown.subList(start, i), mask, OUT_FPS))
            start = i
        }

        val found = HashMap<Cut, Matched>()
        /** [flash] as [m] playing on, which started at [refSec] of the reference. */
        suspend fun playing(flash: Cut, m: Matched, refSec: Double): Matched? =
            carryOn(flash.shot, flash.durationSec, m, m.startSec + (flash.startSec - refSec) * m.speed)?.apply { isGap = true }
        for ((i, near) in around.withIndex()) {
            val (cut, m) = near
            if (m?.isFound != true) continue
            val here = flashes.filter { flash -> !flash.shot.isBlack && max(0, around.indexOfLast { it.first.startSec <= flash.startSec + 0.02 }) == i }
            if (here.isEmpty()) continue
            fun at(sec: Double) = m.startSec + (sec - cut.startSec) * m.speed
            // Read once for all of them, as starting to read takes far longer than the few frames themselves.
            val read = m.reading(at(here.first().startSec) - 0.3, at(here.last().endSec) + 0.3)
            for (flash in here) playing(flash, read, cut.startSec)?.let { found[flash] = it.onWhole(listOf(m.candidate.source)).apply { isGap = true } }
        }
        // A fast move jumps as much from frame to frame, but is still the same scene.
        val foreign = flashes.filter { !it.shot.isBlack && (found[it]?.confidence ?: 0f) < NEARLY }
        // Where the scene mostly just plays on, the odd frame that doesn't is an effect.
        if (foreign.isEmpty() || foreign.size * 4 < flashes.size) return
        log(71f, "Looking for ${foreign.size} scenes that flash by…", "      ${foreign.size} scene(s) flash by from ${"%.2f".format(from)}s…")
        val places = HashMap<Cut, List<Candidate>>()
        // A closer look takes seconds each, and hardly ever finds one that nothing comes near.
        val isRead = sources.all { it.detail == Detail.MOMENTS }
        fun isLikely(flash: Cut) = !isRead || places[flash]?.any { it.score >= NEARLY } != false
        // When none of just over half of them is likely, the rest needn't be looked for.
        val many = if (foreign.size < MIN_HALVED) foreign.size else foreign.size / 2 + 1
        for (some in foreign.indices.sortedBy { it % 2 }.map(foreign::get).chunked(many)) {
            if (foreign.count(::isLikely) * 2 < foreign.size) return
            val near = sources.filter { it.detail == Detail.MOMENTS }.map { flashPlaces(some, it) }
            some.forEachIndexed { i, flash -> places[flash] = near.flatMap { it[i] } }
        }
        val likely = foreign.filter(::isLikely)
        if (likely.size * 2 < foreign.size) return
        val new = mutableMapOf<Cut, Matched>()
        for ((i, flash) in likely.withIndex()) {
            // Not enough of them left to make up half.
            if ((new.size + likely.size - i) * 2 < foreign.size) return
            // The same scene can be back a few frames later.
            val back = new.entries.filter { flash.startSec - it.key.startSec < 0.5 }.firstNotNullOfOrNull { (other, m) ->
                playing(flash, m, other.startSec)?.takeIf { it.confidence >= FOUND }
            }
            val it = back ?: tryAll(flash, sources, null, false, places[flash])?.takeIf { it.confidence >= SURE } ?: continue
            val same = found[flash]
            if (same != null && same.candidate.source.meta === it.candidate.source.meta && abs(same.startSec - it.startSec) < ELSEWHERE) continue
            new[flash] = it.apply { isGap = true }
        }
        found += new
        val sure = new.size
        log(71f, "Looking for scenes that flash by…", "      Found $sure of them")
        if (sure * 2 < foreign.size) return

        val pieces = mutableListOf<Pair<Cut, Matched?>>()
        for (flash in flashes) {
            val m = found[flash]
            val before = pieces.lastOrNull()
            // Rather than a flash of black where one wasn't found, the one before it stays a little longer.
            if (m == null && !flash.shot.isBlack && before?.second != null) {
                val (cut, on) = before
                val longer = Cut(cut.startSec, flash.endSec, RefShot(cut.shot.frames + flash.shot.frames, mask, OUT_FPS))
                pieces[pieces.lastIndex] = longer to on!!.over(cut, longer).apply { isGap = true }
            } else pieces += flash to m
        }
        val at = matches.indexOf(around.first())
        val (before, after) = matches.getOrNull(at - 1)?.second to matches.getOrNull(at + around.size)?.second
        matches.removeAll(around)
        suspend fun rest(of: Pair<Cut, Matched?>, start: Double, end: Double, before: Matched?, after: Matched?): List<Pair<Cut, Matched?>> {
            val (cut, m) = of
            if (end - start < 0.5 / OUT_FPS) return emptyList()
            val frames = cut.shot.frames
            val i = ((start - cut.startSec) * cut.shot.fps).roundToInt().coerceIn(0, frames.lastIndex)
            val left = Cut(start, end, RefShot(frames.subList(i, ((end - cut.startSec) * cut.shot.fps).roundToInt().coerceIn(i + 1, frames.size)), cut.shot.mask, cut.shot.fps))
            if (m?.isFound == true) return listOf(left to m.over(cut, left))
            return listOf(left to if (left.durationSec > MAX_GAP || left.shot.isBlack) null else playThrough(left, before, after))
        }
        matches.addAll(
            at, rest(around.first(), around.first().first.startSec, from, before, pieces.first().second) + pieces +
                rest(around.last(), to, around.last().first.endSec, pieces.last().second, after),
        )
    }

    /** What this, found for [cut], is for [other], which overlaps it. */
    private fun Matched.over(cut: Cut, other: Cut): Matched {
        val from = startSec + (other.startSec - cut.startSec) * speed
        val at = { t: Double -> from + t * speed }
        return Matched(
            candidate, place, from, at(other.durationSec), speed, reverse, freezes,
            other.shot.times.map { t -> fit[cut.shot.times.indices.minBy { abs(cut.startSec + cut.shot.times[it] - other.startSec - t) }] }, motion, at,
        )
    }

    /** Where in a [film] that's been read through each of [flashes] could be, going over it once for all of them. */
    private suspend fun flashPlaces(flashes: List<Cut>, film: Indexed): List<List<Candidate>> = withContext(Dispatchers.Default) {
        val templates = flashes.map { Template(it.shot.frames.first(), it.shot.mask) }
        val quick = QUICK_ZOOMS.toList().mapNotNull { z -> templates.map { it.at(z, film.frames.w, film.frames.h, QUICK_POINTS) ?: return@mapNotNull null } }
        val scores = film.times.indices.chunked(64).map { part -> async { part.map { glanceAll(quick, flashes.size, film.frames.plane(it), HOPELESS_FLASH) } } }.awaitAll().flatten()
        flashes.mapIndexed { k, flash ->
            async {
                val zooms = ZOOMS.toList().mapNotNull { templates[k].at(it, film.frames.w, film.frames.h) }
                val best = mutableListOf<Candidate>()
                for (f in scores.indices.sortedByDescending { scores[it][k] }.take(LONGLIST)) {
                    val sums = listOf(Sums(film.frames.plane(f)))
                    val place = settle(flash.shot, listOf(0), sums, glance(zooms, film.frames.plane(f)).first)
                    best += Candidate(film, film.times[f], 0.0, place, flash.shot.fit(0, flash.shot.grid.original(sums[0], place, flash.shot.gridMask)))
                }
                // Neighbours show the same moment, and are looked at along with it.
                best.sortedByDescending { it.score }.fold(emptyList<Candidate>()) { kept, c -> if (kept.any { abs(it.atSec - c.atSec) < 1.0 }) kept else kept + c }
            }
        }.awaitAll()
    }

    // ------------------------------------------------------------------
    // One shot
    // ------------------------------------------------------------------

    /** With a [part], [shot] is only that much of the picture. */
    private class Cut(val startSec: Double, val endSec: Double, val shot: RefShot, val part: Part? = null) {
        val durationSec: Double get() = endSec - startSec

        fun only(part: Part): Cut {
            val w = shot.frames.first().width
            val h = shot.frames.first().height
            val b = ActiveBox((part.x * w).roundToInt(), (part.y * h).roundToInt(), (part.w * w).roundToInt(), (part.h * h).roundToInt())
            val mask = BooleanArray(b.w * b.h) { shot.mask[(b.y + it / b.w) * w + b.x + it % b.w] }
            return Cut(startSec, endSec, RefShot(shot.frames.map { RecreatorVision.crop(it, b) }, mask, shot.fps), part)
        }

        /** Only the frames before [frame]. */
        fun until(frame: Int) =
            Cut(startSec, startSec + frame / shot.fps, RefShot(shot.frames.take(frame), shot.mask, shot.fps), part)

        /** Without the frames before [frame]. */
        fun from(frame: Int) =
            Cut(startSec + frame / shot.fps, endSec, RefShot(shot.frames.drop(frame), shot.mask, shot.fps), part)

        /** Where the whole picture goes when [m] is where [part] of it was found, as near as the original reaches. */
        fun placed(m: Matched): Placement {
            val part = part ?: return m.place
            val w = m.candidate.source.box.w.toDouble()
            val h = m.candidate.source.box.h.toDouble()
            val ar = shot.frames.first().width.toDouble() / shot.frames.first().height
            val partH = min(h, w / ar) / m.place.zoom
            val partW = partH * ar
            val partX = (m.place.cx * w - partW / 2).coerceIn(0.0, max(0.0, w - partW))
            val partY = (m.place.cy * h - partH / 2).coerceIn(0.0, max(0.0, h - partH))
            val wholeW = partW / part.w
            val wholeH = partH / part.h
            val before = if (m.place.flip) 1 - part.x - part.w else part.x
            return Placement(
                ((partX + (0.5 - before) * wholeW) / w).coerceIn(0.0, 1.0),
                ((partY + (0.5 - part.y) * wholeH) / h).coerceIn(0.0, 1.0),
                (min(h, w * wholeH / wholeW) / wholeH).coerceAtLeast(1.0), m.place.flip,
            )
        }

        /** How much each keyframe of a film looks like this, once worked out. */
        val looks = HashMap<Indexed, FloatArray>()
    }

    /** The frames of one shot, thinned to what the comparisons need. */
    private class RefShot(val frames: List<RgbFrame>, val mask: BooleanArray, val fps: Double) {
        val picks: List<Int> = frames.indices.toList().let { all ->
            if (all.size <= MAX_REF_SAMPLES) all else List(MAX_REF_SAMPLES) { it * (all.size - 1) / (MAX_REF_SAMPLES - 1) }
        }.let { even ->
            // The scene goes on behind a flicker to black, which says nothing about it.
            val blinks = blinks(Made(frames.size) { Plane.of(frames[it]) }, mask, fps)
            even.map { i -> (i until frames.size).first { it !in blinks } }.distinct()
        }
        val times = DoubleArray(picks.size) { picks[it] / fps }
        val isBlack: Boolean get() = mask.indices.filter { !mask[it] }.toIntArray().let { open -> frames.count { isBlack(Plane.of(it), open) } * 2 >= frames.size }
        val grid = Grid.forPicture(frames.first().width, frames.first().height)
        val gridMask = grid.mask(mask, frames.first().width, frames.first().height)
        val vectors: List<FloatArray> = picks.map { grid.reference(Plane.of(frames[it]), gridMask) }
        val details: List<FloatArray> = vectors.map { grid.detail(it, gridMask) }

        /**
         * How sure it is that these are the same picture, from 0 to 1. Broad light
         * and shade agree between plenty of unrelated scenes; the detail doesn't.
         */
        fun fit(i: Int, original: FloatArray): Float =
            0.5f * dot(vectors[i], original) + 0.5f * dot(details[i], grid.detail(original, gridMask))
    }

    /** Finds a shot, unless [before] is better than anything in [indexed]. [previous] is where the one ahead of it was found. */
    private suspend fun matchShot(cut: Cut, indexed: List<Indexed>, previous: Matched?, autoTiming: Boolean, before: Matched? = null): Matched? {
        if (cut.shot.isBlack) return null
        // Edits often just carry on through the original.
        val next = previous?.takeIf { !it.candidate.source.meta.isImage && !it.reverse }
            ?.let { carryOn(cut.shot, cut.durationSec, it) }
        // Its crop and speed were worked out for the shot ahead, though. If that was a very short
        // one they can be a bit off, and still fit quite well. So it has to win from the others, unless it's perfect.
        if (next != null && playsOn(next.fit) && next.speed == 1.0 && next.confidence > PERFECT) return next
        return tryAll(cut, indexed, listOfNotNull(next?.let { exactly(cut.shot, cut.durationSec, it) }, before).maxByOrNull { it.rank }, autoTiming)
    }

    /** The best match for a shot anywhere in [sources], unless [before] is better. [places] is where to look in films read through, if known. */
    private suspend fun tryAll(cut: Cut, sources: List<Indexed>, before: Matched?, autoTiming: Boolean, places: List<Candidate>? = null): Matched? {
        val shot = cut.shot
        val (through, rest) = sources.partition { it.detail == Detail.MOMENTS }
        // Those that look best up close, and whatever the most frames agreed on.
        val likely = (places ?: through.flatMap { moments(shot, it) }).let { all -> all.sortedByDescending { it.score }.take(FILM_SHORTLIST) + all.take(1) }.distinct()
        val all = if (rest.isEmpty()) emptyList() else RecreatorVision.pickInformativeIndices(shot.frames, shot.mask, k = 3).flatMap { i ->
            val tpl = Template(shot.frames[i], shot.mask)
            rest.flatMap { src ->
                bestOverFrames(tpl, src, ZOOMS).mapIndexed { f, (place, score) ->
                    Candidate(src, src.times[f], i / shot.fps, place, score)
                }
            }
        }
        val candidates = mutableListOf<Candidate>()
        for (c in all.sortedByDescending { it.score }) {
            val gap = if (c.source.meta.isImage) Double.MAX_VALUE else 0.8
            // Compared by where the shot would start, so three frames of the same
            // true match count once.
            if (candidates.none { it.source === c.source && abs((it.atSec - it.refSec) - (c.atSec - c.refSec)) < gap }) candidates += c
            if (candidates.size >= LONGLIST) break
        }
        val shortlist = likely + if (rest.none { it.isLong }) candidates.take(SHORTLIST)
        // Out of thousands of keyframes, plenty look alike at a glance.
        else candidates.map { it to closeness(shot, it) }.sortedByDescending { it.second }.take(FILM_SHORTLIST).map { it.first }
        var best = before
        for (c in shortlist) {
            currentCoroutineContext().ensureActive()
            val m = refine(shot, cut.durationSec, c, autoTiming)?.let { exactly(shot, cut.durationSec, it) } ?: continue
            if (best == null || m.rank > best.rank) best = m
            // Each try means decoding part of the film again. But a whole one can have nearly the same view elsewhere.
            if (c.source.film == null && best.confidence > if (c.source.detail == Detail.MOMENTS) PERFECT else 0.93f) break
        }
        if (best?.isFound == true || places != null) return best
        for (c in shortlist.take(FILM_SHORTLIST)) {
            currentCoroutineContext().ensureActive()
            val m = refine(shot, cut.durationSec, c, autoTiming, thoroughly = true)?.let { exactly(shot, cut.durationSec, it) } ?: continue
            if (best == null || m.rank > best.rank) best = m
        }
        return best
    }

    /**
     * Where in a [film] that's been read through the shot could be, by several of its frames.
     *
     * Any one frame has dozens of lookalikes in two hours. But only in the right place do
     * the others follow when they should. [Candidate.score] is how well they do.
     */
    private suspend fun moments(shot: RefShot, film: Indexed): List<Candidate> = withContext(Dispatchers.Default) {
        val picks = RecreatorVision.pickInformativeIndices(shot.frames, shot.mask, k = 5)
        val refSec = picks.map { it / shot.fps }
        val templates = picks.map { Template(shot.frames[it], shot.mask) }
        val quick = QUICK_ZOOMS.toList().mapNotNull { z -> templates.map { it.at(z, film.frames.w, film.frames.h, QUICK_POINTS) ?: return@mapNotNull null } }
        val scores = film.times.indices.chunked(64).map { part -> async { part.map { glanceAll(quick, picks.size, film.frames.plane(it)) } } }.awaitAll().flatten()
        // A dark frame looks a bit like half the film, which says nothing.
        val usual = picks.indices.map { k -> scores.map { it[k] }.sorted()[(scores.size - 1) * 19 / 20] }

        /** The picture on screen within a moment of [sec] that [score] likes best. */
        fun around(sec: Double, score: (Int) -> Float): Int {
            val from = film.times.binarySearch(sec - NEAR_SEC).let { if (it < 0) -it - 2 else it }.coerceAtLeast(0)
            var best = from
            var top = score(from)
            var i = from + 1
            while (i < film.times.size && film.times[i] <= sec + NEAR_SEC) {
                val s = score(i)
                if (s > top) { best = i; top = s }
                i++
            }
            return best
        }
        fun surplus(k: Int, f: Int) = max(0f, scores[f][k] - usual[k]) / (1.05f - usual[k])
        val starts = List((film.meta.durationSec * 4).toInt()) { it / 4.0 }
        val votes = starts.map { start -> picks.indices.sumOf { k -> surplus(k, around(start + refSec[k]) { scores[it][k] }).toDouble() } }
        val best = mutableListOf<Double>()
        for (i in starts.indices.sortedByDescending { votes[it] }) {
            if (best.none { abs(it - starts[i]) < 1.0 }) best += starts[i]
            if (best.size >= LONGLIST) break
        }
        best.map { start ->
            async {
                val frames = picks.indices.map { k -> around(start + refSec[k]) { scores[it][k] } }
                // The crop from the frame that shows it best, which the others then have to fit too.
                val k = picks.indices.maxBy { surplus(it, frames[it]) }
                val glance = glance(ZOOMS.toList().mapNotNull { templates[k].at(it, film.frames.w, film.frames.h) }, film.frames.plane(frames[k])).first
                val anchors = refSec.map { sec -> shot.times.indices.minBy { abs(shot.times[it] - sec) } }
                val place = settle(shot, listOf(anchors[k]), listOf(Sums(film.frames.plane(frames[k]))), glance)
                val fits = picks.indices.map { j ->
                    var top = 0f
                    around(start + refSec[j]) { f -> shot.fit(anchors[j], shot.grid.original(Sums(film.frames.plane(f)), place, shot.gridMask)).also { top = max(top, it) } }
                    top
                }
                Candidate(film, start + refSec[k], refSec[k], place, fits.average().toFloat())
            }
        }.awaitAll()
    }

    /** How well the picture [c] was spotted in fits up close. */
    private fun closeness(shot: RefShot, c: Candidate): Float {
        val anchor = shot.times.indices.minByOrNull { abs(shot.times[it] - c.refSec) } ?: return 0f
        val sums = Sums(c.source.frames.plane(c.source.times.indexOf(c.atSec)))
        return shot.fit(anchor, shot.grid.original(sums, settle(shot, listOf(anchor), listOf(sums), c.place), shot.gridMask))
    }

    /** [previous] simply continuing, for when a flash or fast move was taken for a cut. */
    private suspend fun carryOn(
        shot: RefShot, durationSec: Double, previous: Matched, from: Double = previous.endSec,
    ): Matched? {
        val src = previous.candidate.source
        val to = from + durationSec * previous.speed
        if (previous.speed <= 0.01 || from < 0 || to > src.meta.durationSec + 0.05) return null
        // A moment has only a frame or two, so then every one counts.
        val isShort = to - from < 0.3
        val room = if (isShort) 0.15 else 0.0
        val (planes, times) = window(
            src, (from - room).coerceAtLeast(0.0), to + room, src.meta.fps.coerceIn(5.0, if (isShort) 60.0 else 15.0), WINDOW_FRAMES,
        )
        if (planes.size < 2) return null
        val at = { t: Double -> from + t * previous.speed }
        val sums = Made(planes.size) { Sums(planes[it]) }
        val seen = shot.times.map { shot.grid.original(sums[nearest(times, at(it))], previous.place, shot.gridMask) }
        return Matched(
            previous.candidate, previous.place, from, to, previous.speed, false, emptyList(),
            seen.mapIndexed { i, v -> shot.fit(i, v) }, motionAgreement(shot.vectors, seen), at,
        )
    }

    /** Settles the crop and timing around [c], and says how well it fits. */
    private suspend fun refine(
        shot: RefShot, durationSec: Double, c: Candidate, autoTiming: Boolean, thoroughly: Boolean = false,
    ): Matched? {
        val src = c.source
        val anchor = shot.times.indices.minByOrNull { abs(shot.times[it] - c.refSec) } ?: return null

        if (src.meta.isImage) {
            val sums = Sums(src.film?.stills?.plane(0) ?: return null)
            val place = settle(shot, listOf(anchor), listOf(sums), c.place)
            val v = shot.grid.original(sums, place, shot.gridMask)
            return Matched(c, place, 0.0, durationSec, 1.0, false, emptyList(), shot.times.indices.map { shot.fit(it, v) }) { 0.0 }
        }

        // Room for the shot to have been sped up, or for the glance to be a little off.
        val slack = src.detail.slack
        val before = (if (autoTiming) max(c.refSec * 2.2, (durationSec - c.refSec) * 1.2) else c.refSec) + slack
        val after = (if (autoTiming) max((durationSec - c.refSec) * 2.2, c.refSec * 1.2) else durationSec - c.refSec) + slack
        val from = (c.atSec - before).coerceAtLeast(0.0)
        val to = (c.atSec + after).coerceAtMost(src.meta.durationSec)
        if (to - from < 0.1) return null
        val fps = RecreatorSampling.evenFps(to - from, WINDOW_FRAMES, maxFps = src.meta.fps.coerceIn(5.0, 15.0))
        val (planes, times) = window(src, from, to, fps, WINDOW_FRAMES)
        if (planes.size < 2) return null
        val sums = Made(planes.size) { Sums(planes[it]) }

        fun bestFrame(place: Placement): Int = sums.indices
            .filter { abs(times[it] - c.atSec) <= slack }
            .ifEmpty { sums.indices.toList() }
            .maxByOrNull { dot(shot.vectors[anchor], shot.grid.original(sums[it], place, shot.gridMask)) } ?: 0

        suspend fun matched(near: Placement): Matched {
            val place = settle(shot, listOf(anchor), listOf(sums[bestFrame(near)]), near)
            val spread = shot.times.indices.filter { it % max(1, shot.times.size / 5) == 0 }.take(6)
            val readings = alignTiming(shot, sums, times, place, autoTiming).map { timing ->
                fun originalAt(i: Int) = sums[nearest(times, timing.at(shot.times[i]))]
                // Once the times are known, several frames together pin the crop down better.
                fun placedAt(settled: Placement): Matched {
                    val seen = shot.times.indices.map { shot.grid.original(originalAt(it), settled, shot.gridMask) }
                    return Matched(
                        c, settled, timing.startSec, timing.endSec, timing.speed, timing.reverse, timing.freezes,
                        seen.mapIndexed { i, v -> shot.fit(i, v) }, motionAgreement(shot.vectors, seen), timing.at,
                    )
                }
                val m = placedAt(settle(shot, spread, spread.map(::originalAt), place))
                // Frames from another scene, or a moment out in a fast move, only drag the crop away.
                if (spread.all { m.fit[it] >= NEARLY }) m else maxOf(m, placedAt(place), compareBy { it.confidence })
            }
            val clever = readings.getOrNull(1) ?: return readings.first()
            // Anything still or slow fits odd speeds nearly as well as the right one, and
            // being half a frame out looks the same. So both get lined up exactly first.
            val simple = lineUp(shot, durationSec, readings.first())
            val exact = lineUp(shot, durationSec, clever)
            // Played much faster or slower isn't the simple answer any more.
            val margin = if (abs(simple.speed - 1) > 0.1) 1f else 0.75f
            return if (1 - exact.confidence < (1 - simple.confidence) * margin) exact else simple
        }
        if (!thoroughly) return matched(settle(shot, listOf(anchor), listOf(sums[bestFrame(c.place)]), c.place))
        // When little moves but the camera, the wrong moment can look right with the crop a bit off,
        // and the other way round. So a few moments each get their own crop too.
        val apart = max(1, (0.15 * fps).roundToInt())
        return sums.indices.filter { abs(times[it] - c.atSec) <= 0.8 && it % apart == 0 }
            .map { i -> i to settle(shot, listOf(anchor), listOf(sums[i]), c.place) }
            .maxByOrNull { (i, p) -> dot(shot.vectors[anchor], shot.grid.original(sums[i], p, shot.gridMask)) }
            ?.let { (_, p) -> matched(p) }
    }

    /**
     * [m] lined up and looked at again, on every frame of a film it covers.
     *
     * To find it, only so many were. In a fast scene that's a fit one moment and none the
     * next, which could be taken for the wrong place, or for a cut.
     */
    private suspend fun exactly(shot: RefShot, durationSec: Double, m: Matched): Matched {
        val src = m.candidate.source
        if (!src.isLong || m.confidence < MAYBE || m.freezes.isNotEmpty() || m.speed <= 0.01) return m
        val lined = lineUp(shot, durationSec, m)
        val fit = lined.fit.toMutableList()
        // Lining up did the start.
        for (part in shot.times.indices.filter { shot.times[it] > lineUpSpan(src) / m.speed }.groupBy { (shot.times[it] / 5).toInt() }.values) {
            val at = part.map { lined.at(shot.times[it]) }
            val (planes, times) = window(src, (at.min() - 0.1).coerceAtLeast(0.0), at.max() + 0.2, src.meta.fps.coerceIn(10.0, 60.0), 700)
            if (planes.isEmpty()) continue
            for ((k, i) in part.withIndex()) fit[i] = fitAt(shot, i, src, planes, times, at[k], lined.place)
        }
        return Matched(lined.candidate, lined.place, lined.startSec, lined.endSec, lined.speed, lined.reverse, lined.freezes, fit, lined.motion, lined.at)
    }

    private fun motionAgreement(ref: List<FloatArray>, og: List<FloatArray>): Float {
        fun changes(v: List<FloatArray>): List<FloatArray> {
            val mean = FloatArray(v.first().size) { k -> v.sumOf { it[k].toDouble() }.toFloat() / v.size }
            return v.map { f -> FloatArray(f.size) { f[it] - mean[it] } }
        }
        val a = changes(ref)
        val b = changes(og)
        val together = a.indices.sumOf { dot(a[it], b[it]).toDouble() } / a.size
        val sizes = sqrt(a.sumOf { dot(it, it).toDouble() } / a.size * b.sumOf { dot(it, it).toDouble() } / a.size)
        return (together / (sizes + 0.0004)).toFloat()
    }

    /**
     * Lines a match up to the frame, using every frame of the original it covers.
     *
     * Memes are often played a few percent faster than what they were cut from,
     * too little to notice but enough to end up in the wrong place.
     */
    private suspend fun lineUp(shot: RefShot, durationSec: Double, m: Matched): Matched {
        val src = m.candidate.source
        if (src.meta.isImage || m.speed <= 0.01 || m.freezes.isNotEmpty()) return m
        val fps = src.meta.fps.coerceIn(10.0, 60.0)
        val span = min(shot.frames.size / shot.fps, lineUpSpan(src) / m.speed)
        val room = 0.2 + span * m.speed * MAX_DRIFT
        val from = (min(m.at(0.0), m.at(span)) - room).coerceAtLeast(0.0)
        val to = min(src.meta.durationSec, max(m.at(0.0), m.at(span)) + room)
        val (planes, times) = window(src, from, to, fps, LINE_UP_FRAMES)
        if (planes.size < 3) return m
        val vectors = planes.map { shot.grid.original(Sums(it), m.place, shot.gridMask) }
        val within = shot.frames.indices.filter { it / shot.fps <= span }
        val used = within.filterIndexed { i, _ -> i % max(1, within.size / 20) == 0 }
            .map { it / shot.fps to shot.grid.reference(Plane.of(shot.frames[it]), shot.gridMask) }
        val fits = used.map { (_, v) -> FloatArray(vectors.size) { dot(v, vectors[it]) } }
        val direction = if (m.reverse) -1 else 1
        fun score(start: Double, speed: Double) = used.indices.sumOf { i ->
            fits[i][nearest(times, start + direction * speed * used[i].first)].toDouble()
        } / used.size

        val step = (times.last() - times.first()) / (times.size - 1)
        val reach = (0.2 / step).roundToInt()
        fun bestStart(speed: Double): Pair<Double, Double> {
            // [m] may have been right about the end of the shot instead of the start.
            val shift = (direction * (m.speed - speed) * span / step).roundToInt()
            return (min(0, shift) - reach..max(0, shift) + reach).map { m.at(0.0) + it * step }
                .map { it to score(it, speed) }.maxBy { (start, s) -> s - abs(start - m.at(0.0)) * 0.001 }
        }

        var speed = m.speed
        var (start, best) = bestStart(speed)
        // A picture that hardly moves fits everywhere; leave those where they were.
        if (best < score(m.at(0.0), speed) + 0.0008) start = m.at(0.0)
        val usualStart = start
        // The colours, or something laid over it, can keep even the right frames from fitting fully.
        val most = fits.sumOf { it.max().toDouble() } / used.size
        fun better(s: Double): Boolean =
            if (speed != m.speed) s > best else 1 - s < (1 - best) * 0.65 || s - best > 0.02 && most - s < (most - best) * 0.65
        for (percent in -DRIFT_STEPS..DRIFT_STEPS) {
            val other = m.speed * (1 + percent * MAX_DRIFT / DRIFT_STEPS)
            // A frame or two apart by the end isn't worth calling a speed change.
            if (abs(other - m.speed) * span < 2.9 * step) continue
            val (otherStart, s) = bestStart(other)
            if (better(s)) {
                best = s
                speed = (other * 1000).roundToInt() / 1000.0
                start = otherStart
            }
        }
        fun playing(from: Double, speed: Double): Matched {
            val at = { t: Double -> from + direction * speed * t }
            val first = min(at(0.0), at(durationSec)).coerceIn(0.0, max(0.0, src.meta.durationSec - 0.04))
            val last = max(at(0.0), at(durationSec)).coerceIn(first + 0.04, max(first + 0.04, src.meta.durationSec))
            return Matched(
                m.candidate, m.place, first, last, speed, m.reverse, m.freezes,
                shot.times.mapIndexed { i, t -> if (t <= span) fitAt(shot, i, src, planes, times, at(t), m.place) else m.fit[i] }, m.motion, at,
            )
        }
        val usual = playing(usualStart, m.speed)
        // A few frames that belong elsewhere can be met halfway by another speed, at the cost of all the rest.
        return if (speed == m.speed) usual else playing(start, speed).takeIf { it.confidence > usual.confidence } ?: usual
    }

    /** How well the [i]th sampled frame fits what the original shows at [sec]. */
    private fun fitAt(shot: RefShot, i: Int, src: Indexed, planes: List<Plane>, times: DoubleArray, sec: Double, place: Placement): Float {
        val near = nearest(times, sec)
        // A film and a reference rarely have the same frame rate, so which of two frames it
        // shows is down to rounding. Between those can be a lot of movement, or a light going out.
        val other = if (!src.isLong) near else (if (times[near] < sec) near + 1 else near - 1).coerceIn(times.indices)
        return setOf(near, other).maxOf { shot.fit(i, shot.grid.original(Sums(planes[it]), place, shot.gridMask)) }
    }

    /** How many seconds of an original there's room for in [lineUp], and to look either side of. */
    private fun lineUpSpan(src: Indexed) = max(MAX_LINE_UP, (LINE_UP_FRAMES / src.meta.fps.coerceIn(10.0, 60.0) - 0.4) / (1 + 2 * MAX_DRIFT))

    /** What the match looks like in the original, a picture for each sampled reference frame. */
    private suspend fun picture(shot: RefShot, m: Matched): List<RgbFrame> {
        val src = m.candidate.source
        val h = planeHeight(src.box, FINE_W)
        if (src.meta.isImage) {
            return read(src.meta.path, FINE_W, h, 0.0, 0.0, null, null, null, 1).map { cropTo(it, m.place, shot) }
        }
        val at = shot.times.map(m.at)
        val from = at.min().coerceAtLeast(0.0)
        val length = (at.max() - from).coerceAtLeast(0.2)
        val fps = RecreatorSampling.evenFps(length, 60, maxFps = 15.0)
        val frames = read(src.meta.path, FINE_W, h, fps, from, length + 0.1, src.box, null, 62)
        if (frames.isEmpty()) return emptyList()
        return at.map { cropTo(frames[((it - from) * fps).roundToInt().coerceIn(0, frames.lastIndex)], m.place, shot) }
    }

    // ------------------------------------------------------------------
    // Timing
    // ------------------------------------------------------------------

    internal class Timing(
        val startSec: Double,
        val endSec: Double,
        val speed: Double,
        val reverse: Boolean,
        val freezes: List<FreezeSegment>,
        val at: (Double) -> Double,
    )

    /** The original simply playing, then a cleverer explanation if there's a case for one. */
    private fun alignTiming(shot: RefShot, sums: List<Sums>, times: DoubleArray, place: Placement, autoTiming: Boolean): List<Timing> {
        val og = sums.map { shot.grid.original(it, place, shot.gridMask) }
        val plain = Array(shot.vectors.size) { i -> FloatArray(og.size) { j -> dot(shot.vectors[i], og[j]) } }
        val similarity = emphasiseMotion(plain, shot.vectors, og)
        val length = shot.times.last() + 1.0 / shot.fps

        // The plain reading: the original playing normally from some moment.
        fun line(start: Double, speed: Double): Double = shot.times.indices.sumOf { i ->
            val t = start + speed * shot.times[i]
            if (t < times.first() - 0.1 || t > times.last() + 0.1) -0.5 else at(similarity[i], times, t)
        } / shot.times.size
        val step = 0.5 * (times.last() - times.first()) / (times.size - 1)
        val normal = generateSequence(times.first()) { it + step }.takeWhile { it <= times.last() }
            .maxByOrNull { line(it, 1.0) } ?: times.first()
        val normalScore = line(normal, 1.0)
        val asIs = Timing(normal, normal + length, 1.0, false, emptyList()) { normal + it }
        // Too short a shot says nothing reliable about speed.
        if (!autoTiming || length < 0.6 || shot.times.size < 4) return listOf(asIs)

        val motion = DoubleArray(shot.vectors.size) { i -> if (i == 0) 0.0 else (1.0 - dot(shot.vectors[i], shot.vectors[i - 1])) * 100.0 }
        val usable = BooleanArray(shot.vectors.size) { true }
        val isStill = motion.max() < 0.15
        val forward = RecreatorVision.fitTimingModel(similarity, shot.times, times, usable, reverse = false, allowStatic = isStill, refFrameMotion = motion)
        val backward = RecreatorVision.fitTimingModel(similarity, shot.times, times, usable, reverse = true, allowStatic = false, refFrameMotion = motion)
        val fancy = if (backward.score > forward.score + 0.08f) backward else forward
        // Editing tricks are rare next to plain cuts, and rarer still together, so
        // each has to earn its place.
        val tricks = listOf(fancy.speed != 1.0, fancy.reverse, fancy.freezeSegments.isNotEmpty()).count { it }
        if (tricks == 0 || fancy.score < normalScore + 0.05 * tricks * tricks) return listOf(asIs)
        val signed = if (fancy.reverse) -fancy.speed else fancy.speed
        val placeAt: (Double) -> Double = if (fancy.freezeSegments.isEmpty()) { t -> fancy.offsetSec + signed * t } else { t ->
            heldTime(t, fancy.ogStartSec, fancy.speed, fancy.freezeSegments)
        }
        return listOf(
            asIs, Timing(fancy.ogStartSec, fancy.ogEndSec, fancy.speed, fancy.reverse, fancy.freezeSegments, placeAt),
        )
    }

    private fun heldTime(t: Double, start: Double, speed: Double, freezes: List<FreezeSegment>): Double {
        var og = start
        var at = 0.0
        for (f in freezes.sortedBy { it.refOffsetSec }) {
            if (t < f.refOffsetSec) return og + (t - at) * speed
            if (t <= f.refOffsetSec + f.durationSec) return f.ogSec
            og = f.ogSec
            at = f.refOffsetSec + f.durationSec
        }
        return og + (t - at) * speed
    }

    /**
     * Neighbouring frames of a quiet scene look nearly identical, which hides when
     * things happen. Comparing what differs from the scene's average brings it out.
     */
    private fun emphasiseMotion(plain: Array<FloatArray>, ref: List<FloatArray>, og: List<FloatArray>): Array<FloatArray> {
        val best = plain.maxOf { row -> row.max() }
        val same = og.indices.filter { j -> plain.any { it[j] > best - 0.25f } }
        if (same.size < 4) return plain
        val size = og.first().size
        val mean = FloatArray(size)
        for (j in same) for (k in 0 until size) mean[k] += og[j][k] / same.size
        fun residual(v: FloatArray) = FloatArray(size) { v[it] - mean[it] }
        val refRest = ref.map(::residual)
        val ogRest = og.map(::residual)
        fun length(v: FloatArray) = sqrt(dot(v, v))
        val ogLengths = ogRest.map(::length)
        return Array(ref.size) { i ->
            val rl = length(refRest[i])
            FloatArray(og.size) { j ->
                // The constant keeps mere compression noise from counting as motion.
                val moved = dot(refRest[i], ogRest[j]) / (rl * ogLengths[j] + 0.02f)
                0.6f * plain[i][j] + 0.4f * moved
            }
        }
    }

    /** Where to split, if the start or end of the shot fits well and the rest not at all. */
    private fun missedCut(shot: RefShot, m: Matched): Int? {
        if (shot.times.size < 8 || m.candidate.source.meta.isImage) return null
        val fit = m.fit
        val least = 4
        var bestGap = 0.35
        var at = -1
        for (k in least..fit.size - least) {
            val head = fit.subList(0, k).average()
            val tail = fit.subList(k, fit.size).average()
            if (max(head, tail) >= FOUND && abs(head - tail) > bestGap) {
                bestGap = abs(head - tail)
                at = k
            }
        }
        if (at < 0 || fades(shot, 0 until at) || fades(shot, fit.size - 1 downTo at)) return null
        return shot.picks[at].takeIf { it in 3..shot.frames.size - 3 }
    }

    /** Whether the picture comes gradually out of black over these frames and on, so was only too dark to fit. */
    private fun fades(shot: RefShot, frames: IntProgression): Boolean {
        val light = List(frames.count() * 2) { frames.first + it * frames.step }.filter { it in shot.picks.indices }
            .map { i -> Plane.of(shot.frames[shot.picks[i]]).v.average() }
        val steps = light.zipWithNext { a, b -> b - a }
        val rise = light.last() - light.first()
        // From one step to the next would be a cut.
        return light.first() < 12 && rise > 6 && steps.min() > -1 && steps.max() < rise / 2
    }

    // ------------------------------------------------------------------
    // Placement
    // ------------------------------------------------------------------

    /** Walks [start] to the crop where the given reference and original frames agree best. */
    private fun settle(shot: RefShot, refIdx: List<Int>, og: List<Sums>, start: Placement): Placement {
        fun score(p: Placement): Double {
            var sum = 0.0
            for (k in refIdx.indices) sum += dot(shot.vectors[refIdx[k]], shot.grid.original(og[k], p, shot.gridMask))
            return sum / refIdx.size
        }
        var best = start
        var bestScore = score(start)
        var step = 0.05
        while (step > 0.002) {
            var moved = false
            for ((dx, dy, dz) in MOVES) {
                val p = best.copy(
                    cx = (best.cx + dx * step).coerceIn(0.0, 1.0),
                    cy = (best.cy + dy * step).coerceIn(0.0, 1.0),
                    zoom = (best.zoom * (1 + dz * step * 1.5)).coerceIn(1.0, MAX_ZOOM),
                )
                val s = score(p)
                if (s > bestScore + 1e-5) {
                    best = p
                    bestScore = s
                    moved = true
                }
            }
            if (!moved) step /= 2
        }
        return best
    }

    private fun cropTo(frame: RgbFrame, place: Placement, shot: RefShot): RgbFrame {
        val ar = shot.frames.first().width.toDouble() / shot.frames.first().height
        val c = RecreatorVision.crop(frame, RecreatorVision.aspectCropBox(frame.width, frame.height, ar, place.cx, place.cy, place.zoom))
        return if (place.flip) RecreatorVision.flipHorizontal(c) else c
    }

    private suspend fun bestOverFrames(tpl: Template, src: Indexed, zooms: DoubleArray, at: List<Int> = src.times.indices.toList()): List<Pair<Placement, Float>> =
        withContext(Dispatchers.Default) {
            val scaled = zooms.toList().mapNotNull { tpl.at(it, src.frames.w, src.frames.h) }
            // One job per core's worth rather than per frame; each is tiny.
            at.chunked(16).map { part ->
                async { part.map { glance(scaled, src.frames.plane(it)) } }
            }.awaitAll().flatten()
        }

    private suspend fun toPlan(
        id: Int,
        cut: Cut,
        box: ActiveBox,
        m: Matched?,
        isFound: Boolean,
        sources: List<SourceMeta>,
    ): ShotPlan {
        val shot = cut.shot
        val duration = cut.durationSec
        val src = m?.candidate?.source?.meta ?: sources.first()
        val timed = m != null && !src.isImage
        val place = if (isFound) cut.placed(m!!) else null
        return ShotPlan(
            id = id,
            refStartSec = cut.startSec,
            refEndSec = cut.endSec,
            sourceId = src.id,
            ogStartSec = if (timed) m!!.startSec else 0.0,
            ogEndSec = if (timed) m!!.endSec else duration,
            speed = if (timed && isFound) m!!.speed else 1.0,
            reverse = timed && isFound && m!!.reverse,
            flip = place?.flip == true,
            freezeSegments = if (timed && isFound) m!!.freezes else emptyList(),
            crop = if (place != null) CropSpec(place.cx, place.cy, place.zoom) else CropSpec(),
            activeBox = box,
            confidence = (m?.confidence ?: 0f).toDouble().coerceIn(0.0, 1.0),
            matchMethod = when {
                !isFound -> ShotPlan.NOT_FOUND
                cut.part != null -> ShotPlan.PART_FOUND
                src.isImage -> "image_match"
                else -> "matched"
            },
            // Colours measured against the wrong scene are how a clip ends up black.
            effects = if (isFound && m!!.confidence >= GRADE) {
                RecreatorVision.detectShotEffects(shot.picks.map { shot.frames[it] }, picture(shot, m), shot.mask, shot.times.size / duration.coerceAtLeast(0.1))
            } else ShotEffects(),
        ).let { if (timed && !isFound) it.retimed() else it }
    }

    internal companion object {
        private const val LAYOUT_W = 160
        private const val COARSE_W = 80
        private const val REF_W = 96
        private const val FINE_W = 160
        private const val TEXT_W = 480
        /** From here on an original is a film: too long to look at often enough to see every scene. */
        private const val LONG_SEC = 640.0

        /** How often to look at an original of [sec]: at least every 0.8 seconds, or a short scene could be missed. */
        private fun looks(sec: Double): Int = (sec / 0.8).roundToInt().coerceIn(400, 800)
        private const val REF_BYTES = 32L * 1024 * 1024

        /** What the budgets for originals below were set for. */
        private const val USUAL_MEMORY = 256L * 1024 * 1024

        /** [bytes], or less on a phone that allows apps less memory than most. */
        private fun budget(bytes: Long): Long = min(bytes, (bytes.toDouble() * Runtime.getRuntime().maxMemory() / USUAL_MEMORY).toLong())

        private const val INDEX_BYTES = 24L * 1024 * 1024
        private const val MOMENTS_BYTES = 36L * 1024 * 1024
        private const val FILM_BYTES = 56L * 1024 * 1024
        private const val STRETCH_BYTES = 40L * 1024 * 1024
        private const val MAX_STRETCH_SEC = 150.0
        private const val MAX_LOOKS = 4

        /** Left, right and middle, for a picture that goes on past the original's edges. */
        private val PARTS = listOf(Part(0.0, 0.0, 0.65, 1.0), Part(0.35, 0.0, 0.65, 1.0), Part(0.175, 0.175, 0.65, 0.65))
        /** Less picture finds a lookalike more easily. */
        private const val SURE_PART = 0.88f
        /** Not worth lining up below this. */
        private const val MAYBE_PART = 0.5f
        private const val MIN_HOLD = 0.06
        private const val MAX_HOLD = 0.35
        private const val MAX_WAIT = 1.0
        /** Half a shot of at least this long says enough to go by. */
        private const val MIN_HALF = 0.5
        /** Below this a match in a long film could still be a lookalike. */
        private const val SURE = 0.9f
        /** Fits this well only with the right crop. */
        private const val PERFECT = 0.97f
        /** From here on it may be the right scene at the wrong moment. */
        private const val NEARLY = 0.6f
        /** Below this, not even part of the shot is likely to be there. */
        private const val MAYBE = 0.3f
        private const val MAX_REF_SAMPLES = 40
        private const val WINDOW_FRAMES = 220
        private const val SHORTLIST = 6
        private const val LONGLIST = 40
        private const val QUICK_POINTS = 140
        private const val SPREAD = 4
        private const val HOPELESS = 0.3f
        /** A flash only counts when it fits very well, so more can be ruled out. */
        private const val HOPELESS_FLASH = 0.5f
        /** Going over a film takes a while however few flashes it's for, so fewer than this are looked for at once. */
        private const val MIN_HALVED = 6
        /** How far apart, in seconds, two of a shot's frames may drift by being played a bit faster. */
        private const val NEAR_SEC = 0.6
        private const val FILM_SHORTLIST = 3
        private const val MAX_SPLITS = 40
        private const val MAX_ZOOM = 3.2
        private const val MAX_LINE_UP = 6.0
        /** Longer for an original with few frames a second, as it's their number that costs. */
        private const val LINE_UP_FRAMES = 300
        private const val MAX_BLINK = 0.11
        /** Black for this long is a scene of its own, rather than one fading. */
        private const val MIN_BLACK = 1.0
        /** What's rendered. Scenes that flash by for less than a frame of it can't all be shown. */
        private const val OUT_FPS = 30.0
        /** A few jumps in a row, this close together, aren't cuts but an effect. */
        private const val MIN_JUMPS = 4
        private const val MAX_JUMP_GAP = 0.12
        private const val MAX_BURST = 2.0
        private const val JUMP = 0.32
        /** Closer than this, in seconds, is only the same scene a bit earlier or later. */
        private const val ELSEWHERE = 2.0
        private const val MAX_GAP = 0.35
        private const val MAX_DRIFT = 0.15
        private const val DRIFT_STEPS = 15

        /** Below this a shot counts as not being in the originals at all. */
        private const val FOUND = 0.74f
        private const val GRADE = 0.82f

        private val ZOOMS = doubleArrayOf(1.0, 1.12, 1.26, 1.42, 1.6, 1.8, 2.05, 2.35, 2.7, 3.1)
        private val QUICK_ZOOMS = doubleArrayOf(1.0, 1.2, 1.45, 1.8, 2.3)

        private val MOVES = listOf(
            Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 1, 0), Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1),
        )

        /** Such as 1:10:30. */
        internal fun clock(sec: Double): String = sec.toInt().let {
            if (it >= 3600) "%d:%02d:%02d".format(it / 3600, it / 60 % 60, it % 60) else "%d:%02d".format(it / 60, it % 60)
        }

        private fun bytes(p: Plane) = ByteArray(p.v.size) { p.v[it].roundToInt().coerceIn(0, 255).toByte() }

        private fun planeHeight(box: ActiveBox, width: Int): Int =
            even((box.h * width / box.w.toDouble()).roundToInt()).coerceIn(16, width * 4)

        /** The likely fit, ignoring the odd frame under a flash or a pop-up. */
        private fun typical(fit: List<Float>): Float = fit.sorted().let { s ->
            s.subList(s.size / 5, s.size).average().toFloat()
        }.coerceIn(0f, 1f)

        private fun nearest(times: DoubleArray, t: Double): Int {
            val step = (times.last() - times.first()) / (times.size - 1)
            return ((t - times.first()) / step).roundToInt().coerceIn(0, times.lastIndex)
        }

        private fun at(row: FloatArray, times: DoubleArray, t: Double): Double {
            val step = (times.last() - times.first()) / (times.size - 1)
            val p = ((t - times.first()) / step).coerceIn(0.0, row.lastIndex.toDouble())
            val i = p.toInt().coerceAtMost(row.size - 2)
            return row[i] + (row[i + 1] - row[i]) * (p - i)
        }

        internal fun dot(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (i in a.indices) s += a[i] * b[i]
            return s
        }

        /**
         * Everywhere the picture could plausibly be within the frame, for the
         * originals to decide between.
         */
        internal fun pictureBoxes(frames: List<RgbFrame>, planes: List<Plane>): List<ActiveBox> {
            val w = planes.first().w
            val h = planes.first().h
            val flat = trimFlatBars(planes)
            val options = mutableListOf(flat)
            changingBox(planes, w, h)?.let {
                options += it
                // Dark or empty sides don't change either, but are part of the picture.
                options += it.copy(x = flat.x, w = flat.w)
            }
            options += seamBoxes(planes, w, h)
            options += RecreatorVision.detectActiveBox(frames, w, h)
            val usable = options.filter { it.w >= w * 0.25 && it.h >= h * 0.12 && !cutsPicture(it, flat, planes) }
                .ifEmpty { listOf(ActiveBox.full(w, h)) }
            return usable.fold(mutableListOf()) { kept, b -> if (kept.none { overlap(it, b) > 0.95 }) kept += b; kept }
        }

        /**
         * Whether what [box] leaves out of [all] is as much a moving picture as what it keeps.
         * The edges of a big caption look like a picture's. But bars don't move, and a
         * blurred backdrop has none of the detail.
         */
        private fun cutsPicture(box: ActiveBox, all: ActiveBox, planes: List<Plane>): Boolean {
            val w = planes.first().w
            val inside = mutableListOf<Float>()
            val outside = mutableListOf<Float>()
            var left = 0
            for (y in max(1, all.y) until min(planes.first().h - 1, all.y + all.h)) for (x in max(1, all.x) until min(w - 1, all.x + all.w)) {
                val i = y * w + x
                val isInside = x in box.x until box.x + box.w && y in box.y until box.y + box.h
                if (!isInside) left++
                if (planes.maxOf { it.v[i] } - planes.minOf { it.v[i] } <= 14f) continue
                // Bends rather than slopes, which a blur has too.
                val detail = planes.sumOf { p -> (abs(2 * p.v[i] - p.v[i - 1] - p.v[i + 1]) + abs(2 * p.v[i] - p.v[i - w] - p.v[i + w])).toDouble() }
                (if (isInside) inside else outside) += (detail / planes.size).toFloat()
            }
            if (left < all.w * all.h * 0.05 || outside.size < left * 0.3) return false
            // Letters don't move at all.
            if (inside.size.toDouble() / (box.w * box.h) < outside.size.toDouble() / left / 2) return true
            return outside.sorted()[outside.size / 2] > inside.sorted()[inside.size / 2] * 0.5f
        }

        private fun overlap(a: ActiveBox, b: ActiveBox): Double {
            val iw = (min(a.x + a.w, b.x + b.w) - max(a.x, b.x)).coerceAtLeast(0)
            val ih = (min(a.y + a.h, b.y + b.h) - max(a.y, b.y)).coerceAtLeast(0)
            val inter = (iw * ih).toDouble()
            return inter / (a.w * a.h + b.w * b.h - inter)
        }

        /** The picture in an original without any bars, given a few of its [frames]. */
        fun sourceBox(frames: List<RgbFrame>, width: Int, height: Int): ActiveBox {
            val full = ActiveBox.full(width, height)
            if (frames.isEmpty()) return full
            val small = frames.first()
            val box = trimFlatBars(frames.map { Plane.of(it) }, allowLogos = true)
            // One in from each bar: a sliver of black along the edge shows up in the video.
            fun scaled(at: Int, size: Int, real: Int, inset: Int): Int =
                if (at == 0 || at == size) at / size * real else ((at + inset) * real / size.toDouble()).roundToInt() / 2 * 2
            val x0 = scaled(box.x, small.width, width, 1)
            val y0 = scaled(box.y, small.height, height, 1)
            val x1 = scaled(box.x + box.w, small.width, width, -1)
            val y1 = scaled(box.y + box.h, small.height, height, -1)
            // Mostly black throughout, so there is no telling.
            if (x1 - x0 < width * 0.3 || y1 - y0 < height * 0.3) return full
            return ActiveBox(x0, y0, x1 - x0, y1 - y0)
        }

        /**
         * Whether a shot is the last one carrying on, from how well each frame fits.
         *
         * One bad frame is only rounding at the join. A few in a row mean the edit
         * skipped something here, however well the rest fits.
         */
        internal fun playsOn(fit: List<Float>): Boolean = typical(fit) > 0.9f && fit.count { it < 0.6f } <= 1

        /**
         * Trims only what is one even colour from edge to edge, all the way through.
         * With [allowLogos], something small that never changes may sit on it.
         */
        private fun trimFlatBars(planes: List<Plane>, allowLogos: Boolean = false): ActiveBox {
            val w = planes.first().w
            val h = planes.first().h
            val lo = FloatArray(w * h) { i -> planes.minOf { it.v[i] } }
            val hi = FloatArray(w * h) { i -> planes.maxOf { it.v[i] } }
            // In a still picture nothing changes, so that wouldn't tell a logo apart.
            val logos = allowLogos && lo.indices.count { hi[it] - lo[it] > 20f } > lo.size * 0.3
            fun even(line: List<Int>): Boolean {
                if (line.maxOf { hi[it] } - line.minOf { lo[it] } <= 12f) return true
                if (!logos) return false
                val shade = line.map { lo[it] }.sorted()[line.size / 2]
                val (bar, rest) = line.partition { lo[it] >= shade - 8 && hi[it] <= shade + 8 }
                return bar.size >= line.size * 0.7 && rest.all { hi[it] - lo[it] <= 20f }
            }
            /** How many lines from the edge are bar, going no further than [limit]. */
            fun bar(limit: Int, isEven: (Int) -> Boolean): Int {
                // Some encoders leave a stray line on the very edge.
                val from = (0..2).firstOrNull { skip -> (skip..skip + 2).all { it < limit && isEven(it) } } ?: return 0
                return (from until limit).firstOrNull { !isEven(it) } ?: limit
            }
            val maxRows = (h * 0.45).toInt()
            val maxCols = (w * 0.45).toInt()
            val top = bar(maxRows) { i -> even((0 until w).map { x -> i * w + x }) }
            val bottom = h - bar(maxRows) { i -> even((0 until w).map { x -> (h - 1 - i) * w + x }) }
            val left = bar(maxCols) { i -> even((top until bottom).map { y -> y * w + i }) }
            val right = w - bar(maxCols) { i -> even((top until bottom).map { y -> y * w + w - 1 - i }) }
            return ActiveBox(left, top, right - left, bottom - top)
        }

        /** The largest block that changes over time. Captions and bars don't. */
        private fun changingBox(planes: List<Plane>, w: Int, h: Int): ActiveBox? {
            if (planes.size < 4) return null
            val changes = BooleanArray(w * h) { i ->
                var lo = Float.MAX_VALUE
                var hi = -1f
                for (p in planes) {
                    lo = min(lo, p.v[i])
                    hi = max(hi, p.v[i])
                }
                hi - lo > 14f
            }
            fun longest(n: Int, share: (Int) -> Double): IntRange? {
                var best: IntRange? = null
                var start = -1
                for (i in 0..n) {
                    val on = i < n && share(i) > 0.18
                    if (on && start < 0) start = i
                    if (!on && start >= 0) {
                        if (best == null || i - start > best.last - best.first + 1) best = start until i
                        start = -1
                    }
                }
                return best
            }
            val rows = longest(h) { y -> (0 until w).count { changes[y * w + it] } / w.toDouble() } ?: return null
            val cols = longest(w) { x -> rows.count { changes[it * w + x] } / (rows.last - rows.first + 1.0) } ?: return null
            return ActiveBox(cols.first, rows.first, cols.last - cols.first + 1, rows.last - rows.first + 1)
        }

        /** A picture laid over a blurred copy of itself: hard edges that never move. */
        private fun seamBoxes(planes: List<Plane>, w: Int, h: Int): List<ActiveBox> {
            fun seams(n: Int, across: Int, at: (Plane, Int, Int) -> Float): List<Pair<Int, Int>> {
                val strength = DoubleArray(n)
                for (i in 1 until n) {
                    val each = planes.map { p -> (0 until across).sumOf { a -> abs(at(p, i, a) - at(p, i - 1, a)).toDouble() } / across }.sorted()
                    strength[i] = each[each.size / 3]
                }
                fun peak(range: IntRange): Int? {
                    val i = range.maxByOrNull { strength[it] } ?: return null
                    val around = (i - 6..i + 6).filter { it in 1 until n && abs(it - i) > 1 }.map { strength[it] }.sorted()
                    return i.takeIf { strength[i] > 4.0 && strength[i] > around[around.size / 2] * 2.2 }
                }
                val a = peak(2..(n * 0.42).toInt())
                val b = peak((n * 0.58).toInt()..n - 2)
                // A dark edge hides its seam, but the picture is nearly always centred.
                return listOfNotNull(
                    if (a != null && b != null) a to b else null, a?.let { it to n - it }, b?.let { n - it to it },
                )
            }
            val rows = seams(h, w) { p, y, x -> p.v[y * w + x] }.map { (a, b) -> ActiveBox(0, a, w, b - a) }
            return rows.ifEmpty { seams(w, h) { p, x, y -> p.v[y * w + x] }.map { (a, b) -> ActiveBox(a, 0, b - a, h) } }
        }

        /**
         * What to ignore in each of [cuts]: the captions there [always], and those only
         * there for a while. What stays put while the scene behind it changes is one.
         */
        private fun captionMasks(
            frames: List<RgbFrame>, cuts: List<IntRange>, always: BooleanArray, upClose: List<BooleanArray>,
        ): List<BooleanArray> {
            val across = cuts.zipWithNext { a, b ->
                // As many from either side, or a longer shot would decide by itself.
                val n = min(10, min(a.count(), b.count()))
                // Dark parts of a scene often stay dark on either side.
                RecreatorVision.buildTextIgnoreMask(
                    listOf(a, b).flatMap { cut -> List(n) { frames[cut.first + it * cut.count() / n] } }, brightOnly = true,
                )
            }.zip(upClose, ::either)
            return cuts.indices.map { i ->
                val near = listOfNotNull(across.getOrNull(i - 1), across.getOrNull(i))
                BooleanArray(always.size) { p -> always[p] || near.any { it[p] } }
            }
        }

        /**
         * Splits the reference where one frame has nothing to do with the last.
         * Judged against the contrast there is, so cuts in dark scenes count too.
         */
        internal fun findCuts(frames: List<Plane>, mask: BooleanArray, fps: Double): List<IntRange> {
            val n = frames.size
            if (n < 4) return listOf(0 until n)
            val open = mask.indices.filter { !mask[it] }.ifEmpty { mask.indices.toList() }.filterIndexed { i, _ -> i % 2 == 0 }.toIntArray()
            val spreads = FloatArray(n) { f -> spread(frames[f], open) }
            val change = DoubleArray(n) { f -> if (f == 0) 0.0 else change(frames[f - 1], frames[f], open, spreads[f - 1], spreads[f]) }
            val least = max(2, (0.2 * fps).roundToInt())
            val cuts = mutableListOf(0)
            for (f in 1 until n) {
                if (change[f] < JUMP) continue
                val near = (f - 7..f + 7).filter { it in 1 until n && it != f }.map { change[it] }.sorted()
                // Fast motion changes a lot on every frame; a cut stands alone.
                if (near.isNotEmpty() && change[f] < near[near.size / 2] * 3.0 + 0.12) continue
                if (f - cuts.last() < least) {
                    if (cuts.size > 1 && change[f] > change[cuts.last()]) cuts[cuts.lastIndex] = f
                    continue
                }
                if (n - f < 2) continue
                cuts += f
            }
            return cuts.mapIndexed { i, s -> s until (cuts.getOrNull(i + 1) ?: n) }
        }

        /** How far apart two frames are, by the contrast there is. */
        private fun change(a: Plane, b: Plane, open: IntArray, spreadA: Float = spread(a, open), spreadB: Float = spread(b, open)): Double {
            var sum = 0f
            for (i in open) sum += abs(a.v[i] - b.v[i])
            return sum / open.size / ((spreadA + spreadB) / 2.0 + 4.0)
        }

        /**
         * Whether [frames] could all be of one scene, but for a last frame of the one before.
         * The end of a glitch isn't, however alike they end up: that jumps on every frame.
         */
        internal fun isSteady(frames: List<RgbFrame>, mask: BooleanArray): Boolean {
            val open = mask.indices.filter { !mask[it] }.toIntArray()
            return open.isNotEmpty() && frames.map { Plane.of(it) }.zipWithNext().count { (a, b) -> change(a, b, open) >= JUMP } <= 1
        }

        /** [cuts] with any lasting black in them apart, like what's left once a scene has faded out. */
        private fun splitBlack(cuts: List<IntRange>, frames: List<Plane>, mask: BooleanArray, fps: Double): List<IntRange> {
            val open = mask.indices.filter { !mask[it] }.toIntArray()
            if (open.isEmpty()) return cuts
            val black = frames.map { isBlack(it, open) }
            return cuts.flatMap { cut ->
                val starts = mutableListOf(cut.first)
                var i = cut.first
                while (i <= cut.last) {
                    val end = (i..cut.last).firstOrNull { black[it] != black[i] } ?: (cut.last + 1)
                    // Without leaving scraps on either side.
                    if (black[i] && (end - i) / fps >= MIN_BLACK) {
                        if (i - cut.first >= 3) starts += i
                        if (cut.last + 1 - end >= 3) starts += end
                    }
                    i = end
                }
                starts.distinct().let { s -> s.mapIndexed { k, first -> first until (s.getOrNull(k + 1) ?: (cut.last + 1)) } }
            }
        }

        /** Where [changes] from frame to frame keep jumping: from the first jump up to the last. */
        internal fun findBursts(changes: List<Double>, fps: Double): List<IntRange> {
            val jumps = changes.indices.filter { changes[it] >= JUMP }
            val runs = mutableListOf<MutableList<Int>>()
            for (f in jumps) {
                if (runs.isNotEmpty() && (f - runs.last().last()) / fps <= MAX_JUMP_GAP) runs.last() += f else runs += mutableListOf(f)
            }
            return runs.filter { it.size >= MIN_JUMPS && (it.last() - it.first()) / fps <= MAX_BURST }.map { it.first() until it.last() }
        }

        /** Which of [tw] x [th] pixels have any of [mask] in them. White letters spoil a dark picture even a little of them gets into. */
        private fun coveredBy(mask: BooleanArray, w: Int, h: Int, tw: Int, th: Int): BooleanArray {
            val out = BooleanArray(tw * th)
            for (i in mask.indices) if (mask[i]) {
                val x = i % w
                val y = i / w
                for (ty in y * th / h..min(th - 1, ((y + 1) * th - 1) / h)) for (tx in x * tw / w..min(tw - 1, ((x + 1) * tw - 1) / w)) out[ty * tw + tx] = true
            }
            return out
        }

        private fun either(a: BooleanArray, b: BooleanArray) = BooleanArray(a.size) { a[it] || b[it] }

        /** Black frames with the picture back again within moments. */
        internal fun blinks(frames: List<Plane>, mask: BooleanArray, fps: Double): Set<Int> {
            val open = mask.indices.filter { !mask[it] }.toIntArray()
            if (open.isEmpty()) return emptySet()
            val black = frames.map { isBlack(it, open) }
            val blinks = mutableSetOf<Int>()
            var i = 0
            while (i < frames.size) {
                val end = (i until frames.size).firstOrNull { !black[it] } ?: break
                if (i > 0 && end > i && (end - i) / fps <= MAX_BLINK) blinks += i until end
                i = end + 1
            }
            return blinks
        }

        private fun isBlack(p: Plane, open: IntArray) = open.sumOf { p.v[it].toDouble() } / open.size < 8 && spread(p, open) < 3

        private fun spread(p: Plane, open: IntArray): Float {
            var s = 0f
            for (i in open) s += p.v[i]
            val mean = s / open.size
            var d = 0f
            for (i in open) d += abs(p.v[i] - mean)
            return d / open.size
        }

        /**
         * How well each of a shot's frames fits somewhere in [frame]. [templates] has them
         * all at each zoom. Going over the picture once for all of them is much quicker.
         */
        private fun glanceAll(templates: List<List<Template.Scaled>>, count: Int, frame: Plane, hopeless: Float = HOPELESS): FloatArray {
            val best = FloatArray(count) { -1f }
            /** Those still worth comparing. */
            val left = IntArray(count)
            val d = FloatArray(count)
            for (all in templates) {
                val t = all.first()
                val values = Array(count) { all[it].values }
                for (oy in 0..frame.h - t.h step 2) for (ox in 0..frame.w - t.w step 2) {
                    val base = oy * frame.w + ox
                    for (offsets in arrayOf(t.offsets, t.mirrored)) {
                        var s = 0f
                        var ss = 0f
                        d.fill(0f)
                        var n = count
                        for (i in 0 until count) left[i] = i
                        fun add(points: IntRange) {
                            for (k in points) {
                                val v = frame.v[base + offsets[k]]
                                s += v
                                ss += v * v
                                for (j in 0 until n) d[left[j]] += v * values[left[j]][k]
                            }
                        }
                        // Nearly everywhere is plainly wrong, which a few points are enough to tell.
                        add(0 until t.few)
                        val fewLength = sqrt(max(ss - s * s / t.few, t.few * 6f))
                        n = 0
                        for (i in 0 until count) if (d[i] - s * all[i].fewMean > hopeless * fewLength * all[i].fewLength) left[n++] = i
                        if (n == 0) continue
                        add(t.few until offsets.size)
                        val length = sqrt(max(ss - s * s / offsets.size, offsets.size * 6f))
                        for (j in 0 until n) best[left[j]] = max(best[left[j]], d[left[j]] / length - 0.02f * (t.zoom - 1).toFloat())
                    }
                }
            }
            return best
        }

        /** The best place for a template in one frame, tried on a coarse grid of positions. */
        private fun glance(templates: List<Template.Scaled>, frame: Plane): Pair<Placement, Float> {
            var best = -1f
            var place = Placement(0.5, 0.5, 1.0, false)
            for (t in templates) {
                var oy = 0
                while (oy <= frame.h - t.h) {
                    var ox = 0
                    while (ox <= frame.w - t.w) {
                        val base = oy * frame.w + ox
                        for (flip in 0..1) {
                            val offsets = if (flip == 0) t.offsets else t.mirrored
                            var s = 0f
                            var ss = 0f
                            var d = 0f
                            for (k in offsets.indices) {
                                val v = frame.v[base + offsets[k]]
                                s += v
                                ss += v * v
                                d += v * t.values[k]
                            }
                            val variance = ss - s * s / offsets.size
                            val score = d / sqrt(max(variance, offsets.size * 6f)) - 0.02f * (t.zoom - 1).toFloat()
                            if (score > best) {
                                best = score
                                place = Placement((ox + t.w / 2.0) / frame.w, (oy + t.h / 2.0) / frame.h, t.zoom, flip == 1)
                            }
                        }
                        ox += 2
                    }
                    oy += 2
                }
            }
            return place to best
        }
    }

    /** Brightness only. Colour is the first thing an edit changes. */
    internal class Plane(val w: Int, val h: Int, val v: FloatArray) {

        /** Averages rather than skips pixels, so detail doesn't turn into noise. */
        fun resized(tw: Int, th: Int): Plane {
            if (tw == w && th == h) return this
            val sums = Sums(this)
            val out = FloatArray(tw * th)
            for (y in 0 until th) for (x in 0 until tw) {
                out[y * tw + x] = sums.mean(x * w / tw.toDouble(), y * h / th.toDouble(), (x + 1) * w / tw.toDouble(), (y + 1) * h / th.toDouble())
            }
            return Plane(tw, th, out)
        }

        companion object {
            fun of(f: RgbFrame) = Plane(f.width, f.height, FloatArray(f.width * f.height) { i ->
                0.299f * (f.data[i * 3].toInt() and 0xFF) + 0.587f * (f.data[i * 3 + 1].toInt() and 0xFF) +
                    0.114f * (f.data[i * 3 + 2].toInt() and 0xFF)
            })
        }
    }

    /**
     * Made afresh each time one is asked for, not kept. The running totals of every
     * frame around a shot come to some 80 MB, and more than one shot's worth of them
     * is more than many phones allow an app.
     */
    private class Made<T>(override val size: Int, private val make: (Int) -> T) : AbstractList<T>() {
        override fun get(index: Int): T = make(index)
    }

    /** Running totals, which give the average of any rectangle in constant time. */
    internal class Sums(plane: Plane) {
        val w = plane.w
        val h = plane.h
        private val row = w + 1
        private val s = DoubleArray(row * (h + 1)).also { t ->
            for (y in 0 until h) {
                var line = 0.0
                for (x in 0 until w) {
                    line += plane.v[y * w + x]
                    t[(y + 1) * row + x + 1] = t[y * row + x + 1] + line
                }
            }
        }

        private fun upTo(x: Double, y: Double): Double {
            val cx = x.coerceIn(0.0, w.toDouble())
            val cy = y.coerceIn(0.0, h.toDouble())
            val x0 = min(cx.toInt(), w - 1)
            val y0 = min(cy.toInt(), h - 1)
            val fx = cx - x0
            val fy = cy - y0
            val i = y0 * row + x0
            val a = s[i] + (s[i + 1] - s[i]) * fx
            val b = s[i + row] + (s[i + row + 1] - s[i + row]) * fx
            return a + (b - a) * fy
        }

        fun mean(x0: Double, y0: Double, x1: Double, y1: Double): Float =
            ((upTo(x1, y1) - upTo(x0, y1) - upTo(x1, y0) + upTo(x0, y0)) / max(1e-6, (x1 - x0) * (y1 - y0))).toFloat()
    }

    /** A small grid laid over the picture, on which references and originals are compared. */
    internal class Grid(private val gw: Int, private val gh: Int, private val ar: Double) {

        fun mask(mask: BooleanArray, w: Int, h: Int): BooleanArray {
            val out = BooleanArray(gw * gh) { i ->
                val x0 = i % gw * w / gw
                val x1 = max(x0 + 1, (i % gw + 1) * w / gw)
                val y0 = i / gw * h / gh
                val y1 = max(y0 + 1, (i / gw + 1) * h / gh)
                var covered = 0
                for (y in y0 until y1) for (x in x0 until x1) if (mask[y * w + x]) covered++
                covered * 4 > (x1 - x0) * (y1 - y0)
            }
            return if (out.count { !it } < out.size / 4) BooleanArray(out.size) else out
        }

        fun reference(p: Plane, mask: BooleanArray): FloatArray = normalised(p.resized(gw, gh).v.copyOf(), mask)

        fun original(s: Sums, place: Placement, mask: BooleanArray): FloatArray {
            val bh = min(s.h.toDouble(), s.w / ar) / place.zoom
            val bw = bh * ar
            val x0 = (place.cx * s.w - bw / 2).coerceIn(0.0, max(0.0, s.w - bw))
            val y0 = (place.cy * s.h - bh / 2).coerceIn(0.0, max(0.0, s.h - bh))
            val cw = bw / gw
            val ch = bh / gh
            return normalised(FloatArray(gw * gh) { i ->
                if (mask[i]) 0f else {
                    val gx = if (place.flip) gw - 1 - i % gw else i % gw
                    s.mean(x0 + gx * cw, y0 + i / gw * ch, x0 + (gx + 1) * cw, y0 + (i / gw + 1) * ch)
                }
            }, mask)
        }

        /** What's left of a [reference] or [original] once the broad light and shade is gone. */
        fun detail(v: FloatArray, mask: BooleanArray): FloatArray {
            val sums = Sums(Plane(gw, gh, v))
            return normalised(FloatArray(v.size) { i ->
                val x = i % gw
                val y = i / gw
                val x0 = max(0, x - 2).toDouble()
                val y0 = max(0, y - 2).toDouble()
                if (mask[i]) 0f else v[i] - sums.mean(x0, y0, min(gw, x + 3).toDouble(), min(gh, y + 3).toDouble())
            }, mask, floor = 0f)
        }

        /** Zero average and unit length, so brightness and contrast changes cancel out. */
        private fun normalised(v: FloatArray, mask: BooleanArray, floor: Float = 4f): FloatArray {
            var sum = 0f
            var n = 0
            for (i in v.indices) if (!mask[i]) { sum += v[i]; n++ }
            val mean = sum / max(1, n)
            var sq = 0f
            for (i in v.indices) {
                v[i] = if (mask[i]) 0f else v[i] - mean
                sq += v[i] * v[i]
            }
            // A floor, so an almost black frame doesn't match on its noise.
            val length = sqrt(max(sq, max(n * floor, 1e-9f)))
            for (i in v.indices) v[i] /= length
            return v
        }

        companion object {
            fun forPicture(w: Int, h: Int): Grid {
                val ar = w.toDouble() / h
                val gh = sqrt(900 / ar).roundToInt().coerceIn(12, 60)
                return Grid((gh * ar).roundToInt().coerceIn(12, 60), gh, ar)
            }
        }
    }

    /** A reference frame, ready to be tried at different sizes. */
    internal class Template(frame: RgbFrame, private val mask: BooleanArray) {
        private val plane = Plane.of(frame)

        class Scaled(val w: Int, val h: Int, val zoom: Double, val offsets: IntArray, val mirrored: IntArray, val values: FloatArray) {
            /** The first this many points are spread over the whole picture. */
            val few = values.size / SPREAD
            val fewMean = (0 until few).sumOf { values[it].toDouble() }.toFloat() / few
            val fewLength = sqrt((0 until few).sumOf { (values[it] - fewMean).toDouble().pow(2) }).toFloat()
        }

        fun at(zoom: Double, fw: Int, fh: Int, points: Int = 420): Scaled? {
            val ar = plane.w.toDouble() / plane.h
            val bh = min(fh.toDouble(), fw / ar) / zoom
            val th = bh.roundToInt().coerceAtMost(fh)
            val tw = (bh * ar).roundToInt().coerceAtMost(fw)
            if (tw < 8 || th < 8) return null
            val small = plane.resized(tw, th)
            val hidden = coveredBy(mask, plane.w, plane.h, tw, th)
            val all = (0 until tw * th).filter { !hidden[it] }.ifEmpty { (0 until tw * th).toList() }
            // An odd stride, so the points used don't line up in columns.
            val stride = max(1, all.size / points).let { if (it > 1 && tw % it == 0) it + 1 else it }
            val used = all.filterIndexed { i, _ -> i % stride == 0 }.let { u -> u.indices.sortedBy { it % SPREAD }.map(u::get) }
            if (used.size < 24) return null
            val mean = used.sumOf { small.v[it].toDouble() }.toFloat() / used.size
            val values = FloatArray(used.size) { small.v[used[it]] - mean }
            val length = sqrt(max(dot(values, values), used.size * 6f))
            for (i in values.indices) values[i] /= length
            return Scaled(
                tw, th, zoom,
                IntArray(used.size) { used[it] / tw * fw + used[it] % tw },
                IntArray(used.size) { used[it] / tw * fw + (tw - 1 - used[it] % tw) },
                values,
            )
        }
    }
}
