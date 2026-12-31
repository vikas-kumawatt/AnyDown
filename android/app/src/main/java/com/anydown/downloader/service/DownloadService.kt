package com.anydown.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.anydown.downloader.MainActivity
import com.anydown.downloader.R
import com.anydown.downloader.data.DrivePrefs
import com.anydown.downloader.data.DriveTarget
import com.anydown.downloader.data.GoogleDriveClient
import com.anydown.downloader.data.YtDlpSource
import com.anydown.downloader.data.forLog
import com.anydown.downloader.domain.Errors
import com.anydown.downloader.domain.FormatPlanner
import com.anydown.downloader.domain.GoogleDrive
import com.anydown.downloader.domain.Links
import com.anydown.downloader.domain.QualityPref
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Runs downloads (and optional Google Drive uploads) in a foreground service.
 *
 * This isn't optional polish: Android freezes or kills background processes, and
 * a long video takes minutes. Without a foreground service and its notification,
 * transfers die the moment the app leaves the screen.
 *
 * Jobs are handled one at a time through a channel. A phone on mobile data
 * gains nothing from parallel transfers, and serialising keeps the notification
 * honest about what's happening.
 */
class DownloadService : Service() {

    companion object {
        private const val TAG = "DownloadService"
        private const val CHANNEL_ID = "downloads"
        private const val FOREGROUND_ID = 1

        /** Per download. Android allows no more than this a day; only there in case one hangs. */
        private const val MAX_AWAKE_MS = 6 * 60 * 60 * 1000L

        const val ACTION_ENQUEUE = "com.anydown.downloader.ENQUEUE"
        const val ACTION_UPLOAD_DRIVE = "com.anydown.downloader.UPLOAD_DRIVE"
        const val ACTION_CANCEL = "com.anydown.downloader.CANCEL"

        private const val EXTRA_JOB_ID = "jobId"
        private const val EXTRA_JOB_IDS = "jobIds"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_FILE_PATH = "filePath"

        /** Queues [requests] in order. The service reads them back off the bus. */
        fun enqueue(context: Context, requests: List<DownloadBus.Request>) {
            val drive = if (DrivePrefs.isEnabled(context)) DrivePrefs.target(context) else null
            queue(context, requests.map { it.copy(drive = drive) })
        }

        private fun queue(context: Context, requests: List<DownloadBus.Request>) {
            if (requests.isEmpty()) return
            val ids = requests.map { request ->
                val id = "job-${UUID.randomUUID()}"
                DownloadBus.put(
                    DownloadBus.Job(
                        id = id,
                        title = request.title,
                        label = request.option?.label ?: request.quality?.label.orEmpty(),
                        status = DownloadBus.Status.QUEUED,
                        request = request,
                    )
                )
                id
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putStringArrayListExtra(EXTRA_JOB_IDS, ArrayList(ids))
            }
            startForegroundCompat(context, intent)
        }

        /**
         * Runs a failed or stopped download again, as a new job in place of the
         * old one. A fresh id matters: the stopped attempt may still be winding
         * down, and mustn't be able to write its outcome onto the new one.
         */
        fun retry(context: Context, jobId: String) {
            val job = DownloadBus.get(jobId)?.takeIf { it.canRetry } ?: return
            val request = job.request ?: return
            DownloadBus.remove(jobId)
            queue(context, listOf(request.copy(refresh = true)))
        }

        /** Queues a manual or retry upload of an already-downloaded local file. */
        fun uploadToDrive(
            context: Context,
            jobId: String,
            filePath: String,
            title: String,
        ) {
            DownloadBus.update(jobId) {
                it.copy(
                    status = DownloadBus.Status.QUEUED,
                    percent = 0f,
                    etaSeconds = -1,
                    driveState = DownloadBus.DriveState.UPLOADING,
                    message = "Queued for Google Drive…",
                )
            }
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_UPLOAD_DRIVE
                putExtra(EXTRA_JOB_ID, jobId)
                putExtra(EXTRA_FILE_PATH, filePath)
                putExtra(EXTRA_TITLE, title)
            }
            startForegroundCompat(context, intent)
        }

