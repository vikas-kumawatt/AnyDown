package com.anydown.downloader.data

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Log
import com.anydown.downloader.domain.Errors
import com.anydown.downloader.domain.Filenames
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.HeaderBlob
import com.anydown.downloader.domain.WebAddress
import com.anydown.downloader.domain.Playlists
import com.anydown.downloader.domain.UrlNormalizer
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.security.MessageDigest

/**
 * The only file that talks to youtubedl-android.
 *
 * Everything else in the app works on this module's own types, so if the
 * library's field names or method signatures differ from what's written here,
 * this is the single place to fix — nothing downstream needs to change.
 *
 * The library bundles a Python runtime and a lazy-extractor build of yt-dlp,
 * extracting them into app storage on first init. That takes a few seconds, so
 * [ensureInitialised] is lazy and the UI shows a "Preparing" state rather than
 * blocking app start.
 *
 * Three symbols here were written against the library's documented usage rather
 * than a local compile, so check these first if the build complains:
 *  1. `YoutubeDL.UpdateChannel.STABLE` — some versions name the constants
 *     `_STABLE` / `_NIGHTLY`, or expose `UpdateChannel` as a top-level type.
 *  2. `execute(request, processId) { progress, eta, line -> }` — older versions
 *     take the callback before the process id and omit the `line` argument.
 *  3. [VideoFormat] field names in [toRawFormat] — `fileSize`, `tbr`, `abr`.
 */
object YtDlpSource {

    private const val TAG = "YtDlpSource"
    private const val OUTPUT_SUBDIR = "AnyDown"
    private const val PREFS = "anydown"
    private const val KEY_LAST_UPDATE = "ytdlp_last_update"
    private const val KEY_PROXY = "proxy_url"
    private const val UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000
    private const val REDIRECT_TIMEOUT_MS = 12_000
    /** When a post no longer has the video that was chosen from it. */
    const val VIDEOS_CHANGED = "The videos in this post have changed. Paste the link again to choose from what's there now."
    private const val CACHE_SUBDIR = "yt-dlp"
    private const val INFO_SUBDIR = "info"

    /**
     * Where downloads wait until they're whole, inside Downloads/AnyDown. On the
     * same storage as the finished files, so finishing is a rename and not a second
     * copy of a large video.
     */
    private const val UNFINISHED_SUBDIR = "Unfinished"

    /** Pieces fetched at once, for sites that serve video in pieces. */
    private const val PARALLEL_FRAGMENTS = 4
    /** Media URLs in a saved info file outlive this comfortably (YouTube's last hours). */
    private const val INFO_MAX_AGE_MS = 30L * 60 * 1000

    private val initMutex = Mutex()
    private val gate = EngineGate()
    @Volatile private var initialised = false
    @Volatile private var ffmpegAvailable = false

    /** True once init succeeded and yt-dlp can merge separate streams. */
    val canMerge: Boolean get() = ffmpegAvailable

    /**
     * Optional proxy, applied to every yt-dlp request.
     *
     * Some sites fail with `[Errno 104] Connection reset by peer` before any
     * extraction happens — the connection is being refused at the network
     * level, not by the site. TikTok is blocked by ISPs in several countries,
     * India among them, and ok.ru is blocked in others. No extractor fix helps
     * with that; routing the request elsewhere does.
     *
     * Accepts anything yt-dlp does, e.g. `socks5://127.0.0.1:1080` or
     * `http://user:pass@host:3128`.
     */
    fun getProxy(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PROXY, "") ?: ""

