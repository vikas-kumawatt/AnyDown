package com.anydown.downloader.data

import android.util.Log
import com.anydown.downloader.domain.Links
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * A minimal GET helper for the custom resolvers.
 *
 * `HttpURLConnection` rather than a new dependency: two resolvers fetching a
 * page each doesn't justify pulling in OkHttp, and the app already uses this
 * class for following share redirects.
 */
object Http {

    private const val TAG = "Http"
    private const val TIMEOUT_MS = 15_000
    /** Share pages are large; past a couple of MB we're reading the wrong thing. */
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024

    const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    /** The requests made in [during], so that they can be broken off from elsewhere. */
    class Requests {
        @Volatile internal var connection: HttpURLConnection? = null

        /** Makes the one that's going fail. Later ones aren't affected. */
        fun stop() {
            connection?.disconnect()
        }

        fun <T> during(work: () -> T): T {
            current.set(this)
            try {
                return work()
            } finally {
                current.remove()
            }
        }

        internal companion object {
            val current = ThreadLocal<Requests>()
        }
    }

    class HttpException(message: String) : IOException(message)

    /**
     * Fetch [url] as text, following redirects.
     *
     * Cookies from a previous response can be threaded back in via [cookies],
     * which TeraBox needs between the share page and the API call.
     */
    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: String? = null,
        proxy: java.net.Proxy? = null,
    ): Response {
        var current = url
        var lastCookies = cookies
        repeat(6) {
            val connection = open(current, headers, lastCookies, proxy)
            try {
                val code = connection.responseCode
                val setCookies = connection.headerFields["Set-Cookie"]
                    ?.joinToString("; ") { it.substringBefore(';') }
                if (!setCookies.isNullOrBlank()) {
                    lastCookies = listOfNotNull(lastCookies, setCookies).joinToString("; ")
                }

                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw HttpException("redirect with no Location")
                    current = URL(URL(current), location).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    throw HttpException("HTTP $code from ${Links.shortened(current)}")
                }

                val stream = if (connection.contentEncoding?.contains("gzip", true) == true) {
                    GZIPInputStream(connection.inputStream)
                } else {
                    connection.inputStream
                }
                val body = stream.use { it.readUpTo(MAX_BODY_BYTES).toString(Charsets.UTF_8) }
                return Response(body = body, finalUrl = current, cookies = lastCookies)
            } finally {
                connection.disconnect()
            }
        }
        throw HttpException("too many redirects from ${Links.shortened(url)}")
    }

    data class Response(val body: String, val finalUrl: String, val cookies: String?)

    /** Saves [url] to [dest], following redirects. [digest] gets every byte that's written. */
    fun download(url: String, dest: java.io.File, maxBytes: Long, digest: java.security.MessageDigest) {
        // As it is: a file's hash is that of the file, not of a compressed copy.
        val connection = open(finalUrl(url, method = "HEAD"), mapOf("Accept-Encoding" to "identity"), null, null)
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw HttpException("HTTP $code from ${Links.shortened(url)}")
            var total = 0L
            connection.inputStream.use { input ->
                dest.outputStream().use { output ->
                    val chunk = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(chunk)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) throw HttpException("response larger than $maxBytes bytes")
                        digest.update(chunk, 0, read)
                        output.write(chunk, 0, read)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Where [url] redirects to, without fetching the destination.
     *
     * For share links whose landing page may itself be blocked: the redirect
     * still names the real post, and that's all the caller needs.
     */
    fun finalUrl(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cookies: String? = null,
        proxy: java.net.Proxy? = null,
        method: String = "GET",
        timeoutMs: Int = TIMEOUT_MS,
        maxHops: Int = 6,
    ): String {
        var current = url
        repeat(maxHops) { hop ->
            val connection = open(current, headers, cookies, proxy, method, timeoutMs)
            try {
                val code = connection.responseCode
                if (code !in 300..399) return current
                val location = connection.getHeaderField("Location") ?: return current
                current = URL(URL(current), location).toString()
            } catch (e: IOException) {
                // Blocked, or an address for an app. How far it got is still of use.
                if (hop == 0) throw e
                return current
            } finally {
                connection.disconnect()
            }
        }
        return current
    }

    private fun open(
        url: String,
        headers: Map<String, String>,
        cookies: String?,
        proxy: java.net.Proxy?,
        method: String = "GET",
        timeoutMs: Int = TIMEOUT_MS,
    ): HttpURLConnection {
        val connection = (
            if (proxy != null) URL(url).openConnection(proxy) else URL(url).openConnection()
            ) as HttpURLConnection
        connection.requestMethod = method
        // Redirects are followed by hand so cookies can be carried across them.
        connection.instanceFollowRedirects = false
        connection.connectTimeout = timeoutMs
        connection.readTimeout = timeoutMs
        connection.setRequestProperty("User-Agent", BROWSER_UA)
        connection.setRequestProperty("Accept", "*/*")
        connection.setRequestProperty("Accept-Encoding", "gzip")
        connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        cookies?.takeIf { it.isNotBlank() }?.let {
            connection.setRequestProperty("Cookie", it)
        }
        Log.d(TAG, "$method ${Links.shortened(url)}")
        Requests.current.get()?.connection = connection
        return connection
    }

    /**
     * Not named `readNBytes`: InputStream has its own from API 33, and Kotlin
     * always prefers a member over an extension, so that name compiled into a call
     * that doesn't exist on Android 12 and older.
     */
    private fun java.io.InputStream.readUpTo(limit: Int): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = read(chunk)
            if (read <= 0) break
            total += read
            if (total > limit) throw HttpException("response larger than $limit bytes")
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }
}
