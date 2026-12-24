package com.anydown.downloader.data

import android.content.Context
import com.anydown.downloader.domain.QualityPref
import com.anydown.downloader.domain.Subtitles
import java.util.Locale

/** How downloads are made when nobody is asked. */
object DownloadPrefs {

    private const val KEY_QUALITY = "default_quality"
    private const val KEY_SUBTITLES = "subtitles"
    private const val KEY_LANGUAGES = "subtitle_languages"

    private fun prefs(context: Context) = context.getSharedPreferences("anydown", Context.MODE_PRIVATE)

    fun quality(context: Context) = QualityPref.fromName(prefs(context).getString(KEY_QUALITY, null))

    fun setQuality(context: Context, quality: QualityPref) =
        prefs(context).edit().putString(KEY_QUALITY, quality.name).apply()

    fun subtitlesOn(context: Context) = prefs(context).getBoolean(KEY_SUBTITLES, false)

    fun setSubtitlesOn(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean(KEY_SUBTITLES, on).apply()

    /** English and the phone's own language until told otherwise. */
    fun languages(context: Context): String = prefs(context).getString(KEY_LANGUAGES, null)
        ?: listOf("en", Locale.getDefault().language).filter { Subtitles.parse(it).isNotEmpty() }
            .distinct().joinToString(", ")

    fun setLanguages(context: Context, languages: String) =
        prefs(context).edit().putString(KEY_LANGUAGES, languages).apply()

    /** What to ask for with a new download, or null for no subtitles. */
    fun subtitleOption(context: Context): String? =
        if (subtitlesOn(context)) Subtitles.option(languages(context)) else null
}
