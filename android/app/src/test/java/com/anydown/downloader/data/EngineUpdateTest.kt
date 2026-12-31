package com.anydown.downloader.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class EngineUpdateTest {

    @get:Rule val folder = TemporaryFolder()

    private val program = ByteArray(300_000) { (it * 7).toByte() }
    private fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun <T> releases(sums: String, sent: ByteArray = program, test: (EngineUpdate) -> T): T {
        lateinit var server: TinyServer
        server = TinyServer { request ->
            when (request.line.split(' ')[1]) {
                "/r/latest/download/SHA2-256SUMS" ->
                    TinyServer.Reply(302, mapOf("Location" to "${server.address}/r/download/2026.12.22.232701/SHA2-256SUMS"))
                "/r/download/2026.12.22.232701/SHA2-256SUMS" -> TinyServer.Reply(200, body = sums.toByteArray())
                "/r/download/2026.12.22.232701/yt-dlp" -> TinyServer.Reply(302, mapOf("Location" to "${server.address}/cdn"))
                "/cdn" -> TinyServer.Reply(200, body = sent)
                else -> TinyServer.Reply(200)
            }
        }
        return server.use { test(EngineUpdate("${it.address}/r")) }
    }

    private val others = "${"a".repeat(64)}  yt-dlp.exe\n${"b".repeat(64)}  yt-dlp_linux\n"

    @Test
    fun `the published file is fetched`() = releases("$others${hash(program)}  yt-dlp\n") { update ->
        val dest = folder.newFile()
        assertEquals("2026.12.22.232701", update.latest())
        update.fetch("2026.12.22.232701", dest)
        assertTrue(program.contentEquals(dest.readBytes()))
    }

    @Test
    fun `anything else is thrown away`() {
        val dest = File(folder.root, "new")
        val changed = program.copyOf().also { it[1000] = 1 }
        releases("$others${hash(program)}  yt-dlp\n", sent = changed) {
            assertThrows(EngineUpdate.NotGenuine::class.java) { it.fetch("2026.12.22.232701", dest) }
        }
        assertFalse(dest.exists())
        releases(others) { assertThrows(EngineUpdate.NotGenuine::class.java) { it.fetch("2026.12.22.232701", dest) } }
        assertFalse(dest.exists())
    }

    @Test
    fun `the old one comes back when the new one doesn't work`() {
        val current = folder.newFile("yt-dlp").apply { writeText("old") }
        val new = folder.newFile("new").apply { writeText("new") }

        assertThrows(IOException::class.java) { EngineUpdate.install(new, current) { false } }
        assertEquals("old", current.readText())
        assertThrows(IllegalStateException::class.java) { EngineUpdate.install(new, current) { error("crashed") } }
        assertEquals("old", current.readText())

        EngineUpdate.install(new, current) { current.readText() == "new" }
        assertEquals("new", current.readText())
        assertEquals(setOf("yt-dlp", "new"), folder.root.list()!!.toSet())
    }
}
