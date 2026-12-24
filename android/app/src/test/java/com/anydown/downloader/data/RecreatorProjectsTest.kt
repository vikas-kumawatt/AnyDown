package com.anydown.downloader.data

import android.content.Context
import android.content.ContextWrapper
import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import com.anydown.downloader.domain.recreator.RecreatorModels.ShotPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.SourceMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecreatorProjectsTest {

    @get:Rule val folder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        val data = folder.newFolder("data")
        val cache = folder.newFolder("cache")
        context = object : ContextWrapper(null) {
            override fun getNoBackupFilesDir() = data
            override fun getCacheDir() = cache
        }
    }

    private fun File.filled(bytes: Int) = apply { writeBytes(ByteArray(bytes)) }

    private fun project(id: String, original: File) {
        val ref = File(RecreatorProjects.inputs(context, id), "ref_input.mp4").filled(10)
        RecreatorProjects.save(
            context, id, name = id,
            plan = EditPlan(
                refPath = ref.absolutePath, refWidth = 1, refHeight = 1, refFps = 30.0, refDurationSec = 1.0,
                refHasAudio = false, refAudioCodec = "", refActiveBox = ActiveBox(0, 0, 1, 1), textMaskRatio = 0.0,
                sources = listOf(SourceMeta("og_0", "og", original.absolutePath, 1, 1, 30.0, 1.0, false)),
                render = RenderConfig(), shots = listOf(ShotPlan(0, 0.0, 1.0, "og_0", 0.0, 1.0)),
            ),
        )
    }

    @Test
    fun `an original shared by several projects goes with the last of them`() {
        val original = File(RecreatorProjects.originals(context, "run"), "og_0.mp4").filled(50_000)
        project("a", original)
        project("b", original)
        val both = RecreatorProjects.list(context)
        assertEquals(listOf(50_000L, 50_000L), both.map { it.sharedBytes })
        assertTrue("$both", both.all { it.bytes < 50_000 })

        RecreatorProjects.delete(context, "a")
        assertTrue(original.isFile)
        val left = RecreatorProjects.list(context).single()
        assertEquals(0L, left.sharedBytes)
        assertTrue("$left", left.bytes > 50_000)

        RecreatorProjects.delete(context, "b")
        assertFalse(original.exists())
    }

    @Test
    fun `cleaning up keeps every project whole, and drops what a stopped run left`() {
        val used = File(RecreatorProjects.originals(context, "run"), "og_0.mp4").filled(10)
        project("a", used)
        val segment = File(RecreatorProjects.segments(context, "a"), "s.mp4").filled(10)
        val unused = File(RecreatorProjects.originals(context, "stopped"), "og_0.mp4").filled(10)
        val unmatched = File(RecreatorProjects.inputs(context, "stopped-1"), "ref_input.mp4").filled(10)
        // Versions before 1.13 kept the original inside the project.
        project("old", File(RecreatorProjects.inputs(context, "old"), "og_0.mp4").filled(10))

        RecreatorProjects.cleanUp(context)

        assertNotNull(RecreatorProjects.load(context, "a"))
        assertNotNull(RecreatorProjects.load(context, "old"))
        assertEquals(listOf(false, false, false), listOf(segment, unused, unmatched).map { it.exists() })
    }

    @Test
    fun `deleting an older project leaves the others' originals alone`() {
        project("old", File(RecreatorProjects.inputs(context, "old"), "og_0.mp4").filled(10))
        project("a", File(RecreatorProjects.originals(context, "run"), "og_0.mp4").filled(10))
        RecreatorProjects.delete(context, "old")
        assertEquals(listOf("a"), RecreatorProjects.list(context).map { it.id })
    }
}
