package com.anydown.downloader.domain

/** Subtitle languages as typed, and as yt-dlp wants them. */
object Subtitles {

    private val CODE = Regex("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})?")

    /** `"en, hi"` to codes, dropping anything that isn't one. */
    fun parse(text: String): List<String> =
        text.split(',', ' ', ';').map { it.trim() }.filter { it.matches(CODE) }.distinct()

    /**
     * The value for `--sub-langs`, or null when no language is set.
     *
     * A plain `en` also takes `en-US` and `en-GB`, which is how many channels label
     * theirs. Nothing wider: `en.*` would match every machine translation YouTube
     * offers, and it refuses that many requests.
     */
    fun option(text: String): String? = parse(text)
        .flatMap { if ('-' in it) listOf(it) else listOf(it, "$it-[A-Z]{2}") }
        .joinToString(",")
        .ifEmpty { null }
}
