package com.anydown.downloader.domain

/** Finds links in pasted or shared text, which is rarely just a link. */
object Links {

    /** More than this at once is a mis-paste, not a wish list. */
    const val MAX_LINKS = 50

    /** More than this start only after a look: another app can share without a tap in this one. */
    const val MAX_UNASKED = 5

    private val URL = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

    /** What a sentence puts after a link: `(see https://x.y/z).` */
    private const val TRAILING = ".,;:!?'\"»”’>)]}"

    /** Every distinct link in [text], in order. */
    fun extract(text: String): List<String> =
        // Lists arrive comma-separated without spaces often enough to matter.
        URL.findAll(text.replace(Regex(",(?=https?://)", RegexOption.IGNORE_CASE), " "))
            .map { trimEnd(it.value) }
            .filter { it.length > "https://".length }
            .distinct()
            .take(MAX_LINKS)
            .toList()

    private fun trimEnd(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] in TRAILING) {
            // Keep a bracket the link itself opened: /wiki/Foo_(bar)
            if (url[end - 1] == ')' && url.substring(0, end).let { s -> s.count { it == '(' } >= s.count { it == ')' } }) break
            end--
        }
        return url.substring(0, end)
    }

    /** [text] with only the site left of each link, for the phone's log. */
    fun shortened(text: String): String = URL.replace(text) { link ->
        val end = link.value.indexOfAny(charArrayOf('/', '?', '#'), startIndex = link.value.indexOf("//") + 2)
        val site = (if (end < 0) link.value else link.value.substring(0, end)).substringAfterLast('@').substringAfter("//")
        if (end < 0) site else "$site/…"
    }

    /**
     * True for a single video opened from inside a playlist. The video is what
     * gets fetched; this is the cue to offer the rest.
     */
    fun isVideoInPlaylist(url: String): Boolean {
        val query = url.substringAfter('?', "").substringBefore('#').split('&')
        val isVideo = query.any { it.startsWith("v=") } || url.contains("youtu.be/", ignoreCase = true)
        return isVideo && query.any { it.startsWith("list=") && it.length > "list=".length }
    }
}
