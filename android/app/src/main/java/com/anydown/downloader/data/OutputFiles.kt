package com.anydown.downloader.data

import java.io.File
import java.io.IOException

/** Puts finished files in Downloads without ever replacing one that's there. */
internal object OutputFiles {

    /** Names Android may refuse before it's taken to mean something else is wrong. */
    private const val MAX_REFUSALS = 20

    /**
     * Moves [made] to [dir] as `base.ext`, or `base (2).ext` and so on if there's
     * a file by that name. Shared storage takes "Clip" and "clip" for the same one.
     */
    fun save(
        made: File,
        dir: File,
        base: String,
        extension: String = made.extension,
        listed: List<String> = dir.list().orEmpty().toList(),
    ): File {
        val taken = listed.map { it.lowercase() }
        var refusals = 0
        for (n in generateSequence(1) { it + 1 }) {
            val name = if (n == 1) base else "$base ($n)"
            if (taken.any { it.startsWith("${name.lowercase()}.") }) continue
            val target = File(dir, "$name.$extension")
            // Files from before the app was reinstalled aren't listed, but their
            // names are taken all the same. Only making the file tells.
            val isFree = try {
                target.createNewFile()
            } catch (e: IOException) {
                if (++refusals >= MAX_REFUSALS) throw e
                false
            }
            if (!isFree) continue
            try {
                if (!made.renameTo(target)) {
                    made.copyTo(target, overwrite = true)
                    made.delete()
                }
            } catch (e: Exception) {
                target.delete()
                throw e
            }
            return target
        }
        error("unreachable")
    }
}
