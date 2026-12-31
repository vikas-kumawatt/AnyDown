package com.anydown.downloader.domain

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorsTest {

    @Test
    fun `detects login-walled content`() {
        assertEquals(
            Errors.Code.PRIVATE_CONTENT,
            Errors.classify(
                "ERROR: [instagram] Requested content is not available, " +
                    "login required to view this account"
            ).code,
        )
    }

    @Test
    fun `a bot check is not reported as private content`() {
        for (quote in listOf("'", "\u2019")) {
            assertEquals(
                Errors.Code.BLOCKED,
                Errors.classify(
                    "ERROR: [youtube] abc: Sign in to confirm you${quote}re not a bot. " +
                        "Use --cookies-from-browser or --cookies for the authentication."
                ).code,
            )
        }
        assertEquals(
            Errors.Code.PRIVATE_CONTENT,
            Errors.classify("ERROR: [youtube] abc: Sign in to confirm your age").code,
        )
    }

    @Test
    fun `detects an unsupported url`() {
        assertEquals(
            Errors.Code.UNSUPPORTED_URL,
            Errors.classify("ERROR: Unsupported URL: https://example.com/x").code,
        )
    }

    @Test
    fun `detects removed content`() {
        assertEquals(
            Errors.Code.GONE,
            Errors.classify("ERROR: [youtube] abc: Video unavailable").code,
        )
    }

    @Test
    fun `detects network trouble`() {
        assertEquals(
            Errors.Code.NETWORK,
            Errors.classify("ERROR: Unable to download webpage: timed out").code,
        )
    }

    @Test
    fun `does not guess at unfamiliar errors`() {
        assertEquals(Errors.Code.FAILED, Errors.classify("ERROR: something new").code)
        assertEquals(Errors.Code.FAILED, Errors.classify(null).code)
    }

    @Test
    fun `ansi colour codes do not break matching`() {
        assertEquals(
            Errors.Code.PRIVATE_CONTENT,
            Errors.classify("[0;31mERROR:[0m This video is private").code,
        )
    }

    @Test
    fun `a full phone is said to be full, not offline`() {
        val full = "ERROR: unable to download video data: [Errno 28] No space left on device"
        assertTrue(Errors.classify(full).message, "out of space" in Errors.classify(full).message)
        assertFalse(Errors.isAboutExtras("ERROR: unable to download video subtitles: [Errno 28] No space left on device"))
    }
}
