package com.anydown.downloader.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.anydown.downloader.data.DownloadPrefs
import com.anydown.downloader.data.DrivePrefs
import com.anydown.downloader.data.GoogleDriveClient
import com.anydown.downloader.data.ProxyFinder
import com.anydown.downloader.data.YtDlpSource
import com.anydown.downloader.domain.Errors
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.GoogleDrive
import com.anydown.downloader.domain.Links
import com.anydown.downloader.domain.Platforms
import com.anydown.downloader.domain.Playlists
import com.anydown.downloader.domain.QualityPref
import com.anydown.downloader.service.DownloadBus
import com.anydown.downloader.service.DownloadService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DownloaderViewModel(application: Application) : AndroidViewModel(application) {

    sealed interface Stage {
        data object Idle : Stage
        data object Resolving : Stage
        /** [url] is the link that was read, whatever the field says by now. */
        data class Ready(val media: YtDlpSource.Resolved, val url: String) : Stage
    }

    data class UiState(
        val acknowledged: Boolean = false,
        val url: String = "",
        val stage: Stage = Stage.Idle,
        /** Carries yt-dlp's raw output so the UI can offer "show details". */
        val error: Errors.Classified? = null,
        val notice: String? = null,
        val engineReady: Boolean = false,
        /** False when ffmpeg didn't load: quality is capped and merges fail. */
        val canMerge: Boolean = false,
        /** Used for shared links and lists. ASK means shared links wait for a choice. */
        val quality: QualityPref = QualityPref.ASK,
        val subtitles: Boolean = false,
        val subtitleLanguages: String = "",
        val settingsOpen: Boolean = false,
        /** Optional proxy for sites blocked at the network level. */
        val proxy: String = "",
        val advancedOpen: Boolean = false,
        /** True while ProxyFinder is testing candidates. */
        val findingProxy: Boolean = false,
        /** Outcome of the last proxy search, shown under the proxy field. */
        val proxyStatus: String? = null,
        /** Google Drive integration state. */
        val driveOpen: Boolean = false,
        val driveConnected: Boolean = false,
        val driveEmail: String? = null,
        val driveEnabled: Boolean = false,
        val driveDeleteLocal: Boolean = false,
        val driveFolderName: String = GoogleDrive.DEFAULT_FOLDER_NAME,
        val driveBusy: Boolean = false,
        val driveStatus: String? = null,
        val driveError: GoogleDrive.DriveError? = null,
        /** Google may still allow AnyDown in, and only its own page can change that. */
        val driveAccessLeft: Boolean = false,
    )

    private val prefs = application.getSharedPreferences("anydown", Context.MODE_PRIVATE)
    private val initialDrive = DrivePrefs.load(application)

    private val _state = MutableStateFlow(
        UiState(
            acknowledged = prefs.getBoolean(KEY_ACK, false),
            quality = DownloadPrefs.quality(application),
            subtitles = DownloadPrefs.subtitlesOn(application),
            subtitleLanguages = DownloadPrefs.languages(application),
            proxy = YtDlpSource.getProxy(application),
            driveConnected = initialDrive.connected,
            driveEmail = initialDrive.accountEmail,
            driveEnabled = initialDrive.enabled,
            driveDeleteLocal = initialDrive.deleteLocalAfterUpload,
            driveFolderName = initialDrive.folderName,
        )
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var resolveJob: Job? = null
    private var reads = 0

    init {
        viewModelScope.launch {
            runCatching { YtDlpSource.ensureInitialised(getApplication()) }
                .onSuccess {
                    _state.update {
                        it.copy(engineReady = true, canMerge = YtDlpSource.canMerge)
                    }
                }
                .onFailure { error -> _state.update { it.copy(error = classify(error)) } }
        }
    }

    fun acknowledge() {
        prefs.edit().putBoolean(KEY_ACK, true).apply()
        _state.update { it.copy(acknowledged = true) }
    }

    fun onUrlChange(url: String) {
        _state.update { it.copy(url = url, error = null) }
    }

    /** The list that the video on screen is part of, whatever the field says by now. */
    fun resolvePlaylist() {
        val ready = _state.value.stage as? Stage.Ready ?: return
        read(ready.url, wholePlaylist = true)
    }

    fun cancelResolve() {
        resolveJob?.cancel()
        _state.update { if (it.stage is Stage.Resolving) it.copy(stage = Stage.Idle) else it }
    }

    fun resolve() {
        val text = _state.value.url.trim()
        val links = Links.extract(text)
        if (links.size > 1) {
            resolveJob?.cancel()
            _state.update {
                it.copy(stage = Stage.Ready(linkList(links), text), error = null, notice = null)
            }
            return
        }
        read(links.firstOrNull() ?: text, wholePlaylist = false)
    }

    private fun read(url: String, wholePlaylist: Boolean) {
        Platforms.rejectionReason(url)?.let { reason ->
            _state.update {
                it.copy(
                    stage = Stage.Idle,
                    error = Errors.Classified(Errors.Code.UNSUPPORTED_URL, reason),
                )
            }
            return
        }

        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            _state.update { it.copy(stage = Stage.Resolving, error = null, notice = null) }
            runCatching {
                YtDlpSource.resolve(getApplication(), url, wholePlaylist = wholePlaylist, processId = "read-${reads++}")
            }
                .onSuccess { media ->
                    _state.update {
                        it.copy(
                            stage = Stage.Ready(media, url),
                            engineReady = true,
                            canMerge = YtDlpSource.canMerge,
                        )
                    }
                }
                .onFailure { error ->
                    // Stopped, and another link may already be in its place.
                    if (error is CancellationException || !isActive) return@onFailure
                    _state.update { it.copy(stage = Stage.Idle, error = classify(error)) }
                }
        }
    }

    /** Several pasted links, shown like a playlist. Each is read when its turn comes. */
    private fun linkList(links: List<String>) = YtDlpSource.Resolved(
        title = "${links.size} links",
        thumbnail = null,
        durationSeconds = null,
        uploader = null,
        options = emptyList(),
        playlist = links.map { Playlists.Entry(url = it, title = it.substringAfter("://")) },
    )

    fun download(option: FormatPlanner.Option) {
        val ready = _state.value.stage as? Stage.Ready ?: return
        DownloadService.enqueue(
            getApplication(),
            listOf(DownloadBus.Request(ready.url, ready.media.title, option, subtitles = subtitleOption())),
        )
        _state.update { it.copy(notice = "${option.label} ${destination()}") }
    }

    /** Downloads chosen entries of a playlist or list of links. */
    fun downloadEntries(entries: List<Playlists.Entry>, quality: QualityPref) {
        if (entries.isEmpty()) return
        DownloadService.enqueue(
            getApplication(),
            entries.map {
                DownloadBus.Request(it.url, it.title, option = null, quality, it.item, it.itemId, subtitleOption())
            },
        )
        val count = if (entries.size == 1) "1 download" else "${entries.size} downloads"
        _state.update { it.copy(notice = "$count ${destination()}") }
    }

    /**
     * True when links shared from another app should start downloading right away.
     * Not before the first-launch screen has been agreed to.
     */
    val downloadsSharedLinks: Boolean
        get() = _state.value.acknowledged && _state.value.quality != QualityPref.ASK

    fun downloadShared(links: List<String>) = downloadEntries(linkList(links).playlist, _state.value.quality)

    private fun subtitleOption() = DownloadPrefs.subtitleOption(getApplication())

    private fun destination(): String {
        val current = _state.value
        return if (current.driveConnected && current.driveEnabled) {
            "queued — will upload to Drive/${GoogleDrive.sanitizeFolderName(current.driveFolderName)}."
        } else {
            "queued — progress is below."
        }
    }

    fun toggleSettings() = _state.update { it.copy(settingsOpen = !it.settingsOpen) }

    fun setQuality(quality: QualityPref) {
        DownloadPrefs.setQuality(getApplication(), quality)
        _state.update { it.copy(quality = quality) }
    }

    fun setSubtitles(on: Boolean) {
        DownloadPrefs.setSubtitlesOn(getApplication(), on)
        _state.update { it.copy(subtitles = on) }
    }

    fun setSubtitleLanguages(languages: String) {
        DownloadPrefs.setLanguages(getApplication(), languages)
        _state.update { it.copy(subtitleLanguages = languages) }
    }

    /** Last first, so stopping the running one doesn't start the next. */
    fun stopAll() = DownloadBus.jobs.value.filter { it.isActive }.asReversed()
        .forEach { DownloadService.cancel(getApplication(), it.id) }

    fun retryJob(jobId: String) = DownloadService.retry(getApplication(), jobId)

    /** Android 10 and older only; see [com.anydown.downloader.MainActivity]. */
    fun onStorageDenied() {
        _state.update {
            it.copy(
                error = Errors.Classified(
                    Errors.Code.FAILED,
                    "AnyDown needs storage permission to save files on this version of " +
                        "Android. Allow it in Settings → Apps → AnyDown → Permissions.",
                )
            )
        }
    }

    fun uploadJobToDrive(job: DownloadBus.Job) {
        val filePath = job.filePath ?: return
        if (!_state.value.driveConnected) {
            _state.update {
                it.copy(
                    driveOpen = true,
                    driveStatus = "Connect Google Drive first to upload.",
                    driveError = null,
                )
            }
            return
        }
        DownloadService.uploadToDrive(
            context = getApplication(),
            jobId = job.id,
            filePath = filePath,
            title = job.title,
        )
    }

    /** Updates the bundled yt-dlp, which is how broken extractors get fixed. */
    fun updateEngine() {
        viewModelScope.launch {
            _state.update { it.copy(notice = "Updating yt-dlp…", error = null) }
            runCatching { YtDlpSource.updateEngine(getApplication()) }
                .onSuccess { message -> _state.update { it.copy(notice = message) } }
                .onFailure { error ->
                    _state.update { it.copy(notice = null, error = classify(error)) }
                }
        }
    }

    fun toggleAdvanced() {
        _state.update { it.copy(advancedOpen = !it.advancedOpen) }
    }

    fun toggleDrivePanel() {
        _state.update { it.copy(driveOpen = !it.driveOpen) }
    }

    fun onDriveAuthBusy(busy: Boolean) {
        _state.update {
            it.copy(
                driveBusy = busy,
                driveError = if (busy) null else it.driveError,
                driveStatus = if (busy) "Connecting Google Drive…" else it.driveStatus,
            )
        }
    }

    fun onDriveAuthorized(accessToken: String) {
        viewModelScope.launch {
            _state.update { it.copy(driveBusy = true, driveError = null) }
            val email = GoogleDriveClient.fetchUserEmail(accessToken)
            DrivePrefs.setConnected(getApplication(), email)
            val saved = DrivePrefs.load(getApplication())
            _state.update {
                it.copy(
                    driveBusy = false,
                    driveConnected = saved.connected,
                    driveEmail = saved.accountEmail,
                    driveEnabled = saved.enabled,
                    driveDeleteLocal = saved.deleteLocalAfterUpload,
                    driveFolderName = saved.folderName,
                    driveStatus = "Connected${saved.accountEmail?.let { e -> " as $e" } ?: ""}.",
                    driveError = null,
                    driveAccessLeft = false,
                )
            }
        }
    }

    fun onDriveAuthFailed(error: GoogleDrive.DriveError) {
        _state.update {
            it.copy(
                driveBusy = false,
                driveStatus = null,
                driveError = error,
            )
        }
    }

    fun onDriveDisconnect() {
        if (_state.value.driveBusy) return
        viewModelScope.launch {
            _state.update { it.copy(driveBusy = true, driveError = null, driveStatus = "Disconnecting…") }
            val revoked = GoogleDriveClient.disconnect(getApplication())
            val saved = DrivePrefs.load(getApplication())
            _state.update {
                it.copy(
                    driveBusy = false,
                    driveConnected = saved.connected,
                    driveEmail = saved.accountEmail,
                    driveEnabled = saved.enabled,
                    driveDeleteLocal = saved.deleteLocalAfterUpload,
                    driveFolderName = saved.folderName,
                    driveStatus = if (revoked) "Disconnected from Google Drive." else {
                        "Disconnected on this phone. Google couldn't be told, so it may still allow AnyDown in. " +
                            "You can remove AnyDown on Google's own page."
                    },
                    driveError = null,
                    driveAccessLeft = !revoked,
                )
            }
        }
    }

    fun onDriveEnabledChange(enabled: Boolean) {
        DrivePrefs.setEnabled(getApplication(), enabled)
        _state.update { it.copy(driveEnabled = enabled, driveStatus = null) }
    }

    fun onDriveDeleteLocalChange(deleteLocal: Boolean) {
        DrivePrefs.setDeleteLocal(getApplication(), deleteLocal)
        _state.update { it.copy(driveDeleteLocal = deleteLocal) }
    }

    fun onDriveFolderChange(folderName: String) {
        DrivePrefs.setFolderName(getApplication(), folderName)
        _state.update { it.copy(driveFolderName = folderName, driveStatus = null) }
    }

    /** Persisted immediately so it survives the app being killed mid-edit. */
    fun onProxyChange(proxy: String) {
        YtDlpSource.setProxy(getApplication(), proxy)
        _state.update { it.copy(proxy = proxy, proxyStatus = null) }
    }

    /**
     * Fills the proxy field with a free public proxy that can reach the site in
     * the link field right now (or the internet at large, if it's empty).
     */
    fun findProxy() {
        if (_state.value.findingProxy) return
        viewModelScope.launch {
            _state.update {
                it.copy(findingProxy = true, proxyStatus = "Testing public proxies…")
            }
            runCatching { ProxyFinder.find(_state.value.url) }
                .onSuccess { found ->
                    onProxyChange(found.proxy)
                    _state.update {
                        it.copy(
                            findingProxy = false,
                            proxyStatus = "Found one that answered in ${found.latencyMs} ms.",
                        )
                    }
                }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    _state.update {
                        it.copy(
                            findingProxy = false,
                            proxyStatus = error.message ?: "Couldn't find a working proxy.",
                        )
                    }
                }
        }
    }

    fun clearFinishedJobs() {
        viewModelScope.launch(Dispatchers.IO) {
            val kept = DownloadBus.clearFinished { job ->
                job.canRetry && job.request?.let { YtDlpSource.hasUnfinished(it.resumeKey) } == true
            }
            YtDlpSource.pruneUnfinished(DownloadBus::canResume)
            if (kept > 0) _state.update {
                it.copy(
                    notice = (if (kept == 1) "Kept 1 unfinished download, so you can carry on with it. "
                    else "Kept $kept unfinished downloads, so you can carry on with them. ") + "Remove deletes what's there.",
                )
            }
        }
    }

    /** One entry that's over, and whatever part of it was downloaded. */
    fun removeJob(jobId: String) {
        if (DownloadBus.isActive(jobId)) return
        DownloadBus.remove(jobId)
        viewModelScope.launch(Dispatchers.IO) { YtDlpSource.pruneUnfinished(DownloadBus::canResume) }
    }

    fun dismissMessages() {
        _state.update { it.copy(error = null, notice = null) }
    }

    /** Keeps yt-dlp's raw text attached so the UI can reveal it on demand. */
    private fun classify(error: Throwable): Errors.Classified =
        (error as? YtDlpSource.SourceException)?.classified
            ?: Errors.classify(error.message)

    private companion object {
        const val KEY_ACK = "rights_acknowledged_v1"
    }
}
