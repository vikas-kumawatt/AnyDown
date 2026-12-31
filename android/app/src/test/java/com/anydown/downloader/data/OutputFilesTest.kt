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

class OutputFilesTest {

    @get:Rule val temp = TemporaryFolder()

    private val dir by lazy { temp.newFolder("AnyDown") }
    private var count = 0
    private fun made(ext: String = "mp4") = temp.newFile("made${count++}.$ext").apply { writeText("new") }

    @Test
    fun `a name that's taken gets a number, whatever its case or extension`() {
        assertEquals("Clip.mp4", OutputFiles.save(made(), dir, "Clip").name)
        assertEquals("clip (2).mp4", OutputFiles.save(made(), dir, "clip").name)
        assertEquals("CLIP (3).mp3", OutputFiles.save(made("mp3"), dir, "CLIP").name)
        // Another name that only starts the same.
        assertEquals("Cl.mp4", OutputFiles.save(made(), dir, "Cl").name)
    }

    @Test
    fun `a file that isn't listed is never replaced`() {
        val old = File(dir, "Clip.mp4").apply { writeText("old") }
        val made = made()
        val saved = OutputFiles.save(made, dir, "Clip", listed = emptyList())
        assertEquals("Clip (2).mp4", saved.name)
        assertEquals(listOf("old", "new"), listOf(old, saved).map { it.readText() })
        assertFalse(made.exists())
    }

    @Test
    fun `the extension can be another than the one it was made under`() {
        assertEquals("a.mp4", OutputFiles.save(made("part"), dir, "a", extension = "mp4").name)
    }

    @Test
    fun `when nothing can be saved there it says so, and keeps what was made`() {
        val made = made()
        assertThrows(IOException::class.java) { OutputFiles.save(made, File(dir, "gone"), "a") }
        assertTrue(made.exists())
    }
}
