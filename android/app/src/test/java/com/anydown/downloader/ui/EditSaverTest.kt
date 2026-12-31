package com.anydown.downloader.ui

import com.anydown.downloader.domain.recreator.RecreatorModels.ActiveBox
import com.anydown.downloader.domain.recreator.RecreatorModels.EditPlan
import com.anydown.downloader.domain.recreator.RecreatorModels.RenderConfig
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.Collections

class EditSaverTest {

    private val saved = Collections.synchronizedList(mutableListOf<Pair<String, Int>>())
    private val results = Collections.synchronizedList(mutableListOf<Boolean>())
    @Volatile private var isFull = false

    private fun saver(pauseMs: Long) = EditSaver(pauseMs, onResult = { results += it == null }) { id, plan ->
        if (isFull) throw IOException("full")
        saved += id to plan.refWidth
    }

    private fun plan(n: Int) = EditPlan(
        refPath = "", refWidth = n, refHeight = 1, refFps = 30.0, refDurationSec = 1.0, refHasAudio = false,
        refAudioCodec = "", refActiveBox = ActiveBox(0, 0, 1, 1), textMaskRatio = 0.0, sources = emptyList(),
        render = RenderConfig(), shots = emptyList(),
    )

    @Test
    fun `an edit survives another project opening straight after`() = runBlocking {
        val saver = saver(60_000)
        val open = MutableStateFlow<Pair<String?, EditPlan?>>("a" to plan(1))
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            open.collectLatest { (id, plan) -> saver.changed(id, plan) }
        }
        delay(30) // Two taps are never closer than this.
        open.value = "a" to plan(2)
        delay(30) // Two taps are never closer than this.
        open.value = "b" to plan(3)
        while (saved.isEmpty()) delay(5)
        assertEquals(listOf("a" to 2), saved.toList())
        // What opening the same project again does first.
        while (true) { saver.flush(); if (saved.size == 2) break; delay(5) }
        assertEquals("b" to 3, saved.last())
        collector.cancel()
    }

    @Test
    fun `a run of edits is one write`() = runBlocking {
        val saver = saver(100)
        val open = MutableStateFlow<Pair<String?, EditPlan?>>("a" to plan(0))
        val collector = launch { open.collectLatest { (id, plan) -> saver.changed(id, plan) } }
        for (n in 1..5) { open.value = "a" to plan(n); delay(5) }
        delay(400)
        assertEquals(listOf("a" to 5), saved.toList())
        collector.cancel()
    }

    @Test
    fun `a failed save is reported, kept and tried again`() = runBlocking {
        val saver = saver(0)
        isFull = true
        saver.changed("a", plan(1))
        assertEquals(listOf(false), results.toList())
        isFull = false
        saver.flush()
        saver.flush()
        assertEquals(listOf("a" to 1), saved.toList())
        assertEquals(listOf(false, true), results.toList())
    }
}
