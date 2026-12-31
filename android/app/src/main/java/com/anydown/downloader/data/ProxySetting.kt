package com.anydown.downloader.data

import android.content.Context
import okhttp3.Call
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URLDecoder

/**
 * The proxy from the settings, for everything that isn't yt-dlp.
 *
 * Someone who set a proxy may be relying on it, so a value that makes no sense is
 * an error and never a reason to connect without one. Its text can hold a password
 * and stays out of messages and the log.
 */
object ProxySetting {

    class Unusable : IOException("The proxy in ADVANCED can't be used. Check it, or clear it.")

    private val SOCKS = setOf("socks", "socks4", "socks4a", "socks5", "socks5h")
    private val HTTP = setOf("http", "https")

    /** By `host:port`, for the one that asks. */
    @Volatile private var logins: Map<String, PasswordAuthentication> = emptyMap()

    private val authenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            // SOCKS proxies ask as if they were a server.
            val isProxy = requestorType == RequestorType.PROXY || requestingProtocol.orEmpty().startsWith("SOCKS", true)
            if (!isProxy) return null
            // One given by number may be asked about by name.
            return listOfNotNull(requestingHost, requestingSite?.hostAddress)
                .firstNotNullOfOrNull { logins["$it:$requestingPort".lowercase()] }
        }
    }

    /** Null for no proxy. Throws [Unusable] for one that can't be made sense of. */
    fun parse(setting: String): Proxy? {
        val text = setting.trim()
        if (text.isEmpty()) return null
        val scheme = text.substringBefore("://", "http").lowercase()
        // By hand: a password can hold characters that URI refuses.
        val authority = text.substringAfter("://").substringAfterLast('@').trimEnd('/')
        val match = Regex("""(\[[0-9a-fA-F:.]+]|[^\s:/?#\[\]]+)(?::(\d{1,5}))?""").matchEntire(authority) ?: throw Unusable()
        val host = match.groupValues[1].removeSurrounding("[", "]")
        val port = match.groupValues[2].ifEmpty { if (scheme in SOCKS) "1080" else "8080" }.toInt()
        if (port !in 1..65535) throw Unusable()
        val type = when (scheme) {
            in SOCKS -> Proxy.Type.SOCKS
            in HTTP -> Proxy.Type.HTTP
            else -> throw Unusable()
        }
        val login = text.substringAfter("://").substringBeforeLast('@', "")
        if (login.isNotEmpty()) {
            fun decoded(part: String) =
                runCatching { URLDecoder.decode(part.replace("+", "%2B"), "UTF-8") }.getOrDefault(part)
            logins = mapOf(
                "$host:$port".lowercase() to PasswordAuthentication(
                    decoded(login.substringBefore(':')), decoded(login.substringAfter(':', "")).toCharArray(),
                ),
            )
            Authenticator.setDefault(authenticator)
        }
        return Proxy(type, InetSocketAddress(host, port))
    }

    fun of(context: Context): Proxy? = parse(YtDlpSource.getProxy(context))

    /** For pictures. Looks at the setting each time, as it can change while the app is open. */
    fun callFactory(setting: () -> String): Call.Factory {
        // Asks [authenticator] when a proxy wants a password.
        val direct = OkHttpClient.Builder().proxyAuthenticator(okhttp3.Authenticator.JAVA_NET_AUTHENTICATOR).build()
        val refusing = direct.newBuilder().addInterceptor { throw Unusable() }.build()
        return Call.Factory { request ->
            val client = try {
                parse(setting())?.let { direct.newBuilder().proxy(it).build() } ?: direct
            } catch (_: Unusable) {
                refusing
            }
            client.newCall(request)
        }
    }
}
