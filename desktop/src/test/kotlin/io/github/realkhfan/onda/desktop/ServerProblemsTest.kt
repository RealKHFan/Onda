package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors

/** Onda Server 0.1.13's Server problems page on the PC, and what plays on your phone as a song of this PC (for its lyrics). */
class ServerProblemsTest {
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
    }

    @Test fun problemsAreReadSeenAndCleared() {
        val crash = """{"at":3000,"where":"server","what":"Onda Server stopped without shutting down","user":null,"detail":"","times":1}"""
        var items = """[{"at":1000,"where":"write","what":"Couldn't write into a.mp3","user":"tim","detail":"Traceback…","times":2},$crash]"""
        var newest = 3000L
        val asked = Collections.synchronizedList(ArrayList<Map<String, String>>())
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.13"$body}}"""
        http.createContext("/rest/") { ex ->
            val form = String(ex.requestBody.readBytes())
            val q = (ex.requestURI.rawQuery.split('&') + form.split('&')).filter { '=' in it }
                .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> if (q["songOffset"] == "0") ok(""","searchResult3":{"song":[{"id":"s1","title":"Track 01","artist":"Music","duration":200,"parent":"tim"}]}""")
                    else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                "getScanStatus" -> ok(""","scanStatus":{"scanning":false,"count":1,"ondaProblemAt":$newest}""")
                "ondaProblems" -> {
                    asked += q + ("_method" to ex.requestMethod)
                    if (q["clear"] == "1" && ex.requestMethod == "POST") { items = "[]"; newest = 0 }
                    ok(""","ondaProblems":{"problem":$items}""")
                }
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
            waitFor("problems read with the sync") { s.serverProblems.size == 2 && !s.syncing }
            assertTrue(s.canShowProblems)
            assertEquals(listOf(3000L, 1000L), s.serverProblems.map { it.at })
            onUi { s.seeProblems(3000) }
            assertEquals("3000", java.io.File(Store.data, "server-problems-seen").readText())
            // A new one on the server: the next look at its status reads the list again; nothing newer, it isn't.
            items = """[{"at":5000,"where":"rename","what":"Couldn't rename b.mp3: taken","user":"tim","detail":"","times":1},$crash]"""
            newest = 5000
            val before = asked.size
            onUi { s.checkProblems() }
            assertEquals(before + 1, asked.size)
            assertEquals(1, s.serverProblems.count { it.at > s.problemsSeen })
            onUi { s.checkProblems() }
            assertEquals(before + 1, asked.size)
            assertTrue(onUi { s.loadProblems(clear = true) })
            assertEquals("POST", asked.last()["_method"])
            assertTrue(s.serverProblems.isEmpty())

            // Your phone plays: the same song of this PC (its lyrics pick and timing are shared), by key or by name, else by name only.
            fun phone(key: String, title: String, artist: String) =
                JSONObject().put("key", key).put("title", title).put("artist", artist).put("album", "").put("dur", 200_000L)
            assertEquals("srv:s1", onUi { phoneItem(s, phone("srv:s1", "Track 01", "Music")) }?.id)
            assertEquals("srv:s1", onUi { phoneItem(s, phone("content://media/7", "Track 01", "Music")) }?.id)
            val other = onUi { phoneItem(s, phone("content://media/8", "Only There", "Someone")) }!!
            assertTrue(other.id.startsWith("phone:"))
            assertEquals(Triple("Only There", "Someone", 200_000L), Triple(other.title, other.artist, other.durationMs))
            assertEquals(null, onUi { phoneItem(s, phone("", "", "")) })
        } finally {
            http.stop(0)
            onUi { s.disconnect() }
        }
        assertTrue(s.serverProblems.isEmpty())
        assertFalse(s.canShowProblems)
    }

    @Test fun anArtistLineOpensTheFirstArtistWhenNoneHasTheWholeName() {
        assertEquals(listOf("Simon & Garfunkel", "Simon"), firstArtist("Simon & Garfunkel")) // the whole name is tried first
        assertEquals(listOf("Houshou Marine"), firstArtist(" Houshou Marine "))
        assertEquals(listOf("A, B", "A"), firstArtist("A, B"))
        assertEquals(listOf("Artist feat. Guest", "Artist"), firstArtist("Artist feat. Guest"))
        assertEquals(listOf("DJ x MC", "DJ"), firstArtist("DJ x MC"))
        assertEquals(listOf("Xavier"), firstArtist("Xavier")) // an x inside a name isn't a split
    }
}
