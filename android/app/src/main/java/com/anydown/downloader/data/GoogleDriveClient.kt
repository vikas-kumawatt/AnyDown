package com.anydown.downloader.data

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import com.anydown.downloader.domain.GoogleDrive
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Minimal Google Drive REST API v3 client backed by Play Services
 * [com.google.android.gms.auth.api.identity.AuthorizationClient] and
 * [HttpURLConnection].
 *
 * Uses only the non-sensitive `drive.file` scope and streams uploads in 1 MiB
 * resumable chunks so large HD videos never sit in memory and transient mobile
 * network drops resume from Drive's last committed byte offset.
 */
object GoogleDriveClient {

    private const val TAG = "GoogleDriveClient"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_ERROR_BODY_BYTES = 16 * 1024
    private const val MAX_CHUNK_RETRIES = 3

    private val driveScopes = listOf(Scope(GoogleDrive.DRIVE_FILE_SCOPE))
    private val cancellations = ConcurrentHashMap<String, AtomicBoolean>()

    class DriveException(
        val error: GoogleDrive.DriveError,
        cause: Throwable? = null,
    ) : Exception(error.message, cause)

    sealed interface AuthOutcome {
        data class Authorized(val accessToken: String) : AuthOutcome
        data class NeedsConsent(val pendingIntent: PendingIntent) : AuthOutcome
    }

    data class UploadResult(
        val fileId: String,
        val folderName: String,
        val fileName: String,
        val bytesUploaded: Long,
        /** Drive has all of it, and not in the bin. Until then the copy on the phone stays. */
        val isSafelyStored: Boolean,
    )

    // ----------------------------------------------------------------------
    // Authorization (Play Services AuthorizationClient)
    // ----------------------------------------------------------------------