    fun setProxy(context: Context, proxy: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROXY, proxy.trim()).apply()
    }

    /** Fails here, before anything has connected without it. */
    private fun usableProxy(context: Context): Proxy? = try {
        ProxySetting.of(context)
    } catch (e: ProxySetting.Unusable) {
        throw SourceException(Errors.Classified(Errors.Code.FAILED, e.message!!), e)
    }

    /** Options applied to every request: proxy, geo-bypass, playlist guard, cache. */
    private fun YoutubeDLRequest.applyCommonOptions(context: Context, wholePlaylist: Boolean = false) {
        addOption(if (wholePlaylist) "--yes-playlist" else "--no-playlist")
        // youtubedl-android passes --no-cache-dir unless a cache dir is given,
        // so every YouTube link re-downloaded a ~2.5 MB player and re-solved
        // its JS challenges in QuickJS — the slowest part of a YouTube fetch on
        // a phone. The cache holds player code only, keyed by player version.
        addOption("--cache-dir", File(context.cacheDir, CACHE_SUBDIR).absolutePath)
        addOption("--no-warnings")
        // Cheap to ask for, and gets past some region locks on its own.
        addOption("--geo-bypass")
        getProxy(context).takeIf { it.isNotBlank() }?.let {
            addOption("--proxy", it)
            // Free proxies are slow to start answering; yt-dlp's 20 s default
            // gave up on ones that would have worked.
            addOption("--socket-timeout", "45")
        }
    }

    class SourceException(
        val classified: Errors.Classified,
        cause: Throwable? = null,
    ) : Exception(classified.message, cause)

    data class Resolved(
        val title: String,
        val thumbnail: String?,
        val durationSeconds: Int?,
        val uploader: String?,
        val options: List<FormatPlanner.Option>,
        /** Filled instead of [options] when the link holds several videos. */
        val playlist: List<Playlists.Entry> = emptyList(),
    )

    /** [note] says what was left out, if anything. */
    data class Downloaded(val file: File, val note: String?)

    data class Progress(val percent: Float, val etaSeconds: Long, val line: String)

    // ----------------------------------------------------------------------
    // Setup
    // ----------------------------------------------------------------------

    suspend fun ensureInitialised(context: Context) {
        if (initialised) return
        initMutex.withLock {
            if (initialised) return
            withContext(Dispatchers.IO) {
                try {
                    YoutubeDL.getInstance().init(context)
                } catch (e: YoutubeDLException) {
                    throw SourceException(
                        Errors.Classified(
                            Errors.Code.FAILED,
                            "Couldn't start the download engine. Reinstalling the app " +
                                "usually fixes this.",
                        ),
                        e,
                    )
                }
                // ffmpeg is a separate artifact. Without it yt-dlp can't merge
                // separate video+audio streams, which caps most platforms near
                // 720p — so treat its absence as a degraded mode, not a crash.
                ffmpegAvailable = try {
                    FFmpeg.getInstance().init(context)
                    true
                } catch (e: Exception) {
                    Log.w(TAG, "ffmpeg unavailable; merged formats disabled", e)
                    false
                }
                initialised = true
            }
        }
    }

    /**
     * Updates the bundled yt-dlp in place.
     *
     * This is the app's answer to extractor rot: platforms change, extractors
     * break, and this fixes it without shipping a new APK. The version bundled
     * in the library is however old the library release is — which is why
     * TikTok and Dailymotion fail out of the box with "Unable to extract
     * webpage video data" and "No video formats found".
     *
     * Nightly, not stable: extractor repairs land there first, and for a
     * personal tool a fresher extractor beats a slower-moving one.
     */
    suspend fun updateEngine(context: Context): String = withContext(Dispatchers.IO) {
        ensureInitialised(context)
        try {
            val isNew = installNewest(context)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
            if (isNew) "yt-dlp updated. Retry your link." else "yt-dlp is already up to date."
        } catch (e: EngineGate.InUse) {
            throw SourceException(
                Errors.Classified(Errors.Code.FAILED, "yt-dlp is busy with a link. Update it when that's done."), e,
            )
        } catch (e: EngineUpdate.NotGenuine) {
            throw SourceException(
                Errors.Classified(
                    Errors.Code.FAILED,
                    "The yt-dlp that was downloaded isn't the one its makers published, so it wasn't used. " +
                        "Try again later, or on another network.",
                    e.message,
                ),
                e,
            )
        } catch (e: Exception) {
            throw SourceException(
                Errors.Classified(
                    Errors.Code.NETWORK,
                    "Update failed. Check your connection and try again.",
                    e.message,
                ),
                e,
            )
        }
    }

    /** Where the library keeps yt-dlp and starts it from. */
    private fun engineFile(context: Context) =
        File(File(File(context.noBackupFilesDir, YoutubeDL.baseName), YoutubeDL.ytdlpDirName), YoutubeDL.ytdlpBin)

    /** False if the newest is already there. */
    private fun installNewest(context: Context): Boolean {
        val engine = engineFile(context)
        // Which release that is. It goes with the file, so it's kept with it.
        val installed = File(engine.parentFile, "release.txt")
        val update = EngineUpdate()
        val release = update.latest()
        if (engine.isFile && installed.isFile && installed.readText() == release) return false

        val fetched = File(context.cacheDir, "yt-dlp-$release")
        try {
            update.fetch(release, fetched)
            gate.replace {
                installed.delete()
                EngineUpdate.install(fetched, engine) {
                    val request = YoutubeDLRequest(emptyList()).addOption("--version")
                    YoutubeDL.getInstance().execute(request, null, null).out.isNotBlank()
                }
                installed.writeText(release)
            }
        } finally {
            fetched.delete()
        }
        return true
    }

    /**
     * Refreshes yt-dlp in the background if it hasn't been done in a while.
     *
     * The bundled extractors are stale the day the APK is built, so waiting for
     * the user to discover the Update button means the first few links they try
     * fail for no visible reason. Silent by design: it either quietly helps or
     * quietly does nothing, as it does when a link is already being worked on.
     * Then the next start of the app tries again.
     */
    suspend fun updateIfStale(context: Context) = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_UPDATE, 0L)
        val age = System.currentTimeMillis() - last
        if (last != 0L && age < UPDATE_INTERVAL_MS) return@withContext
        runCatching { updateEngine(context) }
            .onFailure { Log.i(TAG, "background yt-dlp update skipped: ${it.message}") }
        Unit
    }

    // ----------------------------------------------------------------------
    // Resolve
    // ----------------------------------------------------------------------

    /**
     * Follows a share/short link to its destination.
     *
     * Threads share links land on `threads.com`, which yt-dlp's extractor
     * doesn't match — so the redirect has to be resolved here, before
     * [UrlNormalizer] can rewrite the host. Best-effort: on any failure the
     * original URL is returned and yt-dlp gets its usual shot at it.
     */
    private fun followRedirects(url: String, proxy: Proxy?): String = try {
        // Some share endpoints only redirect for a real browser, which Http claims to be.
        Http.finalUrl(url, proxy = proxy, method = "HEAD", timeoutMs = REDIRECT_TIMEOUT_MS)
    } catch (e: Exception) {
        Log.i(TAG, "redirect resolve failed for $url: ${e.message}")
        url
    }

    /** Resolve short links, then rewrite renamed hosts and strip tracking junk. */
    private fun prepareUrl(raw: String, proxy: Proxy?): String {
        val resolved =
            if (UrlNormalizer.isShortLink(raw)) followRedirects(raw.trim(), proxy) else raw.trim()
        return UrlNormalizer.normalize(resolved)
    }

    /**
     * Reads a link. [item] picks one video of a page with several, and
     * [wholePlaylist] asks for the list that a single video was opened from.
     *
     * With an [itemId], [item] has to be that very video. Pages change, and the
     * second video of one may be another by the time it's downloaded.
     *
     * Cancelling the coroutine stops yt-dlp too, if there's a [processId] to know it by.
     */
    suspend fun resolve(
        context: Context,
        rawUrl: String,
        item: Int? = null,
        itemId: String? = null,
        wholePlaylist: Boolean = false,
        processId: String? = null,
    ): Resolved =
        withContext(Dispatchers.IO) {
            ensureInitialised(context)
            val proxy = usableProxy(context)
            val url = prepareUrl(rawUrl, proxy)
            if (url != rawUrl.trim()) Log.i(TAG, "normalised to $url")

            // Sites yt-dlp has no extractor for get resolved by hand first.
            // Returning null falls through, so this can only ever help.
            val resolverTrace = mutableListOf<String>()
            if (CustomResolvers.handles(url)) {
                CustomResolvers.resolve(url, proxy, resolverTrace)?.let { direct ->
                    return@withContext Resolved(
                        title = direct.title,
                        thumbnail = direct.thumbnail,
                        durationSeconds = direct.durationSeconds,
                        uploader = direct.uploader,
                        options = FormatPlanner.withMp3(FormatPlanner.fromDirect(direct), canMerge),
                    )
                }
                Log.i(TAG, "custom resolver found nothing; falling back to yt-dlp")
            }

            // What getInfo does, minus throwing the raw JSON away: download()
            // hands it back to yt-dlp so it needn't extract the page again.
            // Flat, or a playlist would mean reading every video in it first.
            val request = YoutubeDLRequest(url).apply {
                applyCommonOptions(context, wholePlaylist)
                addOption("--dump-single-json")
                addOption("--flat-playlist")
                addOption("--playlist-items", item?.toString() ?: "1:${Playlists.MAX_ENTRIES}")
                endOfOptions()
            }
            val job = currentCoroutineContext()

            val output = try {
                stoppable(stop = { processId?.let(::cancel) }) {
                    gate.use(onWait = { job.ensureActive() }) {
                        job.ensureActive()
                        YoutubeDL.getInstance().execute(request, processId, null).out
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: EngineGate.InUse) {
                throw stillUpdating(e)
            } catch (e: Exception) {
                // Stopping it looks like any other failure.
                job.ensureActive()
                val classified = Errors.classify(e.message)
                // When the built-in resolver tried first, its reasons matter more
                // than yt-dlp's: yt-dlp is only the fallback for these sites.
                val detail = if (resolverTrace.isEmpty()) classified.detail else listOfNotNull(
                    "Built-in resolver:\n" + resolverTrace.joinToString("\n") { "• $it" },
                    classified.detail?.let { "yt-dlp:\n$it" },
                ).joinToString("\n\n")
                throw SourceException(classified.copy(detail = detail), e)
            }
            val root = try {
                JSONObject(output)
            } catch (e: JSONException) {
                throw SourceException(Errors.classify("Unable to parse video information"), e)
            }
            var json = output
            if (Playlists.isPlaylist(root)) {
                val entries = Playlists.entries(root, url)
                val embedded = Playlists.embeddedVideos(root)
                when {
                    entries.size > 1 -> return@withContext Resolved(
                        title = root.optString("title").ifBlank { "Playlist" },
                        thumbnail = null,
                        durationSeconds = null,
                        uploader = info(root, "uploader") ?: info(root, "channel"),
                        options = emptyList(),
                        playlist = entries,
                    )
                    // A page with one video on it, which is just a video.
                    embedded.size == 1 -> json = embedded.single().toString()
                    entries.size == 1 && entries.single().url != url ->
                        return@withContext resolve(context, entries.single().url, processId = processId)
                    else -> throw SourceException(
                        Errors.Classified(Errors.Code.GONE, "There are no videos to download on that page."),
                    )
                }
            }

            val info: VideoInfo = try {
                YoutubeDL.objectMapper.readValue(json, VideoInfo::class.java)
            } catch (e: Exception) {
                throw SourceException(Errors.classify("Unable to parse video information"), e)
            }
            if (itemId != null && info.id != null && info.id != itemId) {
                throw SourceException(Errors.Classified(Errors.Code.GONE, VIDEOS_CHANGED))
            }
            saveInfo(context, url, item, json)

            val duration = info.duration.takeIf { it > 0 }
            val raw = (info.formats ?: emptyList()).mapNotNull(::toRawFormat)
            // The planner now owns the ffmpeg decision, so merge-dependent
            // options are never offered when they couldn't succeed.
            val options = FormatPlanner.withMp3(
                FormatPlanner.plan(raw, duration?.toDouble(), canMerge), canMerge,
            )

            if (options.isEmpty()) {
                // Distinguish "nothing here" from "everything here needs ffmpeg
                // and ffmpeg is missing". The second case silently broke sites
                // that only offer separate video and audio renditions —
                // Dailymotion and Threads among them — and reported it as if the
                // link had no media at all.
                val blockedByFfmpeg =
                    !canMerge && FormatPlanner.couldPlanWithMerging(raw, duration?.toDouble())
                throw SourceException(
                    if (blockedByFfmpeg) {
                        Errors.Classified(
                            Errors.Code.NEEDS_FFMPEG,
                            "This link only offers separate video and audio tracks, " +
                                "which need ffmpeg to combine — and ffmpeg didn't load. " +
                                "Reinstall the app to fix it.",
                            "${raw.size} raw format(s) reported, all requiring a merge.",
                        )
                    } else {
                        Errors.Classified(
                            Errors.Code.FAILED,
                            "yt-dlp read the page but found no downloadable media on it.",
                            "${raw.size} raw format(s) reported.",
                        )
                    }
                )
            }

            Resolved(
                title = info.title ?: "Untitled",
                thumbnail = info.thumbnail,
                durationSeconds = duration,
                uploader = info.uploader,
                options = options,
            )
        }

    private fun info(root: JSONObject, key: String): String? =
        if (root.isNull(key)) null else root.optString(key).ifBlank { null }

    /**
     * Maps the library's [VideoFormat] onto our own model.
     *
     * Numeric fields are primitives that default to 0 when yt-dlp omitted them,
     * so 0 is treated as "unknown" rather than a real value.
     */
    private fun toRawFormat(format: VideoFormat): FormatPlanner.RawFormat? {
        val id = format.formatId ?: return null
        val bitrate = format.tbr.takeIf { it > 0f } ?: format.abr.takeIf { it > 0f }
        return FormatPlanner.RawFormat(
            formatId = id,
            ext = format.ext,
            height = format.height.takeIf { it > 0 },
            width = format.width.takeIf { it > 0 },
            vcodec = format.vcodec,
            acodec = format.acodec,
            fileSize = format.fileSize.takeIf { it > 0 },
            bitrateKbps = bitrate?.toDouble(),
        )
    }

    // ----------------------------------------------------------------------
    // Download
    // ----------------------------------------------------------------------

    /** `Download/AnyDown/`, created if needed. */
    fun outputDirectory(): File {
        @Suppress("DEPRECATION")
        val downloads =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(downloads, OUTPUT_SUBDIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun unfinishedDir(key: String) = File(File(outputDirectory(), UNFINISHED_SUBDIR), key)

    /** Whether there's anything of [resumeKey] to carry on from. */
    fun hasUnfinished(resumeKey: String): Boolean =
        unfinishedDir(resumeKey).walkTopDown().any { it.isFile && it.length() > 0 }

    /** Deletes half-finished downloads that nothing in the list can resume. */
    fun pruneUnfinished(isNeeded: (key: String) -> Boolean) {
        val parent = File(outputDirectory(), UNFINISHED_SUBDIR)
        parent.listFiles().orEmpty()
            // Only folders this app names, in case someone keeps their own in here.
            .filter { it.isDirectory && it.name.matches(Regex("[0-9a-f]{24}")) && !isNeeded(it.name) }
            .forEach { it.deleteRecursively() }
        // Fails, as it should, while there's anything left in it.
        parent.delete()
    }

    /**
     * Runs the download and returns the finished file.
     *
     * Everything happens in a folder named after [resumeKey]. A download that
     * fails or is stopped leaves its pieces there, and the next attempt with the
     * same key carries on from them.
     */
    suspend fun download(
        context: Context,
        rawUrl: String,
        title: String?,
        option: FormatPlanner.Option,
        resumeKey: String,
        item: Int? = null,
        subtitles: String? = null,
        processId: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (Progress) -> Unit,
    ): Downloaded = withContext(Dispatchers.IO) {
        ensureInitialised(context)

        // Same normalisation as resolve, or the format ids won't match the page
        // that produced them.
        val url = prepareUrl(rawUrl, usableProxy(context))
        val work = unfinishedDir(resumeKey).apply { mkdirs() }
        val pathFile = File(context.cacheDir, "finished-$resumeKey.txt")

        val isVideo = option.kind != FormatPlanner.Kind.AUDIO && option.kind != FormatPlanner.Kind.IMAGE
        val wantSubtitles = subtitles != null && isVideo && canMerge && option.directUrl == null
        val wantCover = option.audioFormat != null && option.directUrl == null

        fun run(withExtras: Boolean) {
            pathFile.delete()
            val request = downloadRequest(context, url, option, item, work, pathFile).apply {
                if (withExtras && wantSubtitles) {
                    addOption("--embed-subs")
                    addOption("--write-subs")
                    // Most videos only have the automatic ones.
                    addOption("--write-auto-subs")
                    addOption("--sub-langs", subtitles!!)
                }
                if (withExtras && wantCover) {
                    addOption("--embed-metadata")
                    addOption("--embed-thumbnail")
                    // Music players rarely show WebP, which is what YouTube sends.
                    addOption("--convert-thumbnails", "jpg")
                }
            }
            // Stop pressed while the link was still being prepared: there was no
            // process to kill then, so it has to be honoured here and below.
            fun stopIfAsked() {
                if (isCancelled()) throw CancellationException("stopped before starting")
            }
            stopIfAsked()
            try {
                gate.use(onWait = ::stopIfAsked) {
                    YoutubeDL.getInstance().execute(request, processId) { progress, etaSeconds, line ->
                        if (isCancelled()) cancel(processId)
                        onProgress(Progress(progress, etaSeconds, line))
                    }
                }
            } catch (e: EngineGate.InUse) {
                throw stillUpdating(e)
            }
            if (isCancelled()) throw CancellationException("stopped while finishing")
        }

        var note: String? = null
        try {
            try {
                run(withExtras = true)
            } catch (e: YoutubeDLException) {
                val droppable = (wantSubtitles || wantCover) && Errors.isAboutExtras(e.message)
                if (!droppable || isCancelled()) throw e
                Log.i(TAG, "retrying without subtitles or cover: ${e.message}")
                run(withExtras = false)
                note = if (wantSubtitles) "without subtitles" else "without cover art"
            }

            val made = finishedFile(work, pathFile)
                ?: throw SourceException(
                    Errors.Classified(
                        Errors.Code.FAILED,
                        "The download finished but the file couldn't be found.",
                    )
                )
            val saved = moveToDownloads(made, title)
            work.deleteRecursively()
            work.parentFile?.delete()

            // Files written with direct file I/O don't show up in the Downloads UI
            // or the gallery until the media scanner indexes them.
            indexForGallery(context, saved)
            Downloaded(saved, note)
        } catch (e: Exception) {
            // Only goes if nothing was fetched; see above for what stays.
            work.delete()
            work.parentFile?.delete()
            if (e is CancellationException || e is SourceException) throw e
            throw SourceException(Errors.classify(e.message), e)
        } finally {
            pathFile.delete()
        }
    }

    private fun downloadRequest(
        context: Context,
        url: String,
        option: FormatPlanner.Option,
        item: Int?,
        work: File,
        pathFile: File,
    ): YoutubeDLRequest {
        // A direct URL from a custom resolver is handed to yt-dlp in place of the
        // page, so downloads keep the same progress, notifications and output
        // handling as every other site.
        //
        // Otherwise, start from the info resolve() saved. Extracting the page
        // again was a second full yt-dlp run before the first byte. If the saved
        // media URLs have expired, yt-dlp re-extracts from the page by itself —
        // but only with --abort-on-error. By default the CLI swallows the failed
        // download and that fallback never runs.
        if (option.directUrl != null && !WebAddress.isWeb(option.directUrl)) {
            throw SourceException(Errors.Classified(Errors.Code.FAILED, "That page gave an address that isn't a web link."))
        }
        val savedInfo = if (option.directUrl == null) freshInfo(context, url, item) else null
        return (
            if (savedInfo != null) YoutubeDLRequest(emptyList())
            else YoutubeDLRequest(option.directUrl ?: url)
            ).apply {
            applyCommonOptions(context)
            savedInfo?.let { addOption("--load-info-json", it.absolutePath) }
            addOption("--abort-on-error")
            item?.let { addOption("--playlist-items", it.toString()) }
            if (option.directUrl != null) {
                HeaderBlob.decode(option.headerBlob).forEach { (key, value) ->
                    addOption("--add-header", "$key:$value")
                }
            } else {
                addOption("-f", option.selector)
                option.mergeContainer?.let { addOption("--merge-output-format", it) }
            }
            option.audioFormat?.let {
                addOption("--extract-audio")
                addOption("--audio-format", it)
                addOption("--audio-quality", "0")
            }
            addOption("--concurrent-fragments", PARALLEL_FRAGMENTS)
            // The option and format are in the name so that resuming can never
            // continue one file with the bytes of another.
            val name = option.id.filter { it.isLetterOrDigit() }.take(20)
            addOption("-o", File(work, "media-$name.f%(format_id)s.%(ext)s").absolutePath)
            // Two values, which addOption can't pass.
            addCommands(listOf("--print-to-file", "after_move:filepath", pathFile.absolutePath))
            // Keep the download timestamp rather than the upload date, so new
            // files sort to the top of the Downloads list.
            addOption("--no-mtime")
            if (savedInfo == null) endOfOptions()
        }
    }

    /** Whatever the link looks like, it's a link. Goes last: links come right after it. */
    internal fun YoutubeDLRequest.endOfOptions() {
        addCommands(listOf("--"))
    }

    private fun stillUpdating(cause: Exception) = SourceException(
        Errors.Classified(Errors.Code.FAILED, "yt-dlp is still being updated. Try again in a minute."), cause,
    )

    /** The file yt-dlp says it made, or failing that the likeliest one there. */
    private fun finishedFile(work: File, pathFile: File): File? {
        val named = runCatching { pathFile.readLines().lastOrNull { it.isNotBlank() } }.getOrNull()
        return named?.let(::File)?.takeIf { it.isFile }
            ?: work.listFiles { f -> f.isFile && f.extension.lowercase() !in setOf("part", "ytdl", "vtt", "srt") }
                ?.maxByOrNull { it.length() }
    }

    private fun moveToDownloads(made: File, title: String?): File {
        val dir = outputDirectory()
        val target = File(dir, "${uniqueBase(dir, Filenames.sanitizeBase(title))}.${made.extension}")
        if (!made.renameTo(target)) {
            made.copyTo(target)
            made.delete()
        }
        return target
    }

    // ----------------------------------------------------------------------
    // Saved info, so a download doesn't extract the page a second time
    // ----------------------------------------------------------------------

    private fun infoFile(context: Context, url: String, item: Int?): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("$url#${item ?: ""}".toByteArray())
        val name = digest.joinToString("") { "%02x".format(it) }.take(32)
        return File(File(context.cacheDir, INFO_SUBDIR), "$name.json")
    }

    private fun saveInfo(context: Context, url: String, item: Int?, json: String) {
        val file = infoFile(context, url, item)
        try {
            val dir = file.parentFile ?: return
            dir.mkdirs()
            val now = System.currentTimeMillis()
            dir.listFiles()
                ?.filter { now - it.lastModified() > INFO_MAX_AGE_MS }
                ?.forEach { it.delete() }
            file.writeText(json)
        } catch (e: Exception) {
            // Only costs speed: download() falls back to extracting the page.
            Log.w(TAG, "couldn't save info for $url", e)
        }
    }

    private fun freshInfo(context: Context, url: String, item: Int?): File? =
        infoFile(context, url, item).takeIf {
            it.isFile && System.currentTimeMillis() - it.lastModified() < INFO_MAX_AGE_MS
        }

    fun cancel(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (e: Exception) {
            Log.w(TAG, "failed to cancel $processId", e)
        }
    }

    /** Avoids silently overwriting a file downloaded earlier. */
    private fun uniqueBase(dir: File, base: String): String {
        if (dir.listFiles { f -> f.name.startsWith("$base.") }?.isEmpty() != false) return base
        var suffix = 2
        while (suffix < 1000) {
            val candidate = "$base ($suffix)"
            if (dir.listFiles { f -> f.name.startsWith("$candidate.") }?.isEmpty() != false) {
                return candidate
            }
            suffix++
        }
        return "$base ${System.currentTimeMillis()}"
    }

    private fun indexForGallery(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        } catch (e: Exception) {
            Log.w(TAG, "media scan failed for ${file.name}", e)
        }
    }
}
