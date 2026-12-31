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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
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
    internal const val CONNECT_TIMEOUT_MS = 20_000
    internal const val READ_TIMEOUT_MS = 60_000
    private const val MAX_ERROR_BODY_BYTES = 16 * 1024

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

    /**
     * Forgets the account here, and asks Google to end AnyDown's access. False if Google
     * couldn't be told, or didn't agree, and so still allows it.
     */
    suspend fun disconnect(context: Context): Boolean = withContext(Dispatchers.IO) {
        val settings = DrivePrefs.load(context)
        val client = Identity.getAuthorizationClient(context)

        // Not known if it couldn't be read when connecting. Without it there's no asking.
        var email = settings.accountEmail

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
                email = email ?: fetchUserEmail(token)
                client.clearToken(ClearTokenRequest.builder().setToken(token).build()).await()
            }
        }

        // Revoke the OAuth grant so future sign-ins re-prompt cleanly.
        val revoked = email?.let { address ->
            runCatching {
                val revokeRequest = RevokeAccessRequest.builder()
                    .setAccount(Account(address, "com.google"))
                    .setScopes(driveScopes)
                    .build()
                client.revokeAccess(revokeRequest).await()
            }.onFailure { e ->
                Log.w(TAG, "revokeAccess failed (clearing local state anyway)", e)
            }.isSuccess
        } ?: false

        DrivePrefs.clearConnection(context)
        revoked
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
            Log.w(TAG, "couldn't fetch Drive user email: ${e.forLog()}")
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
     * Uploads [file] to [target] using a chunked resumable upload session.
     *
     * [session] is one an earlier attempt left behind, which is carried on with if
     * it's for the same thing. [onSession] gets the one to keep for next time.
     *
     * Reports progress in `0f..100f` via [onProgress]. Throws [DriveException]
     * with [GoogleDrive.ErrorKind.CANCELLED] if [cancel] is called for [jobId].
     */
    suspend fun uploadFile(
        context: Context,
        jobId: String,
        file: File,
        target: DriveTarget,
        session: DriveSession? = null,
        onSession: (DriveSession) -> Unit = {},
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
            val isCancelled = cancelFlag::get
            val safeFolder = GoogleDrive.sanitizeFolderName(target.folderName)
            val mimeType = GoogleDrive.mimeTypeFor(file.name)
            suspend fun send(to: DriveSession, isResuming: Boolean) =
                ResumableUpload(file, mimeType, to.address, isCancelled, onProgress = onProgress).run(isResuming)

            var token = ResumableUpload.patiently(isCancelled) { getSilentToken(context, target.accountEmail) }

            /** With a new token if this one turns out to have expired. */
            suspend fun <T> withToken(block: (String) -> T): T = ResumableUpload.patiently(isCancelled) {
                try {
                    block(token)
                } catch (e: DriveException) {
                    if (e.error.kind != GoogleDrive.ErrorKind.AUTH_REQUIRED) throw e
                    token = refreshSilentToken(context, token, target.accountEmail)
                    block(token)
                }
            }

            suspend fun newSession(): DriveSession {
                fun start(t: String) =
                    startResumableSession(t, file.name, mimeType, totalBytes, ensureFolder(context, t, target.accountEmail, safeFolder))
                val address = withToken { t ->
                    try {
                        start(t)
                    } catch (e: DriveException) {
                        // The folder went in between the check and here.
                        if (e.error.kind != GoogleDrive.ErrorKind.NOT_FOUND) throw e
                        DrivePrefs.clearCachedFolderId(context)
                        start(t)
                    }
                }
                return DriveSession(address, totalBytes, target.accountEmail, safeFolder).also(onSession)
            }

            val fileId = try {
                val earlier = session?.takeIf { it.fits(totalBytes, target.accountEmail, safeFolder) }
                send(earlier ?: newSession(), isResuming = earlier != null)
            } catch (_: ResumableUpload.AddressGone) {
                try {
                    send(newSession(), isResuming = false)
                } catch (e: ResumableUpload.AddressGone) {
                    throw DriveException(
                        GoogleDrive.DriveError(GoogleDrive.ErrorKind.FAILED, "Google Drive ended the upload. Try again.", e.message), e,
                    )
                }
            }

            UploadResult(
                fileId = fileId,
                folderName = safeFolder,
                fileName = file.name,
                bytesUploaded = totalBytes,
                isSafelyStored = isSafelyStored(context, token, target.accountEmail, fileId, totalBytes),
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
        Log.w(TAG, "couldn't check the upload: ${e.forLog()}")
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

    private fun ensureFolder(
        context: Context, accessToken: String, accountEmail: String?, safeFolderName: String,
    ): String {
        // The folder that's remembered is in the account that's connected now.
        val isCurrent = DrivePrefs.load(context).accountEmail == accountEmail
        fun remember(id: String) = id.also { if (isCurrent) DrivePrefs.setCachedFolderId(context, safeFolderName, it) }

        DrivePrefs.getCachedFolderId(context, safeFolderName)?.takeIf { isCurrent }?.let { cached ->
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
            return remember(existingId)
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
        return remember(createdId)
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

    internal fun readBody(connection: HttpURLConnection, error: Boolean): String {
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