        fun cancel(context: Context, jobId: String) {
            val intent = Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL
                putExtra(EXTRA_JOB_ID, jobId)
            }
            context.startService(intent)
        }

        private fun startForegroundCompat(context: Context, intent: Intent) {
            // startForegroundService requires us to call startForeground within
            // ~5 seconds, which onStartCommand does immediately.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private sealed interface Task {
        val jobId: String
        val title: String

        data class Download(
            override val jobId: String,
            override val title: String,
            val request: DownloadBus.Request,
        ) : Task

        data class UploadDrive(
            override val jobId: String,
            override val title: String,
            val filePath: String,
            val target: DriveTarget,
        ) : Task
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val queue = Channel<Task>(Channel.UNLIMITED)

    /** Tasks accepted but not finished. Main thread only, like [lastStartId]. */
    private var pendingTasks = 0

    /**
     * Passed to stopSelf so Android ignores the stop if another download was
     * requested in the meantime. A bare stopSelf() would drop that download.
     */
    private var lastStartId = 0

    private val awake: PowerManager.WakeLock by lazy {
        (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyDown:download")
            .apply { setReferenceCounted(false) }
    }

    private val notifications: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        createChannel()
        scope.launch { consume() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                intent.getStringExtra(EXTRA_JOB_ID)?.let { jobId ->
                    endJob(jobId, DownloadBus.Status.CANCELLED, "Cancelled", "Drive upload cancelled")
                }
            }

            ACTION_ENQUEUE -> {
                // Always, even with nothing to do: Android insists on it once the
                // service has been started this way.
                startForeground(
                    FOREGROUND_ID,
                    buildProgressNotification(
                        jobId = null,
                        title = getString(R.string.app_name),
                        prefix = "Starting",
                        indeterminate = true,
                        percent = 0f,
                    ),
                )
                intent.getStringArrayListExtra(EXTRA_JOB_IDS).orEmpty().forEach { id ->
                    val job = DownloadBus.get(id)
                    val request = job?.request
                    if (request == null) {
                        Log.w(TAG, "nothing known about job $id")
                    } else {
                        pendingTasks++
                        queue.trySend(Task.Download(id, job.title, request))
                    }
                }
                if (pendingTasks == 0) stopForeground(STOP_FOREGROUND_REMOVE)
            }

            ACTION_UPLOAD_DRIVE -> {
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
                if (jobId == null || filePath == null) {
                    Log.w(TAG, "malformed upload intent")
                } else {
                    val title = intent.getStringExtra(EXTRA_TITLE) ?: "upload"
                    pendingTasks++
                    startForeground(
                        FOREGROUND_ID,
                        buildProgressNotification(
                            jobId = jobId,
                            title = title,
                            prefix = "Uploading to Drive",
                            indeterminate = true,
                            percent = 0f,
                        ),
                    )
                    queue.trySend(
                        Task.UploadDrive(
                            jobId = jobId,
                            title = title,
                            filePath = filePath,
                            target = DrivePrefs.target(this),
                        )
                    )
                }
            }
        }
        // A Stop, or a malformed intent, can be what started the service. With
        // nothing to run it would otherwise sit in the background forever.
        if (pendingTasks == 0) stopSelf(startId)
        return START_NOT_STICKY
    }

    /**
     * Android 15+ allows this kind of service six hours a day, then calls this
     * and crashes the app unless the service stops within a few seconds.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground time limit reached")
        synchronized(progressLock) { isOver = true }
        // Last first, so ending the running one doesn't start the next.
        DownloadBus.jobs.value.filter { it.isActive }.asReversed().forEach { job ->
            endJob(
                job.id,
                DownloadBus.Status.FAILED,
                "Android's daily limit for background downloads was reached. Tap Retry.",
                "Android's daily background limit was reached",
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Ends a queued or running job from outside. The state goes first, so work in
     * flight sees the job is over before its process is killed.
     *
     * A job that already has its file is only uploading: the download succeeded
     * and stays that way.
     */
    private fun endJob(
        jobId: String,
        status: DownloadBus.Status,
        message: String,
        uploadMessage: String,
    ) {
        DownloadBus.updateIfActive(jobId) {
            if (it.filePath != null) {
                it.copy(
                    status = DownloadBus.Status.DONE,
                    percent = 100f,
                    message = "Saved locally · $uploadMessage",
                    driveState = DownloadBus.DriveState.FAILED,
                )
            } else {
                it.copy(status = status, message = message)
            }
        }
        YtDlpSource.cancel(jobId)
        GoogleDriveClient.cancel(jobId)
    }

    private suspend fun consume() {
        for (task in queue) {
            // Otherwise the phone dozes off partway once its screen is off.
            awake.acquire(MAX_AWAKE_MS)
            try {
                when (task) {
                    is Task.Download -> runDownload(task)
                    is Task.UploadDrive -> runDriveUpload(task.jobId, task.title, File(task.filePath), task.target)
                }
            } finally {
                if (awake.isHeld) awake.release()
            }
            withContext(Dispatchers.Main) {
                pendingTasks--
                if (pendingTasks == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(lastStartId)
                }
            }
        }
    }

    private suspend fun runDownload(task: Task.Download) {
        val started = DownloadBus.updateIfActive(task.jobId) {
            it.copy(
                status = DownloadBus.Status.RUNNING,
                percent = 0f,
                message = "Downloading…",
                driveState = DownloadBus.DriveState.NONE,
            )
        }
        if (!started) {
            Log.i(TAG, "job ${task.jobId} was stopped while queued")
            return
        }

        val request = task.request
        var title = task.title
        val downloaded = try {
            val option = chooseOption(task.jobId, request) { title = it }
            YtDlpSource.download(
                context = applicationContext,
                rawUrl = request.url,
                title = title,
                option = option,
                resumeKey = request.resumeKey,
                item = request.item,
                subtitles = request.subtitles,
                processId = task.jobId,
                isCancelled = { !DownloadBus.isActive(task.jobId) },
            ) { progress ->
                DownloadBus.updateIfActive(task.jobId) {
                    it.copy(
                        percent = progress.percent,
                        etaSeconds = progress.etaSeconds,
                        message = if (progress.percent > 0f) "Downloading…" else "Starting…",
                    )
                }
                showProgress(
                    buildProgressNotification(
                        jobId = task.jobId,
                        title = title,
                        prefix = "Downloading",
                        indeterminate = progress.percent <= 0f,
                        percent = progress.percent,
                    ),
                )
            }
        } catch (e: Exception) {
            // A cancel arrives as a process kill, which surfaces here as a
            // failure. Don't overwrite the cancelled state with an error.
            if (!DownloadBus.isActive(task.jobId)) {
                Log.i(TAG, "job ${task.jobId} cancelled")
                notifications.cancel(task.jobId.hashCode())
                return
            }

            val message = (e as? YtDlpSource.SourceException)?.classified?.message
                ?: e.message ?: "Download failed."
            Log.w(TAG, "job ${task.jobId} failed: ${e.forLog()}")
            val detail = (e as? YtDlpSource.SourceException)?.classified?.detail
            DownloadBus.updateIfActive(task.jobId) {
                it.copy(status = DownloadBus.Status.FAILED, message = message, detail = detail)
            }
            notifyFinished(task.jobId, title, message)
            return
        }
        val file = downloaded.file
        val saved = "Saved to Downloads/AnyDown" + (downloaded.note?.let { ", $it" } ?: "")

        // Recorded before anything else, so a Stop from here on only affects the
        // upload and never reports a finished download as cancelled.
        val stillWanted = DownloadBus.updateIfActive(task.jobId) {
            it.copy(filePath = file.absolutePath)
        }
        if (!stillWanted) return

        if (request.drive != null) {
            runDriveUpload(task.jobId, title, file, request.drive)
        } else {
            DownloadBus.updateIfActive(task.jobId) {
                it.copy(
                    status = DownloadBus.Status.DONE,
                    percent = 100f,
                    message = saved,
                    driveState = DownloadBus.DriveState.NONE,
                )
            }
            notifyFinished(task.jobId, title, saved)
        }
    }

    /**
     * What to download. Already decided when the link was read on screen; for shared
     * links and playlists, it's read now and the preferred quality chosen from it.
     */
    private suspend fun chooseOption(
        jobId: String,
        request: DownloadBus.Request,
        onTitle: (String) -> Unit,
    ): FormatPlanner.Option {
        val chosen = request.option
        // Direct links from the built-in resolvers expire, so a retry needs new ones.
        if (chosen != null && !(request.refresh && chosen.directUrl != null)) return chosen

        DownloadBus.updateIfActive(jobId) { it.copy(message = "Reading link…") }
        showProgress(
            buildProgressNotification(jobId, request.title, "Reading link", indeterminate = true, percent = 0f),
        )
        val media = whileActive(jobId) {
            YtDlpSource.resolve(applicationContext, request.url, request.item, request.itemId, processId = jobId)
        }
        if (media.playlist.isNotEmpty()) {
            throw YtDlpSource.SourceException(
                Errors.Classified(
                    Errors.Code.FAILED,
                    "This link holds ${media.playlist.size} videos. Paste it in AnyDown to choose which to download.",
                )
            )
        }
        if (chosen != null) return FormatPlanner.renewed(chosen, media.options)
            ?: throw YtDlpSource.SourceException(Errors.Classified(Errors.Code.GONE, YtDlpSource.VIDEOS_CHANGED))

        val option = (request.quality ?: QualityPref.BEST).pick(media.options)
            ?: throw YtDlpSource.SourceException(Errors.classify("No video formats found"))
        onTitle(media.title)
        DownloadBus.updateIfActive(jobId) { it.copy(title = media.title, label = option.label) }
        return option
    }

    /** Stop ends the job, not the coroutine doing it, so this passes it on. */
    private suspend fun <T> whileActive(jobId: String, work: suspend () -> T): T = coroutineScope {
        val doing = async { work() }
        val watching = launch {
            DownloadBus.jobs.first { jobs -> jobs.none { it.id == jobId && it.isActive } }
            doing.cancel()
        }
        try {
            doing.await()
        } finally {
            watching.cancel()
        }
    }

    private suspend fun runDriveUpload(jobId: String, title: String, file: File, target: DriveTarget) {
        val started = DownloadBus.updateIfActive(jobId) {
            it.copy(
                status = DownloadBus.Status.RUNNING,
                percent = 0f,
                etaSeconds = -1,
                filePath = file.absolutePath,
                driveState = DownloadBus.DriveState.UPLOADING,
                message = "Uploading to Drive/${target.folderName}…",
            )
        }
        if (!started) return
        showProgress(
            buildProgressNotification(
                jobId = jobId,
                title = title,
                prefix = "Uploading to Drive",
                indeterminate = true,
                percent = 0f,
            ),
        )

        try {
            if (!DrivePrefs.isConnected(applicationContext)) throw GoogleDriveClient.DriveException(
                GoogleDrive.DriveError(GoogleDrive.ErrorKind.AUTH_REQUIRED, "Google Drive was disconnected."),
            )
            val result = GoogleDriveClient.uploadFile(
                context = applicationContext,
                jobId = jobId,
                file = file,
                target = target,
                session = DownloadBus.get(jobId)?.driveSession,
                onSession = { session -> DownloadBus.updateIfActive(jobId) { it.copy(driveSession = session) } },
            ) { percent ->
                val wanted = DownloadBus.updateIfActive(jobId) {
                    it.copy(
                        percent = percent,
                        message = "Uploading to Drive/${target.folderName}…",
                    )
                }
                // Stop can land before the upload has registered for cancelling.
                if (!wanted) GoogleDriveClient.cancel(jobId)
                showProgress(
                    buildProgressNotification(
                        jobId = jobId,
                        title = title,
                        prefix = "Uploading to Drive",
                        indeterminate = percent <= 0f,
                        percent = percent,
                    ),
                )
            }

            // Switching it off counts right away. Switching it on is for the next ones.
            val deleteLocal = target.deleteLocal && DrivePrefs.load(applicationContext).deleteLocalAfterUpload
            val uploaded = "Uploaded to Drive/${result.folderName}"
            val message = DownloadBus.finishUpload(
                jobId,
                uploaded = uploaded,
                kept = if (deleteLocal && !result.isSafelyStored) {
                    "$uploaded · kept on this phone too, as Drive didn't confirm it"
                } else {
                    "$uploaded · kept locally"
                },
                removeCopy = if (deleteLocal && result.isSafelyStored) ({ removeLocalFile(file) }) else null,
            ) ?: return
            notifyFinished(jobId, title, message)
        } catch (e: GoogleDriveClient.DriveException) {
            // endJob already wrote the outcome, and the job may since have been
            // queued for another upload.
            if (e.error.kind == GoogleDrive.ErrorKind.CANCELLED || !DownloadBus.isActive(jobId)) {
                notifications.cancel(jobId.hashCode())
                return
            }

            Log.w(TAG, "drive upload failed for $jobId: ${Links.shortened(e.error.detail ?: e.forLog())}")
            val message = "Saved locally · ${e.error.message}"
            DownloadBus.updateIfActive(jobId) {
                it.copy(
                    status = DownloadBus.Status.DONE,
                    percent = 100f,
                    message = message,
                    filePath = file.absolutePath,
                    driveState = DownloadBus.DriveState.FAILED,
                )
            }
            notifyFinished(jobId, title, message)
        } catch (e: Exception) {
            Log.w(TAG, "unexpected drive upload failure for $jobId: ${e.forLog()}")
            val message = "Saved locally · Drive upload failed."
            DownloadBus.updateIfActive(jobId) {
                it.copy(
                    status = DownloadBus.Status.DONE,
                    percent = 100f,
                    message = message,
                    filePath = file.absolutePath,
                    driveState = DownloadBus.DriveState.FAILED,
                )
            }
            notifyFinished(jobId, title, message)
        }
    }

    private fun removeLocalFile(file: File): Boolean {
        if (!file.exists()) return true
        val deleted = try {
            file.delete()
        } catch (e: Exception) {
            Log.w(TAG, "couldn't delete local file ${file.name}", e)
            false
        }
        if (deleted) {
            try {
                MediaScannerConnection.scanFile(
                    applicationContext,
                    arrayOf(file.absolutePath),
                    null,
                    null,
                )
            } catch (e: Exception) {
                Log.w(TAG, "media scan cleanup failed for ${file.name}", e)
            }
        }
        return deleted
    }

    // ----------------------------------------------------------------------
    // Notifications
    // ----------------------------------------------------------------------

    private val progressLock = Any()
    private var isOver = false

    /** Not once Android has called time: the notification would come back, and stay. */
    private fun showProgress(notification: Notification) = synchronized(progressLock) {
        if (!isOver) notifications.notify(FOREGROUND_ID, notification)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.download_channel_name),
            NotificationManager.IMPORTANCE_LOW, // silent: progress shouldn't buzz
        ).apply {
            description = getString(R.string.download_channel_description)
            setShowBadge(false)
        }
        notifications.createNotificationChannel(channel)
    }

    /**
     * Opens the app, and with [openJob] that job's file as well. By id and not by
     * path: other apps can start our activity too, and mustn't choose the file.
     */
    private fun contentIntent(openJob: String? = null): PendingIntent = PendingIntent.getActivity(
        this,
        openJob?.hashCode() ?: 0,
        Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_DOWNLOAD)
            .apply { openJob?.let { putExtra(MainActivity.EXTRA_OPEN_JOB, it) } },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun cancelIntent(jobId: String): PendingIntent = PendingIntent.getService(
        this,
        jobId.hashCode(),
        Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL).putExtra(EXTRA_JOB_ID, jobId),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun buildProgressNotification(
        jobId: String?,
        title: String,
        prefix: String,
        indeterminate: Boolean,
        percent: Float,
    ): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(title)
        .setContentText(
            if (indeterminate) "$prefix…" else "$prefix · ${percent.toInt()}%"
        )
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(100, percent.toInt().coerceIn(0, 100), indeterminate)
        .setContentIntent(contentIntent())
        .apply {
            val waiting = DownloadBus.jobs.value.count { it.status == DownloadBus.Status.QUEUED }
            if (waiting > 0) setSubText("$waiting waiting")
            jobId?.let { addAction(0, "Cancel", cancelIntent(it)) }
        }
        .build()

    private fun notifyFinished(jobId: String, title: String, message: String) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(contentIntent(openJob = jobId.takeIf { DownloadBus.get(it)?.filePath != null }))
            .build()
        notifications.notify(jobId.hashCode(), notification)
    }

    override fun onDestroy() {
        queue.close()
        scope.cancel()
        super.onDestroy()
    }
}
