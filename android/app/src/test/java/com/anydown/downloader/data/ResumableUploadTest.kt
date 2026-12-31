package com.anydown.downloader.data

import com.anydown.downloader.domain.GoogleDrive
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** Against a stand-in for Drive that keeps what it's sent and fails when told to. */
class ResumableUploadTest {

    @get:Rule val folder = TemporaryFolder()

    private val content = ByteArray(GoogleDrive.CHUNK_SIZE_BYTES * 3 + 123) { (it / 7).toByte() }
    private val stored = ByteArrayOutputStream()
    private val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Asked before each request; true drops the connection. [keeps] bytes of it arrive all the same. */
    private var drops: (n: Int) -> Boolean = { false }
    private var keeps = 0
    private var status: (n: Int) -> Int? = { null }

    private val server = TinyServer(::answer)

    @After
    fun stop() {
        server.close()
        assertNull(server.failure)
    }

    private fun answer(request: TinyServer.Request): TinyServer.Reply? {
        val range = request.headers.getValue("content-range")
        val n = requests.size
        requests += range
        if (!range.startsWith("bytes */")) {
            assertEquals(stored.size().toLong(), range.removePrefix("bytes ").substringBefore('-').toLong())
        }
        status(n)?.let { return TinyServer.Reply(it) }
        if (drops(n)) {
            stored.write(request.body, 0, minOf(keeps, request.body.size))
            return null
        }
        stored.write(request.body)
        if (stored.size() == content.size) return TinyServer.Reply(200, body = """{"id":"file-1"}""".toByteArray())
        val has = if (stored.size() > 0) mapOf("Range" to "bytes=0-${stored.size() - 1}") else emptyMap()
        return TinyServer.Reply(308, has)
    }

    private fun upload(
        isResuming: Boolean = false,
        waits: List<Long> = listOf(1, 1, 1, 1),
        isCancelled: () -> Boolean = { false },
    ) = runBlocking {
        val file = folder.newFile().apply { writeBytes(content) }
        ResumableUpload(file, "video/mp4", server.address + "/u", isCancelled, waits) {}.run(isResuming)
    }

    private fun failure(block: () -> Unit) =
        assertThrows(GoogleDriveClient.DriveException::class.java) { block() }.error.kind

    @Test
    fun `sends the whole file`() {
        assertEquals("file-1", upload())
        assertArrayEquals(content, stored.toByteArray())
    }

    @Test
    fun `carries on after several failures in a row, asking first`() {
        // The chunk, and the first two times it asks how far it got.
        drops = { it in 1..3 }
        keeps = 300_000
        assertEquals("file-1", upload())
        assertArrayEquals(content, stored.toByteArray())
        assertEquals(List(3) { "bytes */${content.size}" }, requests.subList(2, 5))
    }

    @Test
    fun `failures far apart don't add up`() {
        // Every other request fails: more in all than it puts up with in a row.
        drops = { it % 2 == 0 }
        keeps = 400_000
        assertEquals("file-1", upload(waits = listOf(1, 1)))
        assertArrayEquals(content, stored.toByteArray())
    }

    @Test
    fun `a finished upload whose reply was lost isn't sent again`() {
        drops = { it == 3 }
        keeps = Int.MAX_VALUE
        assertEquals("file-1", upload())
        assertEquals(5, requests.size)
    }

    @Test
    fun `carries on with an earlier attempt`() {
        stored.write(content, 0, 1_000_000)
        assertEquals("file-1", upload(isResuming = true))
        assertArrayEquals(content, stored.toByteArray())
        assertEquals("bytes */${content.size}", requests.first())
    }

    @Test
    fun `gives up in the end`() {
        drops = { it > 0 }
        assertEquals(GoogleDrive.ErrorKind.NETWORK, failure { upload() })
        assertEquals(1 + 5, requests.size)
    }

    @Test
    fun `a busy Drive is worth waiting for, and a full one isn't`() {
        status = { n -> 503.takeIf { n == 1 } }
        assertEquals("file-1", upload())
        requests.clear()
        stored.reset()
        status = { 403 }
        failure { upload() }
        assertEquals(1, requests.size)
    }

    @Test
    fun `an address that's gone is reported as such`() {
        status = { 404 }
        assertThrows(ResumableUpload.AddressGone::class.java) { upload(isResuming = true) }
    }

    @Test
    fun `stop is noticed while waiting to try again`() {
        val stopped = AtomicBoolean()
        drops = { stopped.set(true); true }
        val began = System.nanoTime()
        assertEquals(GoogleDrive.ErrorKind.CANCELLED, failure { upload(waits = listOf(60_000), isCancelled = stopped::get) })
        assertTrue(System.nanoTime() - began < 10_000_000_000)
    }

    @Test
    fun `setting up waits for the connection too, but not for anything else`() = runBlocking {
        var tries = 0
        fun fail(kind: GoogleDrive.ErrorKind): Nothing =
            throw GoogleDriveClient.DriveException(GoogleDrive.DriveError(kind, ""))
        assertEquals("ok", ResumableUpload.patiently({ false }, listOf(1, 1)) {
            if (tries++ < 2) fail(GoogleDrive.ErrorKind.NETWORK) else "ok"
        })
        tries = 0
        assertEquals(GoogleDrive.ErrorKind.QUOTA, failure {
            runBlocking { ResumableUpload.patiently({ false }, listOf(1, 1)) { tries++; fail(GoogleDrive.ErrorKind.QUOTA) } }
        })
        assertEquals(1, tries)
    }
}
