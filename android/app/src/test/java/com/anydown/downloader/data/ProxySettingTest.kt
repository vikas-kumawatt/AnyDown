package com.anydown.downloader.data

import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Collections

/** The proxies here are real ones on this computer. The sites asked for don't exist. */
class ProxySettingTest {

    private val seen: MutableList<TinyServer.Request> = Collections.synchronizedList(mutableListOf())

    private val proxy = TinyServer { request ->
        seen += request
        when {
            request.headers["proxy-authorization"] == null && "locked" in request.line ->
                TinyServer.Reply(407, mapOf("Proxy-Authenticate" to "Basic realm=\"p\""))
            "share.invalid" in request.line -> TinyServer.Reply(302, mapOf("Location" to "http://post.invalid/1"))
            "post.invalid" in request.line -> TinyServer.Reply(302, mapOf("Location" to "someapp://post/1"))
            "short.invalid" in request.line -> TinyServer.Reply(302, mapOf("Location" to "http://long.invalid/post"))
            else -> TinyServer.Reply(200, body = "through the proxy".toByteArray())
        }
    }
    private val address = "127.0.0.1:${proxy.port}"

    @After fun stop() = proxy.close()

    @Test
    fun `understands what yt-dlp does`() {
        fun at(setting: String) = ProxySetting.parse(setting)!!.let {
            val to = it.address() as InetSocketAddress
            "${it.type()} ${to.hostString} ${to.port}"
        }
        assertEquals("SOCKS 10.0.0.1 1080", at("socks5://10.0.0.1:1080"))
        assertEquals("HTTP 10.0.0.1 3128", at(" http://me:p@ss/w#rd@10.0.0.1:3128/ "))
        assertEquals("HTTP proxy.example 8080", at("proxy.example"))
        assertNull(ProxySetting.parse("  "))
    }

    @Test
    fun `one that makes no sense is refused, without repeating it`() {
        for (bad in listOf("ftp://me:secret@a:1", "http://me:secret@", "http://me:secret@a:99999", "secret a b")) {
            val error = assertThrows(ProxySetting.Unusable::class.java) { ProxySetting.parse(bad) }
            assertFalse("secret" in error.toString())
        }
    }

    @Test
    fun `pages, share links and thumbnails all go through it`() {
        val via: Proxy? = ProxySetting.parse("http://$address")
        assertEquals("through the proxy", Http.getText("http://page.invalid/a", proxy = via).body)
        assertEquals("http://long.invalid/post", Http.finalUrl("http://short.invalid/x", proxy = via, method = "HEAD"))
        val picture = ProxySetting.callFactory { "http://$address" }
            .newCall(Request.Builder().url("http://picture.invalid/t.jpg").build()).execute()
        assertEquals("through the proxy", picture.use { it.body!!.string() })
        assertEquals(
            listOf("GET http://page.invalid/a", "HEAD http://short.invalid/x", "HEAD http://long.invalid/post", "GET http://picture.invalid/t.jpg"),
            seen.map { it.line.substringBeforeLast(' ') },
        )
    }

    @Test
    fun `a share link that ends in an app still says which page`() {
        val via = ProxySetting.parse("http://$address")
        assertEquals("http://post.invalid/1", Http.finalUrl("http://share.invalid/x", proxy = via))
        assertThrows(java.io.IOException::class.java) { Http.finalUrl("http://post.invalid/1", proxy = via) }
    }

    @Test
    fun `its name and password are given when it asks`() {
        val setting = "http://me:p%40ss@$address"
        assertEquals("through the proxy", Http.getText("http://locked.invalid/a", proxy = ProxySetting.parse(setting)).body)
        ProxySetting.callFactory { setting }
            .newCall(Request.Builder().url("http://locked.invalid/t.jpg").build()).execute().use { assertTrue(it.isSuccessful) }
        val expected = "Basic " + java.util.Base64.getEncoder().encodeToString("me:p@ss".toByteArray())
        assertEquals(setOf(null, expected), seen.map { it.headers["proxy-authorization"] }.toSet())
    }

    @Test
    fun `with an unusable one, thumbnails aren't fetched at all`() {
        val factory = ProxySetting.callFactory { "nonsense://x" }
        assertThrows(ProxySetting.Unusable::class.java) {
            factory.newCall(Request.Builder().url("http://$address/t.jpg").build()).execute()
        }
        assertTrue(seen.isEmpty())
    }
}
