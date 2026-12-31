package com.anydown.downloader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anydown.downloader.domain.recreator.RecreatorFilterBuilder
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

/**
 * Single frames of a shot: the meme's, and ours as it will be rendered.
 *
 * Ours goes through the same filters as the render, so what it shows is what
 * comes out.
 */
object ShotPreviews {

    /** One ffmpeg at a time. A long list would otherwise start one per row. */
    private val lock = Mutex()
    private const val MAX_FILES = 200
    private const val JOB = "preview"

    /** A frame takes a second or two. */
    private const val MAX_WAIT_MS = 30_000L

    suspend fun reference(context: Context, plan: EditPlan, shot: ShotPlan, offsetSec: Double): Bitmap? {
        val at = (shot.refStartSec + offsetSec).coerceIn(0.0, (plan.refDurationSec - 0.1).coerceAtLeast(0.0))
        return frame(context) { out -> RecreatorFilterBuilder.buildRefPreviewArgs(plan.refPath, at, out) }
    }

    suspend fun result(context: Context, plan: EditPlan, shot: ShotPlan, offsetSec: Double): Bitmap? {
        if (shot.isBlank) return null
        val source = plan.sources.firstOrNull { it.id == shot.sourceId } ?: return null
        return frame(context) { out ->
            RecreatorFilterBuilder.buildPreviewArgs(source, shot, plan.render, offsetSec, out)
        }
    }

    private suspend fun frame(context: Context, args: (out: String) -> List<String>): Bitmap? =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "previews").apply { mkdirs() }
            val key = RecreatorFilterBuilder.fingerprint(listOf(args("")))
            val file = File(dir, "$key.png")
            if (!file.isFile) lock.withLock {
                if (file.isFile) return@withLock
                val part = File(dir, "$key.part.png")
                try {
                    withTimeout(MAX_WAIT_MS) {
                        stoppable({ FfmpegRunner.cancel(JOB) }) {
                            runBlocking { FfmpegRunner.runFfmpeg(context, JOB, args(part.absolutePath)) }
                        }
                    }
                    part.renameTo(file)
                } catch (_: TimeoutCancellationException) {
                    // The rest are waiting for this one.
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // No picture there, which the editor says in place of one.
                } finally {
                    part.delete()
                }
                dir.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
            }
            if (file.isFile) BitmapFactory.decodeFile(file.absolutePath) else null
        }
}
