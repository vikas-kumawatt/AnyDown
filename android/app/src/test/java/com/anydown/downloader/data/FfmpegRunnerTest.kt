package com.anydown.downloader.data

import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

class FfmpegRunnerTest {

    /** Gives [first], fails, and then carries on with [rest], or is closed for good if null. */
    private fun interrupted(first: ByteArray, rest: ByteArray?) = object : InputStream() {
        private var current: InputStream? = ByteArrayInputStream(first)
        private var failed = false
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = current?.read(b, off, len) ?: throw IOException("Stream closed")
            if (n > 0 || failed) return n
            failed = true
            current = rest?.let(::ByteArrayInputStream)
            throw InterruptedIOException("read interrupted by close() on another thread")
        }
    }

    @Test
    fun `a process ending mid-read loses nothing and isn't an error`() {
        val out = FfmpegRunner.Output(interrupted(byteArrayOf(1, 2), byteArrayOf(3))).readBytes()
        assertArrayEquals(byteArrayOf(1, 2, 3), out)
    }

    @Test
    fun `a process that was stopped just ends`() {
        assertArrayEquals(byteArrayOf(1, 2), FfmpegRunner.Output(interrupted(byteArrayOf(1, 2), null)).readBytes())
    }
}
