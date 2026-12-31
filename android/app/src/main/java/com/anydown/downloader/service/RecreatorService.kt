package com.anydown.downloader.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.anydown.downloader.MainActivity
import com.anydown.downloader.R
import com.anydown.downloader.data.FfmpegRunner
import com.anydown.downloader.data.RecreatorEngine
import com.anydown.downloader.data.RecreatorProjects
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import com.anydown.downloader.service.RecreatorBus.ItemStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private typealias Progress = (percent: Float, stage: String, log: String) -> Unit

/**
 * Foreground service for Meme Compilation Recreator so Android doesn't kill
 * long FFmpeg jobs when the user switches apps or locks the screen.
 */
class RecreatorService : Service() {

    companion object {
        private const val CHANNEL_ID = "recreator"
        private const val FOREGROUND_ID = 2
        private const val RESULT_ID = 3

        const val ACTION_RUN = "com.anydown.downloader.RECREATE_RUN"
        const val ACTION_RERENDER = "com.anydown.downloader.RECREATE_RERENDER"
        const val ACTION_RENDER_BATCH = "com.anydown.downloader.RECREATE_RENDER_BATCH"
        const val ACTION_CANCEL = "com.anydown.downloader.RECREATE_CANCEL"

        private const val EXTRA_JOB_ID = "jobId"
        private const val EXTRA_REF_URIS = "refUris"
        private const val EXTRA_OG_URIS = "ogUris"
        private const val EXTRA_PRESET = "preset"
        private const val EXTRA_ASPECT = "aspect"
        private const val EXTRA_CROP_MODE = "cropMode"
        private const val EXTRA_AUDIO_MODE = "audioMode"
        private const val EXTRA_AUTO_TIMING = "autoTiming"
        private const val EXTRA_REVIEW = "review"
        private const val EXTRA_BATCH = "batch"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_PROJECT_IDS = "projectIds"

        private const val NO_MEMORY = "This phone ran out of memory on that one. A shorter original, cut to the part you need, usually works."

        /** Longer than any run Android allows; only there in case one hangs. */
        private const val MAX_AWAKE_MS = 12 * 60 * 60 * 1000L

        /**
         * Jobs share one working folder. Held process-wide because a stopped job
         * can outlive its service instance for a moment while it winds down.
         */
        private val workLock = Mutex()

        fun startPipeline(
            context: Context,
            /** Each with the name its project gets. */
            refs: List<Pair<Uri, String>>,
            ogUris: List<Uri>,
            preset: QualityPreset,
            aspect: OutputAspect = OutputAspect.SQUARE,
            cropMode: CropMode,
            audioMode: AudioMode,
            autoTiming: Boolean = true,
            reviewFirst: Boolean = false,
            /** Videos of the current batch that [refs] are another try at, in the same order. */
            insteadOf: List<String> = emptyList(),
        ): String {
            val jobId = "rec-${System.currentTimeMillis()}"
            val isBatch = refs.size > 1 || insteadOf.isNotEmpty()
            if (!isBatch) {
                RecreatorBus.reset(jobId, "Preparing…")
            } else {
                val items = refs.mapIndexed { i, (uri, name) ->
                    RecreatorBus.BatchItem(projectId(jobId, i), name, uri.toString())
                }
                RecreatorBus.startBatch(jobId, items, "Preparing…", insteadOf)
            }
            val intent = Intent(context, RecreatorService::class.java).apply {
                action = ACTION_RUN
                putExtra(EXTRA_JOB_ID, jobId)
                putStringArrayListExtra(EXTRA_REF_URIS, ArrayList(refs.map { it.first.toString() }))
                putStringArrayListExtra(EXTRA_NAMES, ArrayList(refs.map { it.second }))
                putStringArrayListExtra(EXTRA_OG_URIS, ArrayList(ogUris.map { it.toString() }))
                putExtra(EXTRA_PRESET, preset.name)
                putExtra(EXTRA_ASPECT, aspect.name)
                putExtra(EXTRA_CROP_MODE, cropMode.name)
                putExtra(EXTRA_AUDIO_MODE, audioMode.name)
                putExtra(EXTRA_AUTO_TIMING, autoTiming)
                putExtra(EXTRA_REVIEW, reviewFirst)
                putExtra(EXTRA_BATCH, isBatch)
            }
            startForegroundCompat(context, intent)
            return jobId
        }

        /** For when the app opens: a run that was killed had no chance to tidy up. */
        suspend fun dropLeftovers(context: Context) = withContext(Dispatchers.IO) {
            if (workLock.tryLock()) {
                try {
                    RecreatorProjects.dropLeftovers(context)
                    RecreatorEngine.dropUnfinished()
                } finally {
                    workLock.unlock()
                }
            }
        }

        private fun projectId(jobId: String, index: Int) = "$jobId-${index + 1}"

        /** Renders projects of the current batch, one after another. */
        fun startBatchRender(context: Context, projectIds: List<String>) {
            val jobId = "rerender-${System.currentTimeMillis()}"
            RecreatorBus.startBatchRender(jobId, projectIds, "Rendering…")
            val intent = Intent(context, RecreatorService::class.java).apply {
                action = ACTION_RENDER_BATCH
                putExtra(EXTRA_JOB_ID, jobId)
                putStringArrayListExtra(EXTRA_PROJECT_IDS, ArrayList(projectIds))
            }
            startForegroundCompat(context, intent)
        }

        fun startRerender(context: Context): String {
            val jobId = "rerender-${System.currentTimeMillis()}"
            RecreatorBus.resetForRerender(jobId, "Re-rendering…")
            val intent = Intent(context, RecreatorService::class.java).apply {
                action = ACTION_RERENDER
                putExtra(EXTRA_JOB_ID, jobId)
            }
            startForegroundCompat(context, intent)
            return jobId
        }

        fun cancel(context: Context) {
            val intent = Intent(context, RecreatorService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        private fun startForegroundCompat(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null
    @Volatile private var activeJobId: String? = null

    /** Held to show progress, and to end a job. Or its notification could come back after it was taken away. */
    private val progressLock = Any()
    private var lastStartId = 0

    /** Such as "2 of 5 · ", for in front of what's being done. Only the job holding [workLock] sets it. */
    @Volatile private var batchCount = ""

    private val notifications: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                stopCurrentJob()
                RecreatorBus.cancelled()
                stopWork()
            }

            ACTION_RUN -> {
                startForeground(FOREGROUND_ID, buildNotification("Recreating video…", 0))
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val refStrs = intent.getStringArrayListExtra(EXTRA_REF_URIS).orEmpty()
                val names = intent.getStringArrayListExtra(EXTRA_NAMES).orEmpty()
                val ogStrs = intent.getStringArrayListExtra(EXTRA_OG_URIS).orEmpty()
                if (jobId == null || refStrs.isEmpty() || ogStrs.isEmpty()) {
                    RecreatorBus.fail("Missing reference or OG source(s).")
                    if (activeJobId == null) stopWork()
                    return START_NOT_STICKY
                }
                val preset = runCatching {
                    QualityPreset.valueOf(intent.getStringExtra(EXTRA_PRESET) ?: "")
                }.getOrDefault(QualityPreset.MAX_QUALITY)
                val aspect = runCatching {
                    OutputAspect.valueOf(intent.getStringExtra(EXTRA_ASPECT) ?: "")
                }.getOrDefault(OutputAspect.SQUARE)
                val cropMode = runCatching {
                    CropMode.valueOf(intent.getStringExtra(EXTRA_CROP_MODE) ?: "")
                }.getOrDefault(CropMode.AUTO)
                val audioMode = runCatching {
                    AudioMode.valueOf(intent.getStringExtra(EXTRA_AUDIO_MODE) ?: "")
                }.getOrDefault(AudioMode.REF)
                val autoTiming = intent.getBooleanExtra(EXTRA_AUTO_TIMING, true)
                val reviewFirst = intent.getBooleanExtra(EXTRA_REVIEW, false)
                val isBatch = intent.getBooleanExtra(EXTRA_BATCH, false)
                val req = RecreatorEngine.RecreateRequest(
                    jobId = jobId,
                    refs = refStrs.mapIndexed { i, uri ->
                        RecreatorEngine.Reference(projectId(jobId, i), names.getOrElse(i) { "Untitled" }, Uri.parse(uri))
                    },
                    ogUris = ogStrs.map(Uri::parse),
                    preset = preset,
                    aspect = aspect,
                    cropMode = cropMode,
                    audioMode = audioMode,
                    autoTiming = autoTiming,
                )
                launchJob(jobId, "Recreate failed.") { onProgress ->
                    try {
                        if (isBatch) recreateBatch(req, reviewFirst, onProgress)
                        else recreateOne(req, reviewFirst, onProgress)
                    } finally {
                        RecreatorProjects.dropLeftovers(this@RecreatorService)
                    }
                }
            }

            ACTION_RENDER_BATCH -> {
                startForeground(FOREGROUND_ID, buildNotification("Rendering videos…", 0))
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val ids = intent.getStringArrayListExtra(EXTRA_PROJECT_IDS).orEmpty()
                if (jobId == null || ids.isEmpty()) {
                    RecreatorBus.fail("Nothing to render.")
                    if (activeJobId == null) stopWork()
                    return START_NOT_STICKY
                }
                launchJob(jobId, "Render failed.") { onProgress ->
                    runBatch(jobId, ids) { id ->
                        val project = RecreatorProjects.load(this@RecreatorService, id)
                            ?: error("Its files are missing or damaged.")
                        renderItem(jobId, id, project.plan, onProgress)
                    }
                }
            }

            ACTION_RERENDER -> {
                startForeground(FOREGROUND_ID, buildNotification("Re-rendering 1:1 video…", 0))
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val plan = RecreatorBus.state.value.plan
                val projectId = RecreatorBus.state.value.projectId
                if (jobId == null || plan == null || projectId == null) {
                    RecreatorBus.fail("No edit plan loaded to re-render.")
                    if (activeJobId == null) stopWork()
                    return START_NOT_STICKY
                }
                launchJob(jobId, "Re-render failed.") { onProgress ->
                    showFinished(jobId, RecreatorEngine.renderPlan(this@RecreatorService, jobId, projectId, plan, onProgress))
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Shots that aren't in the originals need a person, whatever was asked for. */
    private fun needsReview(plan: EditPlan, reviewFirst: Boolean) = reviewFirst || plan.shots.any { it.isMissing }

    private suspend fun recreateOne(req: RecreatorEngine.RecreateRequest, reviewFirst: Boolean, onProgress: Progress) {
        val ref = req.refs.single()
        val prepared = RecreatorEngine.prepare(this, req, onProgress)
        val plan = RecreatorEngine.buildPlan(this, req, ref, prepared, onProgress)
        RecreatorBus.planReady(plan, ref.projectId, ref.name, req.jobId)
        if (needsReview(plan, reviewFirst)) {
            RecreatorBus.review(req.jobId)
            notifyResult(req.jobId, "Shots are ready to check", "Tap to look them over, then render.")
        } else {
            showFinished(req.jobId, RecreatorEngine.renderPlan(this, req.jobId, ref.projectId, plan, onProgress))
        }
    }

    private fun showFinished(jobId: String, res: RecreatorEngine.RecreateResult) {
        RecreatorBus.complete(
            plan = res.plan,
            outputPath = res.outputPath,
            verifyGridPath = res.verifyGridPath,
            durationSec = res.durationSec,
            refDurationSec = res.refDurationSec,
            jobId = jobId,
        )
        notifyResult(jobId, "Your video is ready", File(res.outputPath).name)
    }

    private suspend fun recreateBatch(req: RecreatorEngine.RecreateRequest, reviewFirst: Boolean, onProgress: Progress) {
        val jobId = req.jobId
        val prepared = RecreatorEngine.prepare(this, req, onProgress)
        val refs = req.refs.associateBy { it.projectId }
        runBatch(jobId, refs.keys.toList()) { id ->
            val plan = RecreatorEngine.buildPlan(this, req, refs.getValue(id), prepared, onProgress)
            RecreatorBus.updateItem(jobId, id) { item ->
                item.copy(isMatched = true, missing = plan.shots.count { it.isMissing })
            }
            if (needsReview(plan, reviewFirst)) RecreatorBus.updateItem(jobId, id) { it.copy(status = ItemStatus.REVIEW) }
            else renderItem(jobId, id, plan, onProgress)
        }
    }

    private suspend fun renderItem(jobId: String, id: String, plan: EditPlan, onProgress: Progress) {
        val res = RecreatorEngine.renderPlan(this, jobId, id, plan, onProgress)
        // Kept for the open project only, or a batch would fill the phone with them.
        RecreatorProjects.dropSegments(this, id)
        RecreatorBus.updateItem(jobId, id) { it.copy(status = ItemStatus.DONE, outputPath = res.outputPath) }
    }

    /** One after another. A video that fails is noted, and the rest carry on. */
    private suspend fun runBatch(jobId: String, ids: List<String>, work: suspend (id: String) -> Unit) {
        ids.forEachIndexed { i, id ->
            if (ids.size > 1) batchCount = "${i + 1} of ${ids.size} · "
            RecreatorBus.updateItem(jobId, id) { it.copy(status = ItemStatus.RUNNING) }
            try {
                work(id)
            } catch (e: Exception) {
                // Stopping kills ffmpeg, which looks like any other failure.
                currentCoroutineContext().ensureActive()
                RecreatorBus.updateItem(jobId, id) { it.copy(status = ItemStatus.FAILED, error = e.message ?: "Something went wrong.") }
            } catch (_: OutOfMemoryError) {
                RecreatorBus.updateItem(jobId, id) { it.copy(status = ItemStatus.FAILED, error = NO_MEMORY) }
            }
        }
        RecreatorBus.batchFinished(jobId)
        val items = RecreatorBus.batch.value
        val title = if (items.any { it.status == ItemStatus.REVIEW }) "Videos are ready to check" else "Your videos are done"
        notifyResult(jobId, title, RecreatorBus.summary(items))
    }

    private fun launchJob(
        jobId: String,
        failMessage: String,
        block: suspend (onProgress: Progress) -> Unit,
    ) {
        stopCurrentJob()
        activeJobId = jobId
        currentJob = scope.launch {
            try {
                workLock.withLock {
                    // Otherwise the phone dozes off partway once its screen is off.
                    val awake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnyDown:recreate")
                    awake.acquire(MAX_AWAKE_MS)
                    batchCount = ""
                    try {
                        block { pct, step, log ->
                            val stage = batchCount + step
                            RecreatorBus.progress(pct, stage, log, jobId)
                            synchronized(progressLock) {
                                if (activeJobId == jobId) {
                                    notifications.notify(FOREGROUND_ID, buildNotification(stage, pct.toInt()))
                                }
                            }
                        }
                    } finally {
                        if (awake.isHeld) awake.release()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Stopping kills ffmpeg. Whoever stopped it says why.
                currentCoroutineContext().ensureActive()
                RecreatorBus.fail(e.message ?: failMessage, jobId)
                notifyResult(jobId, failMessage, e.message.orEmpty())
            } catch (_: OutOfMemoryError) {
                // By now whatever filled it has been let go, and the app is fine.
                RecreatorBus.fail(NO_MEMORY, jobId)
                notifyResult(jobId, failMessage, NO_MEMORY)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    // Only the current job may stop the service. One that was
                    // replaced would take its replacement down with it.
                    if (activeJobId == jobId) stopWork()
                }
            }
        }
    }

    /**
     * Tells someone who has left the app. The progress notification disappears
     * with the service, so without this a long job ends without a word.
     */
    private fun notifyResult(jobId: String, title: String, text: String) {
        if (activeJobId != jobId || AppVisibility.isVisible) return
        notifications.notify(
            RESULT_ID,
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text.take(200))
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build(),
        )
    }

    /** The coroutine first: a killed ffmpeg must not lead to the next one starting. */
    private fun stopCurrentJob() {
        currentJob?.cancel()
        activeJobId?.let { FfmpegRunner.cancel(it) }
        currentJob = null
        synchronized(progressLock) { activeJobId = null }
    }

    /** [lastStartId] makes Android ignore this if a new job was just requested. */
    private fun stopWork() {
        currentJob = null
        synchronized(progressLock) { activeJobId = null }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    /**
     * Android 15+ allows this kind of service six hours a day, then calls this
     * and crashes the app unless the service stops within a few seconds.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val jobId = activeJobId
        val why = "Android's daily limit for background work was reached. Open the app and start again."
        jobId?.let { notifyResult(it, "Stopped before it finished", why) }
        stopCurrentJob()
        RecreatorBus.fail(why, jobId)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        // Nothing is left running when the app itself ends the service.
        activeJobId?.let { RecreatorBus.fail("Android stopped this before it finished. Start it again.", it) }
        stopCurrentJob()
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Meme Recreator",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Progress notifications for on-device 1:1 video recreation."
        }
        notifications.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String, progress: Int): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("AnyDown Recreator")
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .addAction(
                0, "Cancel",
                PendingIntent.getService(
                    this, 1,
                    Intent(this, RecreatorService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_RECREATE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
