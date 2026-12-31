package com.anydown.downloader.data

import com.anydown.downloader.data.GoogleDriveClient.DriveException
import com.anydown.downloader.domain.GoogleDrive
import com.anydown.downloader.domain.GoogleDrive.DriveError
import com.anydown.downloader.domain.GoogleDrive.ErrorKind
import kotlinx.coroutines.delay
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sends a file to an upload address Drive gave out, in chunks.
 *
 * A phone changes from Wi-Fi to mobile, or goes through a tunnel. After any
 * failure Drive is asked what it has, and the upload goes on from there. It only
 * gives up once nothing has got through for the whole of [WAITS_MS].
 */
internal class ResumableUpload(
    private val file: File,
    private val mimeType: String,
    private val address: String,
    private val isCancelled: () -> Boolean,
    private val waitsMs: List<Long> = WAITS_MS,
    private val onProgress: (Float) -> Unit,
) {
    /** Drive has forgotten the address. It does after a week, and sometimes sooner. */
    class AddressGone : IOException("the upload address no longer works")

    private sealed interface Answer {
        data class Stored(val fileId: String) : Answer
        data class Wants(val offset: Long) : Answer
    }

    private val totalBytes = file.length()

    /** Returns the file's id. [isResuming] when some of it may be there already. */
    suspend fun run(isResuming: Boolean): String = RandomAccessFile(file, "r").use { input ->
        val buffer = ByteArray(GoogleDrive.CHUNK_SIZE_BYTES)
        var offset = 0L
        var furthest = 0L
        var failures = 0
        var isUnsure = isResuming
        while (true) {
            if (isCancelled()) throw cancelled()
            try {
                // With everything sent and still no file, all that's left is to ask.
                val answer = if (isUnsure || offset >= totalBytes) ask() else send(input, buffer, offset)
                when (answer) {
                    is Answer.Stored -> {
                        onProgress(100f)
                        return@use answer.fileId
                    }
                    is Answer.Wants -> {
                        val isStuck = !isUnsure && answer.offset <= offset
                        offset = answer.offset
                        isUnsure = false
                        if (offset > furthest) {
                            furthest = offset
                            failures = 0
                        } else if (isStuck || offset >= totalBytes) {
                            throw IOException("nothing was added at $offset of $totalBytes bytes")
                        }
                        onProgress(GoogleDrive.uploadPercent(offset, totalBytes))
                    }
                }
            } catch (e: AddressGone) {
                throw e
            } catch (e: IOException) {
                if (failures >= waitsMs.size) throw DriveException(
                    DriveError(ErrorKind.NETWORK, "Upload interrupted. Check your connection and retry.", e.message), e,
                )
                pause(waitsMs[failures++], isCancelled)
                isUnsure = true
            }
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    private fun send(input: RandomAccessFile, buffer: ByteArray, offset: Long): Answer {
        val length = minOf(buffer.size.toLong(), totalBytes - offset).toInt()
        input.seek(offset)
        try {
            input.readFully(buffer, 0, length)
        } catch (e: IOException) {
            throw DriveException(DriveError(ErrorKind.FAILED, "The downloaded file can't be read any more.", e.message), e)
        }
        return put(GoogleDrive.chunkContentRange(offset, length, totalBytes), buffer, length)
    }

    private fun ask(): Answer = put("bytes */$totalBytes", ByteArray(0), 0)

    private fun put(contentRange: String, bytes: ByteArray, length: Int): Answer {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = GoogleDriveClient.CONNECT_TIMEOUT_MS
            readTimeout = GoogleDriveClient.READ_TIMEOUT_MS
            setFixedLengthStreamingMode(length)
            setRequestProperty("Content-Type", mimeType)
            setRequestProperty("Content-Range", contentRange)
        }
        try {
            connection.outputStream.use { it.write(bytes, 0, length) }
            val code = connection.responseCode
            return when {
                code in 200..299 -> {
                    val body = GoogleDriveClient.readBody(connection, error = false)
                    // The rest of a reply that broke off can be had by asking again.
                    Answer.Stored(GoogleDrive.parseFileId(body) ?: throw IOException("no file id in the reply"))
                }
                code == 308 -> Answer.Wants(GoogleDrive.parseUploadedBytes(connection.getHeaderField("Range")))
                code == 404 || code == 410 -> throw AddressGone()
                code == 408 || code == 429 || code in 500..599 -> throw IOException("HTTP $code")
                else -> throw DriveException(
                    GoogleDrive.classifyHttpError(code, GoogleDriveClient.readBody(connection, error = true)),
                )
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** About a minute and a half in all. */
        val WAITS_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 30_000L)

        fun cancelled() = DriveException(DriveError(ErrorKind.CANCELLED, "Drive upload cancelled."))

        private suspend fun pause(ms: Long, isCancelled: () -> Boolean) {
            var left = ms
            while (left > 0) {
                if (isCancelled()) throw cancelled()
                val step = minOf(left, 250L)
                delay(step)
                left -= step
            }
        }

        /** Tries [block] again, as above, while it's only the connection that fails. */
        suspend fun <T> patiently(
            isCancelled: () -> Boolean,
            waitsMs: List<Long> = WAITS_MS,
            block: suspend () -> T,
        ): T {
            for (wait in waitsMs) {
                if (isCancelled()) throw cancelled()
                try {
                    return block()
                } catch (e: DriveException) {
                    if (e.error.kind != ErrorKind.NETWORK) throw e
                    pause(wait, isCancelled)
                }
            }
            return block()
        }
    }
}
