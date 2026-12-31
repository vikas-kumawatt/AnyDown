package com.anydown.downloader.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    // ------------------------------------------------------------------
    // Frames
    // ------------------------------------------------------------------

    /** Stands in for ffmpeg: prints [frames] 2x1 pictures, then [says] something and stops with [code]. */
    private fun decoded(frames: Int, code: Int, says: String = "", max: Int = 10): FfmpegRunner.Decoded {
        val script = "printf '%${frames * 6}s' ''; echo '$says' >&2; exit $code"
        var seen = 0
        val done = FfmpegRunner.collectFrames(ProcessBuilder("sh", "-c", if (frames == 0) script.substringAfter("; ") else script).start(), 2, 1, max) { seen++ }
        assertEquals(seen, done.frames)
        return done
    }

    @Test
    fun `a file that can't be read says so`() {
        val message = decoded(0, 183, "moov atom not found").failure(startSec = 0.0)!!
        assertTrue(message, "Couldn't read this video" in message && "moov atom not found" in message)
        assertNotNull(decoded(0, 234, "Invalid too big or non positive size for width").failure(startSec = 3.0))
    }

    @Test
    fun `a damaged file with some frames is still used, and none after the end is normal`() {
        assertNull(decoded(3, 1, "corrupt input packet").failure(startSec = 0.0))
        assertEquals(3, decoded(3, 1).frames)
        assertNull(decoded(5, 0, max = 2).failure(startSec = 0.0))
        assertNull(decoded(0, 0).failure(startSec = 99.0))
        assertNull(decoded(0, 234, "Could not open encoder before EOF").failure(startSec = 99.0))
        assertNotNull(decoded(0, 234, "Could not open encoder before EOF").failure(startSec = 0.0))
        assertNotNull(decoded(0, 234, "Error reinitializing filters! Could not open encoder before EOF").failure(startSec = 9.0))
    }

    // ------------------------------------------------------------------
    // Which way up
    // ------------------------------------------------------------------

    private fun probe(extra: String) = FfmpegRunner.parseProbe(
        """{"streams":[{"codec_type":"audio","codec_name":"aac"},
            {"codec_type":"video","codec_name":"h264","width":1920,"height":1080,"avg_frame_rate":"30000/1001"$extra}],
            "format":{"duration":"12.5"}}""",
        "clip.mp4",
    )

    @Test
    fun `a clip filmed on its side is as wide and high as it looks`() {
        fun size(extra: String) = probe(extra).let { it.width to it.height }
        fun turned(degrees: Int) = size(""","side_data_list":[{"side_data_type":"Other"},{"side_data_type":"Display Matrix","rotation":$degrees}]""")
        assertEquals(1920 to 1080, size(""))
        assertEquals(1080 to 1920, turned(-90))
        assertEquals(1080 to 1920, turned(90))
        assertEquals(1080 to 1920, turned(270))
        assertEquals(1920 to 1080, turned(180))
        assertEquals(1920 to 1080, turned(0))
        // How older versions of ffprobe put it.
        assertEquals(1080 to 1920, size(""","tags":{"rotate":"90"}"""))
        val meta = probe("")
        assertEquals(29.97, meta.fps, 0.01)
        assertEquals(12.5, meta.durationSec, 0.0)
        assertTrue(meta.hasAudio)
    }

    @Test
    fun `a photo's size is read off the picture`() {
        fun size(text: String) = FfmpegRunner.ppmSize(text.byteInputStream())
        assertEquals(360 to 640, size("P6\n360 640\n255\nrest"))
        assertNull(size(""))
        assertNull(size("P6\n360"))
        assertNull(size("not a picture at all, whatever this may be"))
    }

    @Test
    fun `a file's length is found wherever it is`() {
        fun lengths(video: String, format: String) = FfmpegRunner.parseProbe(
            """{"streams":[{"codec_type":"video","width":64,"height":64$video}],"format":{$format}}""", "f",
        ).let { it.durationSec to it.pictureSec }
        // The sound goes on for longer.
        assertEquals(5.0 to 2.0, lengths(""","duration":"2.0"""", """"duration":"5.0""""))
        assertEquals(5.0 to 2.5, lengths(""","tags":{"DURATION":"00:00:02.500000000"}""", """"duration":"5.0""""))
        assertEquals(5.0 to 5.0, lengths("", """"duration":"5.0""""))
        assertEquals(3723.5 to 3723.5, lengths(""","tags":{"DURATION":"01:02:03.500000000"}""", ""))
        assertEquals(0.04 to 0.04, lengths(""","duration":"N/A"""", """"duration":"N/A""""))
    }

    @Test
    fun `a file that doesn't say how long it is gets measured`() {
        assertEquals(2.0, FfmpegRunner.parseLength("10.0,0.5\n11.5,0.5\n11.0,0.5\n"), 1e-9)
        assertEquals(1.5, FfmpegRunner.parseLength("0.0,N/A\n1.5,N/A\nN/A,N/A\n"), 1e-9)
        assertEquals(0.0, FfmpegRunner.parseLength(""), 0.0)
    }
}
