package io.github.realkhfan.onda.data

import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** "Check Proton Drive now", renaming and writing Drive files, against a stand-in Onda Server (old and new). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ServerScanTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!check()) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500)) // the main thread's clock moves on (its waits end)
            assertTrue(what + " / now: ${Server.scanning.value} ${Server.syncing.value} ${Server.songs.value.size} ${Server.problem.value}", System.currentTimeMillis() < until)
            Thread.sleep(20)
        }
    }

    private fun connect(server: MockOndaServer) {
        Server.load(ctx)
        assertEquals(null, runBlocking { Server.connect(ctx, server.url, "tim", "secret") })
        waitFor("first sync") { server.called("getPlaylists").isNotEmpty() && !Server.syncing.value }
    }

    @After fun out() { Server.disconnect(ctx) }

    // One test: Server runs on the main thread's dispatcher, which Robolectric doesn't carry over to a next test in the same run.
    @Test fun olderNewerAndUnreachableServers() {
        anOlderServerSaysSoInsteadOfLookingUnreachable()
        Server.disconnect(ctx)
        aNewServerLooksThenTheListIsReadAgain()
        Server.disconnect(ctx)
        anUnreachableServerIsSaidToBe()
    }

    private fun anOlderServerSaysSoInsteadOfLookingUnreachable() {
        MockOndaServer("0.1.2").use { old ->
            connect(old)
            assertEquals("0.1.2", Server.version.value)
            assertFalse(Server.canScanAndRename())
            assertFalse(Server.canWriteTags())
            Server.scanNow()
            waitFor("refused") { !Server.scanning.value }
            val said = Server.problem.value!!
            assertTrue(said, said.contains("(0.1.2) can't look through your Drive on request yet. Update it to 0.1.3"))
            assertFalse(said, said.contains("isn't reachable"))
            // Known at the next start, before any sync.
            Server.load(ctx)
            assertEquals("0.1.2", Server.version.value)
        }
    }

    private fun aNewServerLooksThenTheListIsReadAgain() {
        val asked = AtomicInteger()
        MockOndaServer("0.1.4").use { s ->
            var scanned = false
            s.answer = { method, q ->
                when (method) {
                    "startScan" -> s.ok(""","scanStatus":{"scanning":true,"count":1}""")
                    "getScanStatus" -> (asked.incrementAndGet() >= 2).let { done -> scanned = done; s.ok(""","scanStatus":{"scanning":${!done},"count":2}""") }
                    "search3" -> if (q["songOffset"] == "0") s.ok(""","searchResult3":{"song":[{"id":"a","title":"Glass","artist":"Dunes"}""" +
                        (if (scanned) """,{"id":"b","title":"Late","artist":"Arrival"}""" else "") + "]}")
                        else s.ok(""","searchResult3":{"song":[]}""")
                    "ondaRename", "ondaWriteTags" -> s.ok(""","song":{}""")
                    else -> null
                }
            }
            connect(s)
            assertTrue(Server.canScanAndRename() && Server.canWriteTags())
            assertEquals(listOf("a"), Server.songs.value.map { it.id })
            Server.scanNow()
            waitFor("scanned and listed again") { !Server.scanning.value && !Server.syncing.value && Server.songs.value.size == 2 }
            assertEquals(null, Server.problem.value)
            // Renaming and writing go to the server with the song's own id.
            assertTrue(runBlocking { Server.rename("srv:a", "Dunes - Glass.mp3") })
            assertEquals(mapOf("id" to "a", "name" to "Dunes - Glass.mp3"), s.called("ondaRename").single().filterKeys { it in setOf("id", "name") })
            assertTrue(runBlocking { Server.writeTags("srv:a", "Glass", "Dunes", "") })
            assertEquals(listOf("a", "Glass", "Dunes", ""), s.called("ondaWriteTags").single().let { listOf(it["id"], it["title"], it["artist"], it["album"]) })
        }
    }

    private fun anUnreachableServerIsSaidToBe() {
        val s = MockOndaServer("0.1.4")
        connect(s)
        s.close()
        Server.scanNow()
        waitFor("gave up") { !Server.scanning.value }
        assertTrue(Server.problem.value!!.contains("isn't reachable right now"))
        assertFalse(runBlocking { Server.writeTags("srv:a", "x", "y", "z") })
    }
}
