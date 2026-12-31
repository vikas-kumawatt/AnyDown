package com.anydown.downloader.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch

class RecreatorCopyTest {

    @get:Rule val folder = TemporaryFolder()

    private val dest by lazy { File(folder.root, "copy") }

    @Test
    fun `copies everything and says how much`() = runBlocking {
        val bytes = ByteArray(700_000) { it.toByte() }
        var copied = 0
        RecreatorEngine.copy(bytes.inputStream(), dest) { copied += it }
        assertArrayEquals(bytes, dest.readBytes())
        assertEquals(bytes.size, copied)
    }

    @Test
    fun `cancelling stops an endless copy and removes it`() = runBlocking {
        val endless = object : InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(1); return 1 }
        }
        val job = launch(Dispatchers.IO) { RecreatorEngine.copy(endless, dest) {} }
        delay(100)
        withTimeout(5_000) { job.cancelAndJoin() }
        assertFalse(dest.exists())
    }

    @Test
    fun `cancelling stops a copy that is waiting for the cloud`() = runBlocking {
        val closed = CountDownLatch(1)
        val stuck = object : InputStream() {
            override fun read(): Int { closed.await(); throw IOException("closed") }
            override fun read(b: ByteArray, off: Int, len: Int) = read()
            override fun close() = closed.countDown()
        }
        val job = launch(Dispatchers.IO) { RecreatorEngine.copy(stuck, dest) {} }
        delay(100)
        withTimeout(5_000) { job.cancelAndJoin() }
        assertFalse(dest.exists())
    }

    @Test
    fun `a file that can't be read is an error, not a short copy`() {
        val output = PipedOutputStream()
        val broken = PipedInputStream(output)
        output.write(1)
        broken.close()
        assertThrows(IOException::class.java) { runBlocking { RecreatorEngine.copy(broken, dest) {} } }
        assertFalse(dest.exists())
    }
}
