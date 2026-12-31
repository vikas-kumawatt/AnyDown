package com.anydown.downloader.data

import java.io.File

/** Finds programs started by a program we started, which nothing hands us. */
internal object Processes {

    /** The ids of running programs with [text] in their command line. Android only shows an app its own. */
    fun naming(text: String, proc: File = File("/proc")): List<Int> =
        proc.listFiles().orEmpty().mapNotNull { folder ->
            val id = folder.name.toIntOrNull() ?: return@mapNotNull null
            val command = runCatching { File(folder, "cmdline").readText() }.getOrDefault("")
            id.takeIf { text in command }
        }
}
