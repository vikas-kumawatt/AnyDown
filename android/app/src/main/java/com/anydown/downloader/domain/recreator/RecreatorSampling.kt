package com.anydown.downloader.domain.recreator

import kotlin.math.min

/**
 * Spreads a limited number of analysis frames over a whole video.
 *
 * ffmpeg's `-frames:v` keeps the *first* N frames, so asking for a fixed rate and
 * a frame limit silently analyses only the start of anything long. Every scan has
 * to pick its rate from the duration, so the limit is reached at the end of the
 * video rather than partway in.
 *
 * Free of Android imports so CI can unit test it on the JVM.
 */
object RecreatorSampling {

    /** Frames of [width]x[height] RGB24 that fit in [maxBytes], within [min]..[max]. */
    fun frameBudget(width: Int, height: Int, maxBytes: Long, min: Int, max: Int): Int {
        val frameBytes = (width.toLong() * height * 3).coerceAtLeast(1)
        return (maxBytes / frameBytes).coerceIn(min.toLong(), max.toLong()).toInt()
    }

    /** The rate at which [maxFrames] covers all of [durationSec], never above [maxFps]. */
    fun evenFps(durationSec: Double, maxFrames: Int, maxFps: Double): Double =
        min(maxFps, maxFrames / durationSec.coerceAtLeast(0.1))

    /** When each frame of an [evenFps] scan happens, in seconds. */
    fun frameTimes(count: Int, fps: Double, startSec: Double, durationSec: Double): List<Double> =
        List(count) { i -> (startSec + i / fps).coerceAtMost(durationSec) }
}
