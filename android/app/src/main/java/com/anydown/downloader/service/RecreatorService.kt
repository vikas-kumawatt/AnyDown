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
import androidx.core.app.NotificationCompat
import com.anydown.downloader.MainActivity
import com.anydown.downloader.R
import com.anydown.downloader.data.FfmpegRunner
import com.anydown.downloader.data.RecreatorEngine
import com.anydown.downloader.domain.recreator.RecreatorModels.AudioMode
import com.anydown.downloader.domain.recreator.RecreatorModels.CropMode
import com.anydown.downloader.domain.recreator.RecreatorModels.OutputAspect
import com.anydown.downloader.domain.recreator.RecreatorModels.QualityPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service for Meme Compilation Recreator so Android doesn't kill
 * long FFmpeg jobs when the user switches apps or locks the screen.
 */
class RecreatorService : Service() {

    companion object {
        private const val CHANNEL_ID = "recreator"
        private const val FOREGROUND_ID = 2

        const val ACTION_RUN = "com.anydown.downloader.RECREATE_RUN"
        const val ACTION_RERENDER = "com.anydown.downloader.RECREATE_RERENDER"
        const val ACTION_CANCEL = "com.anydown.downloader.RECREATE_CANCEL"

        private const val EXTRA_JOB_ID = "jobId"
        private const val EXTRA_REF_URI = "refUri"
        private const val EXTRA_OG_URIS = "ogUris"
        private const val EXTRA_PRESET = "preset"
        private const val EXTRA_ASPECT = "aspect"
        private const val EXTRA_CROP_MODE = "cropMode"
        private const val EXTRA_AUDIO_MODE = "audioMode"
        private const val EXTRA_AUTO_TIMING = "autoTiming"

        fun startPipeline(
            context: Context,
            refUri: Uri,
            ogUris: List<Uri>,
            preset: QualityPreset,
            aspect: OutputAspect = OutputAspect.SQUARE,
            cropMode: CropMode,
            audioMode: AudioMode,
            autoTiming: Boolean = true,
        ): String {
            val jobId = "rec-${System.currentTimeMillis()}"
            RecreatorBus.reset(jobId, "Preparing…")
            val intent = Intent(context, RecreatorService::class.java).apply {
                action = ACTION_RUN
                putExtra(EXTRA_JOB_ID, jobId)
                putExtra(EXTRA_REF_URI, refUri.toString())
                putStringArrayListExtra(EXTRA_OG_URIS, ArrayList(ogUris.map { it.toString() }))
                putExtra(EXTRA_PRESET, preset.name)
                putExtra(EXTRA_ASPECT, aspect.name)
                putExtra(EXTRA_CROP_MODE, cropMode.name)
                putExtra(EXTRA_AUDIO_MODE, audioMode.name)
                putExtra(EXTRA_AUTO_TIMING, autoTiming)
            }
            startForegroundCompat(context, intent)
            return jobId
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
    private var activeJobId: String? = null

    private val notifications: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJobId?.let { FfmpegRunner.cancel(it) }
                currentJob?.cancel()
                RecreatorBus.cancelled()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }

            ACTION_RUN -> {
                startForeground(FOREGROUND_ID, buildNotification("Recreating video…", 0))
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val refStr = intent.getStringExtra(EXTRA_REF_URI)
                val ogStrs = intent.getStringArrayListExtra(EXTRA_OG_URIS).orEmpty()
                if (jobId == null || refStr == null || ogStrs.isEmpty()) {
                    RecreatorBus.fail("Missing reference or OG source(s).")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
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

                activeJobId = jobId
                currentJob?.cancel()
                currentJob = scope.launch {
                    try {
                        val res = RecreatorEngine.runFullPipeline(
                            context = this@RecreatorService,
                            req = RecreatorEngine.RecreateRequest(
                                jobId = jobId,
                                refUri = Uri.parse(refStr),
                                ogUris = ogStrs.map(Uri::parse),
                                preset = preset,
                                aspect = aspect,
                                cropMode = cropMode,
                                audioMode = audioMode,
                                autoTiming = autoTiming,
                            ),
                            onProgress = { pct, stage, log ->
                                RecreatorBus.progress(pct, stage, log)
                                notifications.notify(FOREGROUND_ID, buildNotification(stage, pct.toInt()))
                            },
                        )
                        RecreatorBus.complete(
                            plan = res.plan,
                            outputPath = res.outputPath,
                            verifyGridPath = res.verifyGridPath,
                            durationSec = res.durationSec,
                            refDurationSec = res.refDurationSec,
                        )
                    } catch (_: CancellationException) {
                        RecreatorBus.cancelled()
                    } catch (e: Exception) {
                        if (RecreatorBus.state.value.status != RecreatorBus.Status.CANCELLED) {
                            RecreatorBus.fail(e.message ?: "Recreate failed.")
                        }
                    } finally {
                        activeJobId = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }

            ACTION_RERENDER -> {
                startForeground(FOREGROUND_ID, buildNotification("Re-rendering 1:1 video…", 0))
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                val plan = RecreatorBus.state.value.plan
                if (jobId == null || plan == null) {
                    RecreatorBus.fail("No edit plan loaded to re-render.")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
                activeJobId = jobId
                currentJob?.cancel()
                currentJob = scope.launch {
                    try {
                        val res = RecreatorEngine.renderPlan(
                            context = this@RecreatorService,
                            jobId = jobId,
                            plan = plan,
                            onProgress = { pct, stage, log ->
                                RecreatorBus.progress(pct, stage, log)
                                notifications.notify(FOREGROUND_ID, buildNotification(stage, pct.toInt()))
                            },
                        )
                        RecreatorBus.complete(
                            plan = res.plan,
                            outputPath = res.outputPath,
                            verifyGridPath = res.verifyGridPath,
                            durationSec = res.durationSec,
                            refDurationSec = res.refDurationSec,
                        )
                    } catch (_: CancellationException) {
                        RecreatorBus.cancelled()
                    } catch (e: Exception) {
                        if (RecreatorBus.state.value.status != RecreatorBus.Status.CANCELLED) {
                            RecreatorBus.fail(e.message ?: "Re-render failed.")
                        }
                    } finally {
                        activeJobId = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        activeJobId?.let { FfmpegRunner.cancel(it) }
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
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("AnyDown Recreator")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .build()
    }
}
