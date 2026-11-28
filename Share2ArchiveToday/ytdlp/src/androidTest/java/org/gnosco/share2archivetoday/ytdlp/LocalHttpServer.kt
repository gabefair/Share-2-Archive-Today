package org.gnosco.share2archivetoday.ytdlp

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Just enough HTTP/1.1 for NativeTransfer tests: GET, Range, and scripted status codes. */
class LocalHttpServer : AutoCloseable {

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val routes = ConcurrentHashMap<String, ByteArray>()
    private val statuses = ConcurrentHashMap<String, Int>()

    /** Every request as "path range" (range empty when absent), for asserting resume. */
    val requests = CopyOnWriteArrayList<String>()

    val base: String get() = "http://127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true, name = "local-http") {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { client.use(::handle) }
            }
        }
    }

    fun serve(path: String, body: ByteArray) {
        routes[path] = body
    }

    fun status(path: String, code: Int) {
        statuses[path] = code
    }

    private fun handle(client: Socket) {
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        val path = requestLine.split(' ').getOrNull(1)?.substringBefore('?') ?: return
        var range: String? = null
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) range = line.substringAfter(':').trim()
        }
        requests += "$path ${range.orEmpty()}".trim()
        val out = client.getOutputStream()
        statuses[path]?.let { code ->
            out.write("HTTP/1.1 $code Scripted\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val body = routes[path]
        if (body == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val match = range?.let { Regex("""bytes=(\d+)-(\d*)""").find(it) }
        if (match != null) {
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toIntOrNull()?.coerceAtMost(body.size - 1) ?: (body.size - 1)
            val slice = body.copyOfRange(start, end + 1)
            out.write(
                ("HTTP/1.1 206 Partial Content\r\nContent-Length: ${slice.size}\r\n" +
                    "Content-Range: bytes $start-$end/${body.size}\r\nAccept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(),
            )
            out.write(slice)
        } else {
            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body)
        }
        out.flush()
    }

    override fun close() = socket.close()
}
