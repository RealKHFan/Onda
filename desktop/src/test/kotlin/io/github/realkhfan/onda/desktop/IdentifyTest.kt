package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors

/** Identify by sound on the PC (Onda Server 0.1.11): what it can do, whether the server keeps a key, answers as they come, Stop. */
class IdentifyTest {
    @Test fun knowsTheKeyShowsAnswersAsTheyComeAndStops() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        fun waitFor(what: String, check: () -> Boolean) {
            val until = System.currentTimeMillis() + 15_000
            while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
        }
        var listening = 0
        var keyKept = false
        var asked = false
        val stops = Collections.synchronizedList(ArrayList<String>())
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.11"$body}}"""
        http.createContext("/rest/") { ex ->
            val form = String(ex.requestBody.readBytes())
            val q = (ex.requestURI.rawQuery.split('&') + form.split('&')).filter { '=' in it }
                .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                // The first song is told while the round runs (answers come with the list); the third has no name in its tags.
                "search3" -> if (q["songOffset"] == "0") ok(""","searchResult3":{"song":[""" + (1..3).joinToString(",") { i ->
                    val told = if (i == 1 && asked) ""","ondaIdentified":{"none":true}""" else ""
                    """{"id":"s$i","title":"Track 0$i","artist":"Music","duration":200,"parent":"tim"${if (i == 3) ""","ondaTagless":true""" else ""}$told}"""
                } + "]}") else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                "getScanStatus" -> ok(""","scanStatus":{"scanning":false,"count":3,"ondaIdentifying":$listening,"ondaAcoustidKey":$keyKept}""")
                "ondaIdentify" -> if (q["stop"] == "1") { stops += "stop"; listening = 0; ok(""","scanStatus":{"ondaIdentifying":0},"ondaRefused":[]""") }
                    else { keyKept = true; asked = true; listening = 100; ok(""","scanStatus":{"ondaIdentifying":100},"ondaRefused":[]""") }
                else -> ok("")
            }.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        try {
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("server synced") { s.serverSongs.size == 3 && s.serverIsOnda && !s.syncing }
            val v = onUi { s.identifyView }
            assertEquals(Triple(3, 1, 3), Triple(v.mine.size, v.nameless.size, v.unchecked.size))
            onUi { s.watchServerQueues() }
            waitFor("asked about the key") { s.acoustidKey == false }
            s.serverPollMs = 100
            s.identifyRefreshMs = 0 // the list is read again on every look
            onUi { s.identify(v.unchecked.map { "srv:" + it.id }, "k3y") }
            waitFor("the key is kept") { s.acoustidKey == true }
            waitFor("an answer during the round") { s.identifying != null && onUi { s.identifyView }.unknown.isNotEmpty() }
            onUi { s.stopIdentify() }
            waitFor("stopped") { s.identifying == null }
            assertEquals(listOf("stop"), stops.toList())
            assertEquals("Stopped. What AcoustID found so far is below.", s.identifyNote)
        } finally {
            http.stop(0)
            onUi { s.disconnect() }
        }
    }
}
