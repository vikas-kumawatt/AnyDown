package com.anydown.downloader.data

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Just enough of a web server for tests. Answers one request per connection. */
class TinyServer(private val answer: (Request) -> Reply?) : AutoCloseable {

    class Request(val line: String, val headers: Map<String, String>, val body: ByteArray)

    class Reply(val code: Int, val headers: Map<String, String> = emptyMap(), val body: ByteArray = ByteArray(0))

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort
    val address: String get() = "http://127.0.0.1:$port"

    /** What went wrong while answering, such as a failed check. */
    @Volatile var failure: Throwable? = null

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: Exception) { break }
                client.use {
                    try { serve(it) } catch (e: Throwable) { failure = e }
                }
            }
        }
    }

    private fun InputStream.line(): String? {
        val text = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) return null
            if (c == '\n'.code) return text.toString().trimEnd('\r')
            text.append(c.toChar())
        }
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream().buffered()
        val first = input.line() ?: return
        val headers = generateSequence { input.line()?.takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
        var got = 0
        while (got < body.size) got += input.read(body, got, body.size - got).also { check(it > 0) }
        // No reply drops the connection.
        val reply = answer(Request(first, headers, body)) ?: return
        val head = buildString {
            append("HTTP/1.1 ${reply.code} X\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n")
            reply.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        client.getOutputStream().apply { write(head.toByteArray()); write(reply.body); flush() }
    }

    override fun close() = socket.close()
}
