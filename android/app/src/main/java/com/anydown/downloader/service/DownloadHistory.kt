package com.anydown.downloader.service

import android.content.Context
import android.util.Log
import com.anydown.downloader.data.YtDlpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

/** Keeps [DownloadBus] on disk, so the list outlives the app. */
object DownloadHistory {

    private const val TAG = "DownloadHistory"
    private const val PAUSE_MS = 500L

    /** Called once, as the process starts and before anything can be queued. */
    fun attach(context: Context) {
        val file = File(context.noBackupFilesDir, "downloads.json")
        if (file.isFile) {
            runCatching { JobJson.read(file.readText()) { File(it).isFile } }
                .onSuccess(DownloadBus::restore)
                .onFailure { Log.w(TAG, "couldn't read the download list", it) }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            YtDlpSource.pruneUnfinished(DownloadBus::canResume)
            DownloadBus.jobs
                // Progress changes many times a second and isn't kept.
                .map { jobs -> jobs.map { if (it.isActive) it.copy(percent = 0f, etaSeconds = -1, message = null) else it } }
                .distinctUntilChanged()
                .conflate()
                .collect { jobs ->
                    runCatching {
                        val part = File(file.path + ".part")
                        part.writeText(JobJson.write(jobs))
                        check(part.renameTo(file)) { "rename failed" }
                    }.onFailure { Log.w(TAG, "couldn't save the download list", it) }
                    delay(PAUSE_MS)
                }
        }
    }
}
