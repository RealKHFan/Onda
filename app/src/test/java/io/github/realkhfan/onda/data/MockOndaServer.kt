package io.github.realkhfan.onda.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stand-in Onda Server for tests (the JDK's HTTP server isn't on Android's test classpath): answers Subsonic GETs and form
 * posts with what [answer] gives for each method and its parameters, keeps every request it got, and sends [file]'s bytes as a
 * song ("download"). A posted picture shows as "_bytes" (its size).
 */
class MockOndaServer(var version: String, var answer: (method: String, q: Map<String, String>) -> String? = { _, _ -> null }) : AutoCloseable {
    var file: (method: String, q: Map<String, String>) -> ByteArray? = { _, _ -> null }
    /** The length a file's answer claims (more than it sends: a stream cut off midway). */
    var claim: (ByteArray) -> Int = { it.size }
    val requests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"

    fun ok(body: String = "") = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"$version"$body}}"""
    fun failed(message: String) =
        """{"subsonic-response":{"status":"failed","version":"1.16.1","type":"onda","serverVersion":"$version","error":{"code":0,"message":"$message"}}}"""

    init {
        Thread {
            while (!socket.isClosed) runCatching {
                socket.accept().use { s ->
                    val ins = s.getInputStream()
                    fun line(): String {
                        val b = java.io.ByteArrayOutputStream()
                        while (true) { val c = ins.read(); if (c < 0 || c == '\n'.code) break; if (c != '\r'.code) b.write(c) }
                        return b.toString("UTF-8")
                    }
                    val target = line().split(' ')[1]
                    var length = 0
                    var form = false
                    while (true) {
                        val h = line().takeIf { it.isNotEmpty() } ?: break
                        if (h.startsWith("Content-Length:", true)) length = h.substringAfter(':').trim().toInt()
                        if (h.startsWith("Content-Type:", true) && "x-www-form-urlencoded" in h) form = true
                    }
                    val sent = ByteArray(length).also { var at = 0; while (at < length) { val n = ins.read(it, at, length - at); if (n < 0) break; at += n } }
                    val method = target.substringBefore('?').removePrefix("/rest/")
                    val q = (target.substringAfter('?', "").split('&') + if (form) String(sent).split('&') else emptyList()).filter { '=' in it }
                        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") } +
                        if (!form && length > 0) mapOf("_bytes" to length.toString()) else emptyMap()
                    requests += method to q
                    file(method, q)?.let { bytes ->
                        s.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\nContent-Length: ${claim(bytes)}\r\nConnection: close\r\n\r\n".toByteArray())
                            write(bytes); flush()
                        }
                        return@use
                    }
                    val body = (answer(method, q) ?: when (method) {
                        "ping" -> ok()
                        "search3" -> ok(""","searchResult3":{"song":[]}""")
                        "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                        else -> failed("$method isn't supported by Onda Server.") // as an older server says it
                    }).toByteArray()
                    s.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body); flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    fun called(method: String) = requests.filter { it.first == method }.map { it.second }

    override fun close() = socket.close()
}
