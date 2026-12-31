package com.anydown.downloader.data

import com.anydown.downloader.data.YtDlpSource.endOfOptions
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.junit.Assert.assertEquals
import org.junit.Test

class YtDlpSourceTest {

    @Test
    fun `a link that looks like an option is still handed over as a link`() {
        val request = YoutubeDLRequest("--exec=id").apply {
            addCommands(listOf("--print-to-file", "after_move:filepath", "path.txt"))
            endOfOptions()
            // The library adds some of its own just before running.
            addOption("--no-mtime")
        }
        assertEquals(
            listOf("--no-mtime", "--print-to-file", "after_move:filepath", "path.txt", "--", "--exec=id"),
            request.buildCommand(),
        )
    }
}
