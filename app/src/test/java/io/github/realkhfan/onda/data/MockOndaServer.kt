package io.github.realkhfan.onda.data

import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stand-in Onda Server for tests (the JDK's HTTP server isn't on Android's test classpath): answers Subsonic GETs with what
 * [answer] gives for each method and its parameters, and keeps every request it got.
 */
class MockOndaServer(var version: String, var answer: (method: String, q: Map<String, String>) -> String? = { _, _ -> null }) : AutoCloseable {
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
                    val input = s.getInputStream().bufferedReader()
                    val target = input.readLine().split(' ')[1]
                    while (input.readLine()?.isNotEmpty() == true) Unit
                    val method = target.substringBefore('?').removePrefix("/rest/")
                    val q = target.substringAfter('?', "").split('&').filter { '=' in it }
                        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
                    requests += method to q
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
