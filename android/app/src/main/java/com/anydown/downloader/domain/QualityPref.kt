package com.anydown.downloader.domain

import com.anydown.downloader.domain.FormatPlanner.Kind
import com.anydown.downloader.domain.FormatPlanner.Option

/**
 * The quality to use when nobody is there to choose one: shared links, several
 * links at once, playlists.
 */
enum class QualityPref(val label: String, private val maxHeight: Int? = null) {
    ASK("Ask me"),
    BEST("Best"),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
    MP3("MP3");

    /** The offered option closest to this preference, or null if there are none. */
    fun pick(options: List<Option>): Option? = when {
        options.isEmpty() -> null
        this == MP3 -> options.firstOrNull { it.audioFormat != null }
            ?: options.firstOrNull { it.kind == Kind.AUDIO }
            ?: options.first()
        maxHeight == null -> options.first()
        else -> {
            val sized = options.filter { it.height != null && it.kind != Kind.IMAGE }
            // Never above the limit when something fits under it; otherwise the
            // smallest there is. Without any heights, whatever yt-dlp thinks best.
            sized.filter { it.height!! <= maxHeight }.maxByOrNull { it.height!! }
                ?: sized.minByOrNull { it.height!! }
                ?: options.first()
        }
    }

    companion object {
        fun fromName(name: String?): QualityPref = entries.firstOrNull { it.name == name } ?: ASK
    }
}
