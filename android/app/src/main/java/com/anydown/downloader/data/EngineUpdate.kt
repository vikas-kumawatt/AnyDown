package com.anydown.downloader.data

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Fetches yt-dlp's newest build and puts it in place.
 *
 * The library can do this too, but runs whatever arrives. This compares it with the
 * SHA-256 published beside it, and goes back to the old one if the new one won't
 * start. That catches a damaged or swapped download. It can't catch someone who
 * controls yt-dlp's own releases, as they would publish a matching hash.
 */
internal class EngineUpdate(
    /** Nightly, not stable; see [YtDlpSource.updateEngine]. */
    private val releases: String = "https://github.com/yt-dlp/yt-dlp-nightly-builds/releases",
) {

    class NotGenuine(message: String) : IOException(message)

    /** The name of the newest release, such as 2026.12.22.232701. */
    fun latest(): String {
        // Leads to the same file in the newest release, and from there to where it's kept.
        val file = Http.finalUrl("$releases/latest/download/$HASHES", method = "HEAD", maxHops = 1)
        return Regex("/download/([A-Za-z0-9._-]+)/$HASHES$").find(file)?.groupValues?.get(1)?.takeIf { it != "latest" }
            ?: throw IOException("Couldn't tell which yt-dlp is the newest from $file")
    }

    /** Downloads [release] to [dest], which is only there afterwards if it's the published file. */
    fun fetch(release: String, dest: File) {
        val from = "$releases/download/$release"
        val published = hashOf(Http.getText("$from/$HASHES").body)
            ?: throw NotGenuine("No SHA-256 is published for yt-dlp $release")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            Http.download("$from/$FILE", dest, MAX_BYTES, digest)
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (actual != published) throw NotGenuine("yt-dlp $release should be $published but was $actual")
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }

    companion object {
        const val FILE = "yt-dlp"
        private const val HASHES = "SHA2-256SUMS"
        private const val MAX_BYTES = 60L * 1024 * 1024
        private val LINE = Regex("""^([0-9a-fA-F]{64})\s+\*?yt-dlp$""")

        /** yt-dlp's own line in the list; there are ones for Windows and others too. */
        fun hashOf(sums: String): String? =
            sums.lineSequence().firstNotNullOfOrNull { LINE.find(it.trim()) }?.groupValues?.get(1)?.lowercase()

        /**
         * Swaps [new] in for [current]. The old one is kept until [works] says the new
         * one does, and comes back if not.
         */
        fun install(new: File, current: File, works: () -> Boolean) {
            val old = File(current.parentFile, "${current.name}.old")
            old.delete()
            if (current.exists() && !current.renameTo(old)) throw IOException("Couldn't set the old yt-dlp aside")
            val ok = try {
                // Not renamed: the cache may be on other storage.
                new.copyTo(current, overwrite = true)
                works()
            } catch (e: Exception) {
                restore(old, current)
                throw e
            }
            if (!ok) {
                restore(old, current)
                throw IOException("The new yt-dlp doesn't start, so the old one was kept")
            }
            old.delete()
        }

        private fun restore(old: File, current: File) {
            current.delete()
            old.renameTo(current)
        }
    }
}
