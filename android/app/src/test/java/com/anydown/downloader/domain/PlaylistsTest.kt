package com.anydown.downloader.domain

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistsTest {

    @Test
    fun `videos with their own links`() {
        val info = JSONObject(
            """{"_type":"playlist","title":"Mix","entries":[
            {"_type":"url","url":"https://www.youtube.com/watch?v=a","title":"One","duration":61.0},
            {"_type":"url","url":"https://www.youtube.com/watch?v=b","title":"[Private video]","duration":null},
            null,
            {"_type":"url","url":"c","webpage_url":"https://site/c","title":null,"id":"c"},
            {"_type":"url","url":"no-link","title":"Lost"}]}""",
        )
        assertTrue(Playlists.isPlaylist(info))
        assertEquals(
            listOf(
                Playlists.Entry("https://www.youtube.com/watch?v=a", "One", 61),
                Playlists.Entry("https://site/c", "c"),
            ),
            Playlists.entries(info, "https://page"),
        )
        assertEquals(0, Playlists.embeddedVideos(info).size)
    }

    @Test
    fun `videos that share one page are told apart by number`() {
        val info = JSONObject(
            """{"_type":"playlist","entries":[
            {"title":"Clip (1)","url":"https://cdn/1.mp4","playlist_index":1,"formats":[]},
            {"title":"Clip (2)","url":"https://cdn/2.mp4","playlist_index":2,"formats":[]}]}""",
        )
        assertEquals(
            listOf("https://post" to 1, "https://post" to 2),
            Playlists.entries(info, "https://post").map { it.url to it.item },
        )
    }

    @Test
    fun `a single video isn't a playlist`() {
        assertFalse(Playlists.isPlaylist(JSONObject("""{"_type":"video","title":"x"}""")))
    }
}
