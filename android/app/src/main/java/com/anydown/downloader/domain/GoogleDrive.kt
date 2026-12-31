package com.anydown.downloader.domain

import java.net.URLEncoder
import java.util.Locale

/**
 * Pure-Kotlin helpers for the Google Drive REST API v3.
 *
 * Kept free of Android and Play Services imports so every query string,
 * metadata payload, MIME mapping, `Range` header parser, and error mapping can
 * be unit tested directly on the JVM (matching `FormatPlanner`, `Platforms`,
 * `Errors`, and `JsonLite`).
 */
object GoogleDrive {

    /**
     * Non-sensitive scope: only lets AnyDown access folders and files that
     * AnyDown itself created — never the rest of the user's Drive.
     */
    const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"

    const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
    const val DEFAULT_FOLDER_NAME = "AnyDown"

    const val FILES_ENDPOINT = "https://www.googleapis.com/drive/v3/files"
    const val RESUMABLE_UPLOAD_ENDPOINT =
        "https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,name"
    const val ABOUT_USER_ENDPOINT =
        "https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)"

    /**
     * Drive resumable uploads require intermediate chunks to be an exact
     * multiple of 256 KiB. 1 MiB keeps memory light while updating progress
     * smoothly on mobile connections.
     */
    const val CHUNK_SIZE_BYTES = 4 * 256 * 1024

    enum class ErrorKind {
        AUTH_REQUIRED,
        CONFIG,
        QUOTA,
        NETWORK,
        NOT_FOUND,
        CANCELLED,
        FAILED,
    }

    data class DriveError(
        val kind: ErrorKind,
        val message: String,
        val detail: String? = null,
    )

    /** Normalises a user-supplied folder name into a safe single Drive folder name. */
    fun sanitizeFolderName(raw: String?): String {
        val cleaned = raw
            .orEmpty()
            .replace(Regex("[/\\\\\\p{Cntrl}]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('.')
        return cleaned.ifBlank { DEFAULT_FOLDER_NAME }.take(80)
    }

    /** Escapes a literal for Drive's `q` query syntax (`\` and `'`). */
    fun escapeQueryLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    /** Encodes a string value for JSON output without pulling in a JSON library. */
    fun escapeJsonString(value: String): String = buildString(value.length + 8) {
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> {
                    if (c.code < 0x20) {
                        append("\\u%04x".format(Locale.US, c.code))
                    } else {
                        append(c)
                    }
                }
            }
        }
    }

    /** Search URL for an existing non-trashed folder created by this app. */
    fun folderSearchUrl(folderName: String): String {
        val safe = escapeQueryLiteral(sanitizeFolderName(folderName))
        val query = "name = '$safe' and mimeType = '$FOLDER_MIME_TYPE' and trashed = false"
        val encoded = URLEncoder.encode(query, "UTF-8")
        return "$FILES_ENDPOINT?q=$encoded&pageSize=1&spaces=drive&fields=files(id,name)"
    }

    /** Address to ask how one of the app's own files or folders is doing. */
    fun fileStateUrl(fileId: String): String =
        "$FILES_ENDPOINT/${URLEncoder.encode(fileId, "UTF-8")}?fields=id,trashed,size"

    /**
     * Whether something is there and not in the bin, going by the answer from
     * [fileStateUrl]. Drive accepts uploads to a folder in the bin without a word, and
     * empties the bin after 30 days. Things inside a binned folder count as binned too.
     */
    fun isInPlace(code: Int, body: String): Boolean =
        code in 200..299 && parseFileId(body) != null && NOT_TRASHED.containsMatchIn(body)

    /** Whether all of an upload is there, so that the copy on the phone can go. */
    fun isSafelyStored(code: Int, body: String, expectedBytes: Long): Boolean =
        isInPlace(code, body) && JsonLite.string(body, "size")?.toLongOrNull() == expectedBytes

    private val NOT_TRASHED = Regex("\"trashed\"\\s*:\\s*false")

    /** JSON body for creating a Drive folder. */
    fun buildFolderMetadataJson(folderName: String): String {
        val safe = escapeJsonString(sanitizeFolderName(folderName))
        return """{"name":"$safe","mimeType":"$FOLDER_MIME_TYPE"}"""
    }

    /** JSON body for initiating a resumable file upload. */
    fun buildFileMetadataJson(fileName: String, folderId: String?): String {
        val safeName = escapeJsonString(fileName)
        return if (folderId.isNullOrBlank()) {
            """{"name":"$safeName"}"""
        } else {
            val safeFolder = escapeJsonString(folderId)
            """{"name":"$safeName","parents":["$safeFolder"]}"""
        }
    }

