package com.anydown.downloader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class GoogleDriveTest {

    @Test
    fun `sanitizeFolderName cleans slashes control chars and blanks`() {
        assertEquals("AnyDown", GoogleDrive.sanitizeFolderName(null))
        assertEquals("AnyDown", GoogleDrive.sanitizeFolderName("   "))
        assertEquals("AnyDown", GoogleDrive.sanitizeFolderName("..."))
        assertEquals("Videos 2026", GoogleDrive.sanitizeFolderName("  Videos/2026\\  "))
        assertEquals("My Folder", GoogleDrive.sanitizeFolderName("My\n\tFolder"))
        assertEquals(80, GoogleDrive.sanitizeFolderName("a".repeat(120)).length)
    }

    @Test
    fun `escapeQueryLiteral escapes backslash and single quote`() {
        assertEquals(
            "Bob\\'s \\\\ Videos",
            GoogleDrive.escapeQueryLiteral("Bob's \\ Videos"),
        )
    }

    @Test
    fun `escapeJsonString escapes quotes backslashes and control characters`() {
        assertEquals(
            "a\\\"b\\\\c\\nd\\u0007",
            GoogleDrive.escapeJsonString("a\"b\\c\nd\u0007"),
        )
    }

    @Test
    fun `folderSearchUrl builds valid encoded Drive query`() {
        val url = GoogleDrive.folderSearchUrl("Bob's Clips")
        assertTrue(url.startsWith("${GoogleDrive.FILES_ENDPOINT}?q="))
        val encodedQuery = url.substringAfter("?q=").substringBefore("&")
        val decoded = URLDecoder.decode(encodedQuery, "UTF-8")
        assertEquals(
            "name = 'Bob\\'s Clips' and mimeType = '${GoogleDrive.FOLDER_MIME_TYPE}' and trashed = false",
            decoded,
        )
    }

    @Test
    fun `metadata json builders include escaped fields`() {
        assertEquals(
            """{"name":"My \"Clips\"","mimeType":"application/vnd.google-apps.folder"}""",
            GoogleDrive.buildFolderMetadataJson("My \"Clips\""),
        )
        assertEquals(
            """{"name":"video \"1\".mp4","parents":["folder-123"]}""",
            GoogleDrive.buildFileMetadataJson("video \"1\".mp4", "folder-123"),
        )
        assertEquals(
            """{"name":"video.mp4"}""",
            GoogleDrive.buildFileMetadataJson("video.mp4", null),
        )
    }

    @Test
    fun `mimeTypeFor maps common media extensions`() {
        assertEquals("video/mp4", GoogleDrive.mimeTypeFor("clip.MP4"))
        assertEquals("video/x-matroska", GoogleDrive.mimeTypeFor("clip.mkv"))
        assertEquals("video/webm", GoogleDrive.mimeTypeFor("clip.webm"))
        assertEquals("audio/mp4", GoogleDrive.mimeTypeFor("track.m4a"))
        assertEquals("audio/mpeg", GoogleDrive.mimeTypeFor("track.mp3"))
        assertEquals("audio/ogg", GoogleDrive.mimeTypeFor("track.opus"))
        assertEquals("image/jpeg", GoogleDrive.mimeTypeFor("photo.jpeg"))
        assertEquals("application/octet-stream", GoogleDrive.mimeTypeFor("archive.bin"))
        assertEquals("application/octet-stream", GoogleDrive.mimeTypeFor("noext"))
    }

    @Test
    fun `parseUploadedBytes handles missing malformed and valid Range headers`() {
        assertEquals(0L, GoogleDrive.parseUploadedBytes(null))
        assertEquals(0L, GoogleDrive.parseUploadedBytes(""))
        assertEquals(0L, GoogleDrive.parseUploadedBytes("invalid"))
        assertEquals(1048576L, GoogleDrive.parseUploadedBytes("bytes=0-1048575"))
        assertEquals(43L, GoogleDrive.parseUploadedBytes("BYTES=0-42"))
    }

    @Test
    fun `chunkContentRange and uploadPercent compute accurately`() {
        assertEquals("bytes 0-1048575/2500000", GoogleDrive.chunkContentRange(0L, 1048576, 2500000L))
        assertEquals("bytes 2097152-2499999/2500000", GoogleDrive.chunkContentRange(2097152L, 402848, 2500000L))
        assertEquals(0f, GoogleDrive.uploadPercent(0L, 0L), 0.001f)
        assertEquals(50f, GoogleDrive.uploadPercent(500L, 1000L), 0.001f)
        assertEquals(100f, GoogleDrive.uploadPercent(1200L, 1000L), 0.001f)
    }

    @Test
    fun `json response parsers extract ids and email`() {
        val listJson = """{"files":[{"id":"folder_abc","name":"AnyDown"}]}"""
        assertEquals("folder_abc", GoogleDrive.parseFolderId(listJson))
        assertNull(GoogleDrive.parseFolderId("""{"files":[]}"""))

        val createdJson = """{"id":"file_xyz","name":"demo.mp4"}"""
        assertEquals("file_xyz", GoogleDrive.parseFileId(createdJson))

        val aboutJson = """{"user":{"displayName":"Vikas","emailAddress":"vikas@example.com"}}"""
        assertEquals("vikas@example.com", GoogleDrive.parseUserEmail(aboutJson))
    }

    @Test
    fun `classifyHttpError maps common Drive statuses`() {
        assertEquals(
            GoogleDrive.ErrorKind.AUTH_REQUIRED,
            GoogleDrive.classifyHttpError(401, """{"error":{"message":"Invalid Credentials"}}""").kind,
        )
        assertEquals(
            GoogleDrive.ErrorKind.QUOTA,
            GoogleDrive.classifyHttpError(
                403,
                """{"error":{"message":"The user's Drive storage quota has been exceeded.","errors":[{"reason":"storageQuotaExceeded"}]}}""",
            ).kind,
        )
        assertEquals(
            GoogleDrive.ErrorKind.CONFIG,
            GoogleDrive.classifyHttpError(
                403,
                """{"error":{"message":"Google Drive API has not been used in project 123","errors":[{"reason":"accessNotConfigured"}]}}""",
            ).kind,
        )
        assertEquals(
            GoogleDrive.ErrorKind.NETWORK,
            GoogleDrive.classifyHttpError(503, """{"error":{"message":"Backend Error"}}""").kind,
        )
    }

    @Test
    fun `classifyAuthError maps cancellation config and network errors`() {
        assertEquals(
            GoogleDrive.ErrorKind.CANCELLED,
            GoogleDrive.classifyAuthError(12501, "Sign-in cancelled").kind,
        )
        assertEquals(
            GoogleDrive.ErrorKind.CONFIG,
            GoogleDrive.classifyAuthError(10, "UNREGISTERED_ON_API_CONSOLE").kind,
        )
        assertEquals(
            GoogleDrive.ErrorKind.NETWORK,
            GoogleDrive.classifyAuthError(7, "Network error").kind,
        )
    }

    @Test
    fun `a folder in the bin is not in place`() {
        fun folder(trashed: Boolean) = """{ "id": "f1", "trashed": $trashed }"""
        assertTrue(GoogleDrive.isInPlace(200, folder(trashed = false)))
        assertFalse(GoogleDrive.isInPlace(200, folder(trashed = true)))
        assertFalse(GoogleDrive.isInPlace(404, """{"error":{"code":404}}"""))
        // Nothing said about it isn't good news.
        assertFalse(GoogleDrive.isInPlace(200, """{"id":"f1"}"""))
        assertFalse(GoogleDrive.isInPlace(200, ""))
        assertEquals("https://www.googleapis.com/drive/v3/files/a%2Fb?fields=id,trashed,size", GoogleDrive.fileStateUrl("a/b"))
    }

    @Test
    fun `the copy on the phone may only go once all of it is in Drive`() {
        fun file(size: String, trashed: Boolean = false) = """{"id":"v1","trashed":$trashed,"size":"$size"}"""
        assertTrue(GoogleDrive.isSafelyStored(200, file("1000"), 1000))
        assertFalse(GoogleDrive.isSafelyStored(200, file("999"), 1000))
        assertFalse(GoogleDrive.isSafelyStored(200, file("1000", trashed = true), 1000))
        assertFalse(GoogleDrive.isSafelyStored(200, """{"id":"v1","trashed":false}""", 1000))
        assertFalse(GoogleDrive.isSafelyStored(500, file("1000"), 1000))
    }
}