    /**
     * Requests a `drive.file` access token.
     *
     * When called interactively ([accountEmail] = null), Play Services can
     * show the account picker and consent dialog via [AuthOutcome.NeedsConsent].
     * When called from [DownloadService] with a previously saved account email,
     * it returns an access token silently or reports [AuthOutcome.NeedsConsent].
     */
    suspend fun authorize(
        context: Context,
        accountEmail: String? = null,
    ): AuthOutcome = withContext(Dispatchers.IO) {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(driveScopes)
        if (!accountEmail.isNullOrBlank()) {
            builder.setAccount(Account(accountEmail, "com.google"))
        }

        val result = try {
            Identity.getAuthorizationClient(context)
                .authorize(builder.build())
                .await()
        } catch (e: ApiException) {
            throw DriveException(GoogleDrive.classifyAuthError(e.statusCode, e.message), e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw DriveException(GoogleDrive.classifyAuthError(null, e.message), e)
        }

        val pendingIntent = result.pendingIntent
        if (result.hasResolution() && pendingIntent != null) {
            AuthOutcome.NeedsConsent(pendingIntent)
        } else {
            val token = result.accessToken
            if (token.isNullOrBlank()) {
                throw DriveException(
                    GoogleDrive.DriveError(
                        GoogleDrive.ErrorKind.FAILED,
                        "Google didn't return an access token.",
                    )
                )
            }
            AuthOutcome.Authorized(token)
        }
    }

    /** Extracts the [AuthorizationResult] returned by the consent PendingIntent. */
    fun extractAccessToken(context: Context, data: Intent?): String {
        val result = try {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        } catch (e: ApiException) {
            throw DriveException(GoogleDrive.classifyAuthError(e.statusCode, e.message), e)
        } catch (e: Exception) {
            throw DriveException(GoogleDrive.classifyAuthError(null, e.message), e)
        }

        return result.accessToken?.takeIf { it.isNotBlank() }
            ?: throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.FAILED,
                    "Google didn't return an access token.",
                )
            )
    }

    /** Clears the local cached token and best-effort revokes the grant. */
    suspend fun disconnect(context: Context) = withContext(Dispatchers.IO) {
        val settings = DrivePrefs.load(context)
        val client = Identity.getAuthorizationClient(context)

        // Clear any cached token first.
        runCatching {
            val req = AuthorizationRequest.builder()
                .setRequestedScopes(driveScopes)
                .apply {
                    settings.accountEmail?.let { setAccount(Account(it, "com.google")) }
                }
                .build()
            val result = client.authorize(req).await()
            result.accessToken?.takeIf { it.isNotBlank() }?.let { token ->
                client.clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
            }
        }

        // Revoke the OAuth grant so future sign-ins re-prompt cleanly.
        settings.accountEmail?.let { email ->
            runCatching {
                val revokeRequest = RevokeAccessRequest.builder()
                    .setAccount(Account(email, "com.google"))
                    .setScopes(driveScopes)
                    .build()
                client.revokeAccess(revokeRequest).await()
            }.onFailure { e ->
                Log.w(TAG, "revokeAccess failed (clearing local state anyway)", e)
            }
        }

        DrivePrefs.clearConnection(context)
    }

    /** Best-effort lookup of the authorized account's email address. */
    suspend fun fetchUserEmail(accessToken: String): String? = withContext(Dispatchers.IO) {
        try {
            val response = request(
                url = GoogleDrive.ABOUT_USER_ENDPOINT,
                method = "GET",
                accessToken = accessToken,
            )
            if (response.code in 200..299) GoogleDrive.parseUserEmail(response.body) else null
        } catch (e: Exception) {
            Log.w(TAG, "couldn't fetch Drive user email: ${e.message}")
            null
        }
    }

    // ----------------------------------------------------------------------
    // Upload
    // ----------------------------------------------------------------------

    fun cancel(jobId: String) {
        cancellations[jobId]?.set(true)
    }

    /**
     * Uploads [file] into the configured Google Drive folder using a chunked
     * resumable upload session.
     *
     * Reports progress in `0f..100f` via [onProgress]. Throws [DriveException]
     * with [GoogleDrive.ErrorKind.CANCELLED] if [cancel] is called for [jobId].
     */
    suspend fun uploadFile(
        context: Context,
        jobId: String,
        file: File,
        folderName: String,
        onProgress: (Float) -> Unit,
    ): UploadResult = withContext(Dispatchers.IO) {
        if (!file.isFile) {
            throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.NOT_FOUND,
                    "Downloaded file is no longer on the device.",
                    file.absolutePath,
                )
            )
        }
        val totalBytes = file.length()
        if (totalBytes <= 0L) {
            throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.FAILED,
                    "Can't upload an empty file to Google Drive.",
                    file.name,
                )
            )
        }

        val cancelFlag = AtomicBoolean(false)
        cancellations[jobId] = cancelFlag
        try {
            val settings = DrivePrefs.load(context)
            val safeFolder = GoogleDrive.sanitizeFolderName(folderName)
            var token = getSilentToken(context, settings.accountEmail)

            val folderId = try {
                ensureFolder(context, token, safeFolder)
            } catch (e: DriveException) {
                if (e.error.kind != GoogleDrive.ErrorKind.AUTH_REQUIRED) throw e
                token = refreshSilentToken(context, token, settings.accountEmail)
                ensureFolder(context, token, safeFolder)
            }

            checkCancelled(cancelFlag)
            val mimeType = GoogleDrive.mimeTypeFor(file.name)
            val sessionUri = try {
                startResumableSession(token, file.name, mimeType, totalBytes, folderId)
            } catch (e: DriveException) {
                // Cached folder may have been deleted in Drive UI; retry once after refreshing.
                if (e.error.kind == GoogleDrive.ErrorKind.NOT_FOUND) {
                    DrivePrefs.clearCachedFolderId(context)
                    val freshFolderId = ensureFolder(context, token, safeFolder)
                    startResumableSession(token, file.name, mimeType, totalBytes, freshFolderId)
                } else if (e.error.kind == GoogleDrive.ErrorKind.AUTH_REQUIRED) {
                    token = refreshSilentToken(context, token, settings.accountEmail)
                    startResumableSession(token, file.name, mimeType, totalBytes, folderId)
                } else {
                    throw e
                }
            }

            val fileId = streamChunks(
                file = file,
                totalBytes = totalBytes,
                mimeType = mimeType,
                sessionUri = sessionUri,
                cancelFlag = cancelFlag,
                onProgress = onProgress,
            )

            UploadResult(
                fileId = fileId,
                folderName = safeFolder,
                fileName = file.name,
                bytesUploaded = totalBytes,
                isSafelyStored = isSafelyStored(context, token, settings.accountEmail, fileId, totalBytes),
            )
        } finally {
            cancellations.remove(jobId, cancelFlag)
        }
    }

    /** Asks Drive for the file back, in effect. Any doubt counts as a no. */
    private suspend fun isSafelyStored(
        context: Context, accessToken: String, accountEmail: String?, fileId: String, totalBytes: Long,
    ): Boolean = try {
        fun ask(token: String) = request(GoogleDrive.fileStateUrl(fileId), "GET", token)
        var state = ask(accessToken)
        // A long upload can outlast the token it was started with.
        if (state.code == 401) state = ask(refreshSilentToken(context, accessToken, accountEmail))
        GoogleDrive.isSafelyStored(state.code, state.body, totalBytes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "couldn't check the upload: ${e.message}")
        false
    }

    private suspend fun getSilentToken(context: Context, accountEmail: String?): String =
        when (val outcome = authorize(context, accountEmail)) {
            is AuthOutcome.Authorized -> outcome.accessToken
            is AuthOutcome.NeedsConsent -> throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.AUTH_REQUIRED,
                    "Reconnect Google Drive to upload.",
                )
            )
        }

    private suspend fun refreshSilentToken(
        context: Context,
        staleToken: String,
        accountEmail: String?,
    ): String {
        runCatching {
            Identity.getAuthorizationClient(context)
                .clearToken(ClearTokenRequest.builder().setToken(staleToken).build())
                .await()
        }
        return getSilentToken(context, accountEmail)
    }

    private fun ensureFolder(context: Context, accessToken: String, safeFolderName: String): String {
        DrivePrefs.getCachedFolderId(context, safeFolderName)?.let { cached ->
            val state = request(GoogleDrive.fileStateUrl(cached), "GET", accessToken)
            if (GoogleDrive.isInPlace(state.code, state.body)) return cached
            if (state.code !in 200..299 && state.code != 404) {
                throw DriveException(GoogleDrive.classifyHttpError(state.code, state.body))
            }
            // Deleted, or in the bin, where uploads would follow it.
            DrivePrefs.clearCachedFolderId(context)
        }

        val searchResp = request(
            url = GoogleDrive.folderSearchUrl(safeFolderName),
            method = "GET",
            accessToken = accessToken,
        )
        if (searchResp.code !in 200..299) {
            throw DriveException(GoogleDrive.classifyHttpError(searchResp.code, searchResp.body))
        }
        GoogleDrive.parseFolderId(searchResp.body)?.let { existingId ->
            DrivePrefs.setCachedFolderId(context, safeFolderName, existingId)
            return existingId
        }

        val createResp = request(
            url = "${GoogleDrive.FILES_ENDPOINT}?fields=id,name",
            method = "POST",
            accessToken = accessToken,
            jsonBody = GoogleDrive.buildFolderMetadataJson(safeFolderName),
        )
        if (createResp.code !in 200..299) {
            throw DriveException(GoogleDrive.classifyHttpError(createResp.code, createResp.body))
        }
        val createdId = GoogleDrive.parseFileId(createResp.body)
            ?: throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.FAILED,
                    "Google Drive didn't return a folder ID.",
                    createResp.body,
                )
            )
        DrivePrefs.setCachedFolderId(context, safeFolderName, createdId)
        return createdId
    }

    private fun startResumableSession(
        accessToken: String,
        fileName: String,
        mimeType: String,
        totalBytes: Long,
        folderId: String,
    ): String {
        val bodyBytes = GoogleDrive.buildFileMetadataJson(fileName, folderId)
            .toByteArray(Charsets.UTF_8)
        val connection = (URL(GoogleDrive.RESUMABLE_UPLOAD_ENDPOINT).openConnection()
            as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setFixedLengthStreamingMode(bodyBytes.size)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Upload-Content-Type", mimeType)
            setRequestProperty("X-Upload-Content-Length", totalBytes.toString())
        }
        return try {
            connection.outputStream.use { it.write(bodyBytes) }
            val code = connection.responseCode
            if (code !in 200..299) {
                throw DriveException(
                    GoogleDrive.classifyHttpError(code, readBody(connection, error = true))
                )
            }
            connection.getHeaderField("Location")?.takeIf { it.isNotBlank() }
                ?: throw DriveException(
                    GoogleDrive.DriveError(
                        GoogleDrive.ErrorKind.FAILED,
                        "Google Drive didn't return an upload session URL.",
                    )
                )
        } catch (e: DriveException) {
            throw e
        } catch (e: IOException) {
            throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.NETWORK,
                    "Couldn't start Google Drive upload. Check your connection.",
                    e.message,
                ),
                e,
            )
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun streamChunks(
        file: File,
        totalBytes: Long,
        mimeType: String,
        sessionUri: String,
        cancelFlag: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): String {
        val buffer = ByteArray(GoogleDrive.CHUNK_SIZE_BYTES)
        var offset = 0L
        var consecutiveErrors = 0

        RandomAccessFile(file, "r").use { raf ->
            while (offset < totalBytes) {
                checkCancelled(cancelFlag)
                raf.seek(offset)
                val chunkLength = readFullChunk(raf, buffer)
                if (chunkLength <= 0) break

                val contentRange = GoogleDrive.chunkContentRange(offset, chunkLength, totalBytes)
                val chunkOutcome = try {
                    putChunk(sessionUri, mimeType, contentRange, buffer, chunkLength)
                } catch (e: IOException) {
                    if (consecutiveErrors >= MAX_CHUNK_RETRIES) {
                        throw DriveException(
                            GoogleDrive.DriveError(
                                GoogleDrive.ErrorKind.NETWORK,
                                "Upload interrupted. Check your connection and retry.",
                                e.message,
                            ),
                            e,
                        )
                    }
                    consecutiveErrors++
                    delay(1_000L * consecutiveErrors)
                    when (val status = queryUploadStatus(sessionUri, totalBytes)) {
                        is StatusOutcome.Complete -> {
                            onProgress(100f)
                            return status.fileId
                        }
                        is StatusOutcome.Incomplete -> {
                            offset = status.nextOffset
                            onProgress(GoogleDrive.uploadPercent(offset, totalBytes))
                            continue
                        }
                    }
                }

                when (chunkOutcome) {
                    is ChunkOutcome.Complete -> {
                        onProgress(100f)
                        return chunkOutcome.fileId
                    }

                    is ChunkOutcome.Incomplete -> {
                        if (chunkOutcome.nextOffset <= offset) {
                            throw DriveException(
                                GoogleDrive.DriveError(
                                    GoogleDrive.ErrorKind.FAILED,
                                    "Google Drive didn't advance the upload. Try again.",
                                )
                            )
                        }
                        consecutiveErrors = 0
                        offset = chunkOutcome.nextOffset
                        onProgress(GoogleDrive.uploadPercent(offset, totalBytes))
                    }

                    is ChunkOutcome.RetryableError -> {
                        if (consecutiveErrors >= MAX_CHUNK_RETRIES) {
                            throw DriveException(chunkOutcome.error)
                        }
                        consecutiveErrors++
                        delay(1_000L * consecutiveErrors)
                        when (val status = queryUploadStatus(sessionUri, totalBytes)) {
                            is StatusOutcome.Complete -> {
                                onProgress(100f)
                                return status.fileId
                            }
                            is StatusOutcome.Incomplete -> {
                                offset = status.nextOffset
                                onProgress(GoogleDrive.uploadPercent(offset, totalBytes))
                            }
                        }
                    }
                }
            }
        }

        // If the loop exited without seeing 200/201, ask Drive once whether it committed.
        return when (val status = queryUploadStatus(sessionUri, totalBytes)) {
            is StatusOutcome.Complete -> {
                onProgress(100f)
                status.fileId
            }

            is StatusOutcome.Incomplete -> throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.FAILED,
                    "Google Drive upload stopped early (${status.nextOffset}/$totalBytes bytes).",
                )
            )
        }
    }

    private sealed interface ChunkOutcome {
        data class Complete(val fileId: String) : ChunkOutcome
        data class Incomplete(val nextOffset: Long) : ChunkOutcome
        data class RetryableError(val error: GoogleDrive.DriveError) : ChunkOutcome
    }

    private sealed interface StatusOutcome {
        data class Complete(val fileId: String) : StatusOutcome
        data class Incomplete(val nextOffset: Long) : StatusOutcome
    }

    private fun putChunk(
        sessionUri: String,
        mimeType: String,
        contentRange: String,
        buffer: ByteArray,
        chunkLength: Int,
    ): ChunkOutcome {
        val connection = (URL(sessionUri).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setFixedLengthStreamingMode(chunkLength)
            setRequestProperty("Content-Type", mimeType)
            setRequestProperty("Content-Range", contentRange)
        }
        return try {
            connection.outputStream.use { it.write(buffer, 0, chunkLength) }
            val code = connection.responseCode
            when {
                code in 200..299 -> {
                    val body = readBody(connection, error = false)
                    val fileId = GoogleDrive.parseFileId(body)
                        ?: throw DriveException(
                            GoogleDrive.DriveError(
                                GoogleDrive.ErrorKind.FAILED,
                                "Upload finished, but Google Drive didn't confirm a file ID.",
                                body,
                            )
                        )
                    ChunkOutcome.Complete(fileId)
                }

                code == 308 -> {
                    val nextOffset = GoogleDrive.parseUploadedBytes(
                        connection.getHeaderField("Range")
                    )
                    ChunkOutcome.Incomplete(nextOffset)
                }

                code == 429 || code in 500..599 -> {
                    ChunkOutcome.RetryableError(
                        GoogleDrive.classifyHttpError(code, readBody(connection, error = true))
                    )
                }

                else -> {
                    throw DriveException(
                        GoogleDrive.classifyHttpError(code, readBody(connection, error = true))
                    )
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun queryUploadStatus(sessionUri: String, totalBytes: Long): StatusOutcome {
        val connection = (URL(sessionUri).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setFixedLengthStreamingMode(0)
            setRequestProperty("Content-Range", "bytes */$totalBytes")
        }
        return try {
            connection.outputStream.use { /* empty body */ }
            val code = connection.responseCode
            when {
                code in 200..299 -> {
                    val body = readBody(connection, error = false)
                    val fileId = GoogleDrive.parseFileId(body)
                        ?: throw DriveException(
                            GoogleDrive.DriveError(
                                GoogleDrive.ErrorKind.FAILED,
                                "Upload finished, but Google Drive didn't confirm a file ID.",
                                body,
                            )
                        )
                    StatusOutcome.Complete(fileId)
                }

                code == 308 -> {
                    StatusOutcome.Incomplete(
                        GoogleDrive.parseUploadedBytes(connection.getHeaderField("Range"))
                    )
                }

                else -> throw DriveException(
                    GoogleDrive.classifyHttpError(code, readBody(connection, error = true))
                )
            }
        } catch (e: DriveException) {
            throw e
        } catch (e: IOException) {
            throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.NETWORK,
                    "Lost connection to Google Drive while resuming upload.",
                    e.message,
                ),
                e,
            )
        } finally {
            connection.disconnect()
        }
    }

    private data class HttpResponse(val code: Int, val body: String)

    private fun request(
        url: String,
        method: String,
        accessToken: String,
        jsonBody: String? = null,
    ): HttpResponse {
        val bodyBytes = jsonBody?.toByteArray(Charsets.UTF_8)
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
            if (bodyBytes != null) {
                doOutput = true
                setFixedLengthStreamingMode(bodyBytes.size)
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        return try {
            if (bodyBytes != null) {
                connection.outputStream.use { it.write(bodyBytes) }
            }
            val code = connection.responseCode
            val body = readBody(connection, error = code !in 200..299)
            HttpResponse(code, body)
        } catch (e: IOException) {
            throw DriveException(
                GoogleDrive.DriveError(
                    GoogleDrive.ErrorKind.NETWORK,
                    "Couldn't reach Google Drive. Check your connection.",
                    e.message,
                ),
                e,
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun readBody(connection: HttpURLConnection, error: Boolean): String {
        val stream = try {
            if (error) connection.errorStream else connection.inputStream
        } catch (_: Exception) {
            null
        } ?: return ""
        return stream.use { readLimited(it) }.toString(Charsets.UTF_8)
    }

    /** Like readUpTo in Http.kt: `readNBytes` needs API 33, minSdk here is 24. */
    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(4 * 1024)
        var total = 0
        while (total < MAX_ERROR_BODY_BYTES) {
            val read = input.read(chunk, 0, minOf(chunk.size, MAX_ERROR_BODY_BYTES - total))
            if (read <= 0) break
            out.write(chunk, 0, read)
            total += read
        }
        return out.toByteArray()
    }

    /** Fills [buffer] completely unless EOF is hit, keeping intermediate chunks 256 KiB-aligned. */
    private fun readFullChunk(raf: RandomAccessFile, buffer: ByteArray): Int {
        var filled = 0
        while (filled < buffer.size) {
            val read = raf.read(buffer, filled, buffer.size - filled)
            if (read <= 0) break
            filled += read
        }
        return filled
    }

    private fun checkCancelled(cancelFlag: AtomicBoolean) {
        if (cancelFlag.get()) {
            throw DriveException(
                GoogleDrive.DriveError(GoogleDrive.ErrorKind.CANCELLED, "Cancelled")
            )
        }
    }

    /** Minimal Task -> suspend bridge so we don't need kotlinx-coroutines-play-services. */
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }
}
