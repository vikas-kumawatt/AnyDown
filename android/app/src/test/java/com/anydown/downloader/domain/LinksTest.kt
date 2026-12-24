package com.anydown.downloader.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinksTest {

    @Test
    fun `finds the links in whatever was shared`() {
        assertEquals(listOf("https://youtu.be/abc?si=x"), Links.extract("Watch this! https://youtu.be/abc?si=x."))
        assertEquals(
            listOf("https://a.com/1", "http://b.com/2", "https://c.com/3"),
            Links.extract("https://a.com/1\nhttp://b.com/2,https://c.com/3 https://a.com/1"),
        )
        assertEquals(emptyList<String>(), Links.extract("nothing here, not even https://"))
    }

    @Test
    fun `brackets around a link go, brackets in it stay`() {
        assertEquals(listOf("https://x.org/wiki/Foo_(bar)"), Links.extract("(see https://x.org/wiki/Foo_(bar))"))
        assertEquals(listOf("https://x.org/a"), Links.extract("(https://x.org/a)."))
        // A comma inside a link isn't a separator unless another link follows it.
        assertEquals(listOf("https://x.org/a,b"), Links.extract("https://x.org/a,b"))
    }

    @Test
    fun `knows a video opened from a playlist`() {
        assertTrue(Links.isVideoInPlaylist("https://www.youtube.com/watch?v=a&list=PL1"))
        assertTrue(Links.isVideoInPlaylist("https://youtu.be/a?list=PL1"))
        assertFalse(Links.isVideoInPlaylist("https://www.youtube.com/playlist?list=PL1"))
        assertFalse(Links.isVideoInPlaylist("https://www.youtube.com/watch?v=a"))
    }

    @Test
    fun `subtitle languages`() {
        assertEquals("en,en-[A-Z]{2},zh-Hans", Subtitles.option("en, zh-Hans"))
        assertNull(Subtitles.option(" , english please; "))
        assertNull(Subtitles.option("en.*").takeIf { it != null && ".*" in it })
    }

    @Test
    fun `losing subtitles or cover art isn't losing the video`() {
        assertTrue(Errors.isAboutExtras("ERROR: Unable to download video subtitles for 'en': HTTP Error 429"))
        assertFalse(Errors.isAboutExtras("ERROR: Video unavailable"))
        assertFalse(Errors.isAboutExtras(null))
    }
}
