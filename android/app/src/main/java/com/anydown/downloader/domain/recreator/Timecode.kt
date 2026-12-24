package com.anydown.downloader.domain.recreator

import java.util.Locale

/** `75.5` ⇄ `1:15.5`, for typing a moment in a video. */
object Timecode {

    fun format(seconds: Double): String {
        // Tenths first, so 59.96 becomes 1:00.0 and not 0:60.0.
        val tenths = Math.round(seconds.coerceAtLeast(0.0) * 10)
        val h = tenths / 36_000
        val m = tenths / 600 % 60
        val s = tenths % 600 / 10.0
        return if (h > 0) String.format(Locale.US, "%d:%02d:%04.1f", h, m, s)
        else String.format(Locale.US, "%d:%04.1f", m, s)
    }

    /** Accepts `75.5`, `1:15.5` and `1:02:03`. Null for anything else. */
    fun parse(text: String): Double? {
        val parts = text.trim().replace(',', '.').split(':')
        if (parts.size > 3) return null
        var total = 0.0
        for ((i, part) in parts.withIndex()) {
            if (!part.matches(Regex(if (i == parts.lastIndex) "\\d+(\\.\\d*)?" else "\\d+"))) return null
            val value = part.toDouble()
            if (i > 0 && value >= 60) return null
            total = total * 60 + value
        }
        return total
    }
}