    /**
     * Maps common downloaded media extensions to MIME types so Drive previews
     * videos, audio, and images properly.
     */
    fun mimeTypeFor(fileName: String): String =
        when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "opus", "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "application/octet-stream"
        }

    /**
     * Parses the `Range` header from a Drive HTTP `308 Resume Incomplete`
     * response into the next byte offset to upload.
     *
     * Example: `"bytes=0-1048575"` -> `1048576L`.
     * Returns `0L` when the header is missing or malformed (Drive sends no
     * `Range` header when zero bytes have been committed yet).
     */
    fun parseUploadedBytes(rangeHeader: String?): Long {
        if (rangeHeader.isNullOrBlank()) return 0L
        val match = Regex("bytes\\s*=\\s*\\d+\\s*-\\s*(\\d+)", RegexOption.IGNORE_CASE)
            .find(rangeHeader.trim())
            ?: return 0L
        val lastByte = match.groupValues[1].toLongOrNull() ?: return 0L
        return if (lastByte >= 0L) lastByte + 1L else 0L
    }

    /** Pulls the first folder id from a `files.list` response. */
    fun parseFolderId(json: String): String? =
        JsonLite.objectsIn(json, "files").firstOrNull()?.let { JsonLite.string(it, "id") }
            ?.takeIf { it.isNotBlank() }

    /** Pulls the file or folder `id` from a `files.create` / upload completion response. */
    fun parseFileId(json: String): String? =
        JsonLite.string(json, "id")?.takeIf { it.isNotBlank() }

    /** Pulls the signed-in Google account email from `about?fields=user(...)`. */
    fun parseUserEmail(json: String): String? =
        JsonLite.string(json, "emailAddress")?.takeIf { it.isNotBlank() }

    /** Formats a `Content-Range` header for a resumable chunk PUT. */
    fun chunkContentRange(startByte: Long, chunkLength: Int, totalBytes: Long): String {
        val endByte = startByte + chunkLength - 1L
        return "bytes $startByte-$endByte/$totalBytes"
    }

    /** Computes upload percentage in `0f..100f`. */
    fun uploadPercent(uploadedBytes: Long, totalBytes: Long): Float {
        if (totalBytes <= 0L) return 0f
        return ((uploadedBytes.toDouble() / totalBytes.toDouble()) * 100.0)
            .toFloat()
            .coerceIn(0f, 100f)
    }

    /** Maps a Drive HTTP error response into a short user-facing message. */
    fun classifyHttpError(code: Int, body: String?): DriveError {
        val apiMessage = body?.let { JsonLite.string(it, "message") }
        val apiReason = body?.let { JsonLite.string(it, "reason") }
        val detail = listOfNotNull(
            "HTTP $code",
            apiReason?.let { "reason: $it" },
            apiMessage ?: body?.take(400)?.takeIf { it.isNotBlank() },
        ).joinToString(" · ")

        return when {
            code == 401 -> DriveError(
                ErrorKind.AUTH_REQUIRED,
                "Google Drive access expired. Reconnect in Google Drive settings.",
                detail,
            )

            code == 403 && (
                apiReason.equals("storageQuotaExceeded", ignoreCase = true) ||
                    apiMessage?.contains("storage quota", ignoreCase = true) == true
                ) -> DriveError(
                ErrorKind.QUOTA,
                "Your Google Drive is full. Free up space and retry.",
                detail,
            )

            code == 403 && (
                apiReason.equals("accessNotConfigured", ignoreCase = true) ||
                    apiMessage?.contains("has not been used in project", ignoreCase = true) == true ||
                    apiMessage?.contains("is disabled", ignoreCase = true) == true
                ) -> DriveError(
                ErrorKind.CONFIG,
                "Google Drive API isn't enabled in your Google Cloud project yet.",
                detail,
            )

            code == 403 && (
                apiReason.equals("userRateLimitExceeded", ignoreCase = true) ||
                    apiReason.equals("rateLimitExceeded", ignoreCase = true)
                ) -> DriveError(
                ErrorKind.QUOTA,
                "Google Drive rate limit hit. Wait a moment and retry.",
                detail,
            )

            code == 403 -> DriveError(
                ErrorKind.AUTH_REQUIRED,
                "Google Drive denied access. Check your OAuth consent settings and reconnect.",
                detail,
            )

            code == 404 -> DriveError(
                ErrorKind.NOT_FOUND,
                "Google Drive upload target wasn't found. Try uploading again.",
                detail,
            )

            code == 429 -> DriveError(
                ErrorKind.QUOTA,
                "Google Drive is throttling requests. Wait a moment and retry.",
                detail,
            )

            code in 500..599 -> DriveError(
                ErrorKind.NETWORK,
                "Google Drive is temporarily unavailable ($code). Retry in a moment.",
                detail,
            )

            else -> DriveError(
                ErrorKind.FAILED,
                "Google Drive upload failed (HTTP $code).",
                detail,
            )
        }
    }

    /** Maps Play Services `ApiException` status codes into actionable setup hints. */
    fun classifyAuthError(statusCode: Int?, rawMessage: String?): DriveError {
        val text = rawMessage.orEmpty()
        val detail = listOfNotNull(
            statusCode?.let { "statusCode=$it" },
            text.takeIf { it.isNotBlank() },
        ).joinToString(" · ").ifBlank { null }

        return when {
            statusCode == 12501 || statusCode == 16 ||
                text.contains("cancelled", ignoreCase = true) ||
                text.contains("canceled", ignoreCase = true) -> DriveError(
                ErrorKind.CANCELLED,
                "Google Drive sign-in cancelled.",
                detail,
            )

            statusCode == 10 ||
                text.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) ||
                text.contains("DEVELOPER_ERROR", ignoreCase = true) -> DriveError(
                ErrorKind.CONFIG,
                "OAuth client isn't registered for this APK. Add package com.anydown.downloader " +
                    "and its SHA-1 fingerprint in Google Cloud Console (see android/README.md).",
                detail,
            )

            statusCode == 7 || text.contains("network", ignoreCase = true) -> DriveError(
                ErrorKind.NETWORK,
                "Network error while contacting Google. Check your connection and try again.",
                detail,
            )

            else -> DriveError(
                ErrorKind.FAILED,
                "Couldn't connect Google Drive.",
                detail,
            )
        }
    }
}
