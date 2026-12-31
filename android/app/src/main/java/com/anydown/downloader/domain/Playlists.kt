package com.anydown.downloader.domain

import org.json.JSONObject

/** Reads what `yt-dlp -J --flat-playlist` says about a page with several videos. */
object Playlists {

    /** Channels run to thousands. Nobody ticks boxes in a list that long. */
    const val MAX_ENTRIES = 200

    data class Entry(
        val url: String,
        val title: String,
        val durationSeconds: Int? = null,
        /**
         * Which video of [url] this is, counting from 1, when they share a page and
         * have no links of their own: a post with two clips, for example.
         */
        val item: Int? = null,
        /** The site's own name for that video, to notice if another has taken its place. */
        val itemId: String? = null,
    )

    private val UNAVAILABLE = setOf("[private video]", "[deleted video]", "[unavailable video]")

    fun isPlaylist(info: JSONObject): Boolean = info.optJSONArray("entries") != null

    /** The videos already read in full, which is what a one-video page gives. */
    fun embeddedVideos(info: JSONObject): List<JSONObject> = rawEntries(info).filterNot(::isLink)

    fun entries(info: JSONObject, pageUrl: String): List<Entry> =
        rawEntries(info).mapIndexedNotNull { index, entry ->
            val title = entry.text("title") ?: entry.text("id") ?: "Video ${index + 1}"
            val duration = entry.optDouble("duration", 0.0).takeIf { it >= 1 }?.toInt()
            when {
                title.lowercase() in UNAVAILABLE -> null
                isLink(entry) -> listOfNotNull(entry.text("url"), entry.text("webpage_url"))
                    .firstOrNull { it.startsWith("http", ignoreCase = true) }
                    ?.let { Entry(it, title, duration) }
                else -> Entry(pageUrl, title, duration, item = entry.optInt("playlist_index", index + 1), itemId = entry.text("id"))
            }
        }

    private fun isLink(entry: JSONObject) = entry.optString("_type").startsWith("url")

    /** Null for JSON null as well, which optString would read as the word "null". */
    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).trim().ifEmpty { null }

    private fun rawEntries(info: JSONObject): List<JSONObject> {
        val array = info.optJSONArray("entries") ?: return emptyList()
        return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
    }
}
