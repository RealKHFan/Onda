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
        Watchdog.event(ctx, "test start") // where Onda's notes go (the app sets it when it starts)
        Watchdog.clear()
        anOlderServerSaysSoInsteadOfLookingUnreachable()
        Server.disconnect(ctx)
        aNewServerLooksThenTheListIsReadAgain()
        Server.disconnect(ctx)
        aNewerServerRenamesInTheBackground()
        Server.disconnect(ctx)
        theNewestServerWritesInTheBackground()
        Server.disconnect(ctx)
        eachDoneSongLeavesTheList()
        Server.disconnect(ctx)
        listsGoAsAFewRequestsWithTheirCovers()
        Server.disconnect(ctx)
        driveSongsBringLoudnessLyricsAndWhatTheyAre()
        Server.disconnect(ctx)
        identifyKnowsTheKeyShowsAnswersAsTheyComeAndStops()
        Server.disconnect(ctx)
        theServerSaysWhatWentWrong()
        Server.disconnect(ctx)
        anUnreachableServerIsSaidToBe()
    }

    /** Onda Server 0.1.13's problems: read with the sync, again when its status shows a newer one, seen, cleared; none from older servers. */
    private fun theServerSaysWhatWentWrong() {
        val crash = """{"at":3000,"where":"server","what":"Onda Server stopped without shutting down","user":null,"detail":"","times":1}"""
        var items = """[{"at":1000,"where":"write","what":"Couldn't write into a.mp3","user":"tim","detail":"Traceback…","times":2},$crash]"""
        var newest = 3000L
        lateinit var srv: MockOndaServer
        srv = MockOndaServer("0.1.13") { m, q ->
            when (m) {
                "ondaProblems" -> { if (q["clear"] == "1") { items = "[]"; newest = 0 }; srv.ok(""","ondaProblems":{"problem":$items}""") }
                "getScanStatus" -> srv.ok(""","scanStatus":{"scanning":false,"count":0,"ondaProblemAt":$newest}""")
                else -> null
            }
        }
        srv.use {
            connect(srv)
            waitFor("problems read with the sync") { Server.problems.value.size == 2 }
            assertEquals(listOf(3000L, 1000L), Server.problems.value.map { it.at }) // newest first
            assertEquals(null, Server.problems.value[0].user)
            assertTrue(Server.canShowProblems())
            Server.seeProblems(3000)
            Server.load(ctx) // kept across a restart
            assertEquals(3000L, Server.problemsSeen.value)
            // A new one on the server: the status says so, and the list is read again.
            items = """[{"at":5000,"where":"rename","what":"Couldn't rename b.mp3: taken","user":"tim","detail":"","times":1},$crash]"""
            newest = 5000
            val asked = srv.called("ondaProblems").size
            runBlocking { Server.status() }
            assertEquals(asked + 1, srv.called("ondaProblems").size)
            assertEquals(1, Server.problems.value.count { it.at > Server.problemsSeen.value })
            runBlocking { Server.status() } // nothing newer: not read again
            assertEquals(asked + 1, srv.called("ondaProblems").size)
            assertTrue(runBlocking { Server.loadProblems(clear = true) })
            assertEquals("1", srv.called("ondaProblems").last()["clear"])
            assertTrue(Server.problems.value.isEmpty())
        }
        Server.disconnect(ctx)
        MockOndaServer("0.1.12").use { old ->
            connect(old)
            assertFalse(Server.canShowProblems())
            assertFalse(runBlocking { Server.loadProblems() })
            runBlocking { Server.status() }
            assertTrue("an older server isn't asked", old.called("ondaProblems").isEmpty())
            assertTrue(Server.problems.value.isEmpty())
        }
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
            assertTrue(Server.canScanAndRename())
            assertFalse(Server.canRenameLater()) // 0.1.4 renames one by one, while Onda waits
            assertFalse(Server.canWriteTags()) // and lists the whole Drive again for each file to write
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

    private fun aNewerServerRenamesInTheBackground() {
        MockOndaServer("0.1.5").use { s ->
            var queued = 0
            s.answer = { method, q ->
                when (method) {
                    "ondaRename" -> if (q["queue"] == "1") { queued++; s.ok(""","scanStatus":{"ondaRenaming":$queued}""") } else null
                    // The server works through the queue: one fewer each time it's asked; one of them was taken meanwhile.
                    "getScanStatus" -> { if (queued > 0) queued--; s.ok(""","scanStatus":{"scanning":false,"count":3,"ondaRenaming":$queued,"ondaRenameFailed":1}""") }
                    // Read again afterwards: two have their new name, the third kept its old one (taken).
                    "search3" -> if (q["songOffset"] == "0") s.ok(""","searchResult3":{"song":[""" +
                        """{"id":"a","title":"Glass","artist":"Dunes","path":"Music/Dunes - Glass.mp3"},""" +
                        """{"id":"b","title":"Late","artist":"Arrival","path":"Music/Arrival - Late.mp3"},""" +
                        """{"id":"c","title":"Taken","artist":"Arrival","path":"Music/03.mp3"}]}""") else s.ok(""","searchResult3":{"song":[]}""")
                    else -> null
                }
            }
            connect(s)
            assertTrue(Server.canRenameLater())
            RenameJob.pollMs = 100
            RenameJob.start(ctx, listOf(
                io.github.realkhfan.onda.core.FileNames.Rename("srv:a", "01.mp3", "Dunes - Glass.mp3"),
                io.github.realkhfan.onda.core.FileNames.Rename("srv:b", "02.mp3", "Arrival - Late.mp3"),
                io.github.realkhfan.onda.core.FileNames.Rename("srv:c", "03.mp3", "Arrival - Taken.mp3"),
            ), undoing = false)
            assertTrue(RenameJob.state.value.running)
            var sawServerWorking = false
            waitFor("renamed on the server") {
                sawServerWorking = sawServerWorking || RenameJob.state.value.onServer in 1..2
                !RenameJob.state.value.running
            }
            assertTrue(sawServerWorking)
            assertEquals(listOf("1", "1", "1"), s.called("ondaRename").map { it["queue"] }) // all handed over at once, none waited for
            assertEquals("Renamed 2 files. 1 couldn't be renamed and kept their names.", RenameJob.state.value.message)
            // User (23 Dec): a failed rename goes into the freeze or crash report too.
            assertTrue(Watchdog.recorded().orEmpty().contains("Renaming files: 1 not renamed"))
            assertEquals(listOf("srv:a", "srv:b"), RenameJob.state.value.undo.map { it.id }) // undo only what was renamed
        }
    }

    private fun theNewestServerWritesInTheBackground() {
        MockOndaServer("0.1.6").use { s ->
            var queued = 0
            var written = false
            var fromElsewhere = 0
            s.answer = { method, q ->
                when (method) {
                    "ondaWriteTags" -> { queued++; s.ok(""","scanStatus":{"ondaWriting":$queued}""") }
                    // One fewer each time it's asked; then two more someone asked for elsewhere (the PC), seen by watch().
                    "getScanStatus" -> {
                        if (queued > 0) { queued--; if (queued == 0) written = true } else if (fromElsewhere > 0) fromElsewhere--
                        s.ok(""","scanStatus":{"scanning":false,"count":3,"ondaWriting":${queued + fromElsewhere},"ondaWriteFailed":1}""")
                    }
                    // Afterwards two files say what was asked; the third couldn't be written and kept its details.
                    "search3" -> if (q["songOffset"] == "0") s.ok(""","searchResult3":{"song":[""" +
                        """{"id":"a","title":"${if (written) "Glass (Live)" else "Glass"}","artist":"Dunes","album":"Sand"},""" +
                        """{"id":"b","title":"Late","artist":"${if (written) "Arrival" else "arrival"}","album":"Unknown album"},""" +
                        """{"id":"c","title":"Taken","artist":"Arrival","album":"Old"}]}""") else s.ok(""","searchResult3":{"song":[]}""")
                    else -> null
                }
            }
            connect(s)
            assertTrue(Server.canWriteTags())
            WriteJob.pollMs = 100
            fun t(id: String, title: String, artist: String, album: String) =
                io.github.realkhfan.onda.core.Track(id, "", title, artist, album, artist, 0, 0, "", null)
            WriteJob.start(listOf(
                io.github.realkhfan.onda.core.SpotifyImport.Details(t("srv:a", "Glass", "Dunes", "Sand"), "Glass (Live)", "Dunes", "Sand"),
                io.github.realkhfan.onda.core.SpotifyImport.Details(t("srv:b", "Late", "arrival", "Unknown album"), "Late", "Arrival", "Unknown album"),
                io.github.realkhfan.onda.core.SpotifyImport.Details(t("srv:c", "Taken", "Arrival", "Old"), "Taken", "Arrival", "New"),
            ))
            assertTrue(WriteJob.state.value.running)
            var sawServerWorking = false
            waitFor("written on the server") {
                sawServerWorking = sawServerWorking || WriteJob.state.value.onServer in 1..2
                !WriteJob.state.value.running
            }
            assertTrue(sawServerWorking)
            assertEquals(3, s.called("ondaWriteTags").size) // all handed over at once
            assertEquals("", s.called("ondaWriteTags")[1]["album"]) // "Unknown album" is never written
            assertEquals("Wrote your edits into 2 files. 1 couldn't be written and kept their details; they show here again.", WriteJob.state.value.message)
            assertTrue(Watchdog.recorded().orEmpty().contains("Writing your edits: 1 not written"))

            // Writes the server still works through (Onda was closed, or the PC asked): shown until they're done.
            fromElsewhere = 2
            WriteJob.watch()
            waitFor("seen") { WriteJob.state.value.running }
            waitFor("done there") { !WriteJob.state.value.running }
            assertEquals("Onda Server has written your edits into your Drive files.", WriteJob.state.value.message)
        }
    }

    /** 0.1.17 (backlog 27): the server names the songs still queued, so each one written or renamed leaves the list at once. */
    private fun eachDoneSongLeavesTheList() {
        MockOndaServer("0.1.17").use { s ->
            val queue = java.util.concurrent.CopyOnWriteArrayList<String>()
            s.answer = { method, q ->
                when (method) {
                    "ondaWriteTags", "ondaRename" -> org.json.JSONArray(q.getValue("items")).let { a ->
                        (0 until a.length()).forEach { queue += a.getJSONObject(it).getString("id") }
                        s.ok(""","scanStatus":{"ondaWriting":${queue.size},"ondaRenaming":${queue.size}},"ondaRefused":[]""")
                    }
                    // One done each time it's asked, the first in line first.
                    "getScanStatus" -> {
                        if (queue.isNotEmpty()) queue.removeAt(0)
                        val ids = queue.joinToString(",") { "\"$it\"" }
                        s.ok(""","scanStatus":{"scanning":false,"count":3,"ondaWriting":${queue.size},"ondaRenaming":${queue.size},""" +
                            """"ondaWritingIds":[$ids],"ondaRenamingIds":[$ids]}""")
                    }
                    else -> null
                }
            }
            connect(s)
            fun t(id: String) = io.github.realkhfan.onda.core.Track(id, "", "Song $id", "Dunes", "Sand", "Dunes", 0, 0, "", null)
            WriteJob.pollMs = 100
            val seen = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
            WriteJob.start(listOf("a", "b", "c").map { io.github.realkhfan.onda.core.SpotifyImport.Details(t("srv:$it"), "New $it", "Dunes", "Sand") })
            waitFor("written one by one") {
                WriteJob.state.value.let { st -> if (st.running && (seen.isEmpty() || seen.last() != st.finished)) seen += st.finished; !st.running }
            }
            assertTrue("seen: $seen", seen.contains(setOf("srv:a")) && seen.contains(setOf("srv:a", "srv:b")))
            queue.clear(); seen.clear()
            RenameJob.pollMs = 100
            RenameJob.start(ctx, listOf("a", "b").map { io.github.realkhfan.onda.core.FileNames.Rename("srv:$it", "0$it.mp3", "Dunes - $it.mp3") }, undoing = false)
            waitFor("renamed one by one") {
                RenameJob.state.value.let { st -> if (st.running && (seen.isEmpty() || seen.last() != st.finished)) seen += st.finished; !st.running }
            }
            assertTrue("seen: $seen", seen.contains(setOf("srv:a")))
        }
    }

    private fun listsGoAsAFewRequestsWithTheirCovers() {
        val dir = java.nio.file.Files.createTempDirectory("lists").toFile()
        Overrides.load(dir)
        val picture = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + "made-up cover".toByteArray()
        val cover = Overrides.saveOwnCover(picture)!!
        MockOndaServer("0.1.7").use { s ->
            var queued = 0
            val items = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
            s.answer = { method, q ->
                when (method) {
                    "ondaPutCover" -> s.ok(""","ondaCover":"${"cd".repeat(32)}"""")
                    "ondaWriteTags", "ondaRename" -> org.json.JSONArray(q.getValue("items")).let { a ->
                        (0 until a.length()).forEach { items += a.getJSONObject(it) }
                        queued += a.length()
                        s.ok(""","scanStatus":{"ondaWriting":$queued,"ondaRenaming":$queued},"ondaRefused":[{"id":"x2","message":"No."}]""")
                    }
                    "getScanStatus" -> { queued = 0; s.ok(""","scanStatus":{"scanning":false,"count":1,"ondaWriting":0,"ondaRenaming":0}""") }
                    else -> null
                }
            }
            connect(s)
            assertTrue(Server.canSendLists())
            WriteJob.pollMs = 100
            fun t(id: String) = io.github.realkhfan.onda.core.Track(id, "", "Song $id", "Dunes", "Sand", "Dunes", 0, 0, "", null)
            val plan = (1..300).map { io.github.realkhfan.onda.core.SpotifyImport.Details(t("srv:x$it"), "Song $it", "Dunes", "Sand", if (it == 7) cover else null) }
            WriteJob.start(plan)
            waitFor("handed over") { !WriteJob.state.value.running }
            assertEquals(2, s.called("ondaWriteTags").size) // 300 files, two lists
            assertEquals(listOf(picture.size.toString()), s.called("ondaPutCover").map { it["_bytes"] }) // the one picture, once
            val seventh = items.first { it.getString("id") == "x7" }
            assertEquals("cd".repeat(32) to cover, seventh.getString("cover") to seventh.getString("coverFrom"))
            assertTrue(items.none { it.getString("id") == "x8" && it.has("cover") })
            items.clear()
            RenameJob.pollMs = 100
            RenameJob.start(ctx, listOf(io.github.realkhfan.onda.core.FileNames.Rename("srv:a", "01.mp3", "Dunes - Glass.mp3"),
                io.github.realkhfan.onda.core.FileNames.Rename("srv:b", "02.mp3", "Dunes - Late.mp3")), undoing = false)
            waitFor("renames handed over") { !RenameJob.state.value.running }
            assertEquals(1, s.called("ondaRename").size)
            assertEquals(listOf("a" to "Dunes - Glass.mp3", "b" to "Dunes - Late.mp3"), items.map { it.getString("id") to it.getString("name") })
        }
        dir.deleteRecursively()
    }

    private fun driveSongsBringLoudnessLyricsAndWhatTheyAre() {
        MockOndaServer("0.1.7").use { s ->
            var listening = 0
            s.answer = { method, q ->
                when (method) {
                    "search3" -> if (q["songOffset"] == "0") s.ok(""","searchResult3":{"song":[""" +
                        """{"id":"a","title":"Track 01","artist":"Music","path":"Music/Track 01.mp3","parent":"tim","replayGain":{"trackGain":-6.5,"trackPeak":0.98},""" +
                        """"ondaLyrics":true,"ondaTagless":true${if (listening == 0 && s.called("ondaIdentify").isNotEmpty()) ""","ondaIdentified":{"title":"Glass Harbour","artist":"Dune Choir","album":"Harbour","score":0.93}""" else ""}}]}""")
                        else s.ok(""","searchResult3":{"song":[]}""")
                    "getLyricsBySongId" -> s.ok(""","lyricsList":{"structuredLyrics":[{"synced":true,"line":[{"start":1000,"value":"Paper boats"},{"start":4500,"value":"Counting tiles"}]}]}""")
                    "ondaIdentify" -> if (q["key"] == null) s.failed("Add your AcoustID key in Onda first.") else { listening = 1; s.ok(""","scanStatus":{"ondaIdentifying":1},"ondaRefused":[]""") }
                    "getScanStatus" -> { if (listening > 0) listening--; s.ok(""","scanStatus":{"scanning":false,"count":1,"ondaIdentifying":$listening}""") }
                    else -> null
                }
            }
            connect(s)
            // Even loudness: the server's measurement, nothing measured on the phone.
            assertEquals(io.github.realkhfan.onda.core.R128.gainDb(-18 - -6.5, 0.98), Loudness.gainDb("srv:a", emptyList()), 0.001)
            // Lyrics the song brings, before LRCLIB's.
            assertEquals(listOf(1000L to "Paper boats", 4500L to "Counting tiles"), runBlocking { Server.ownLyrics("srv:a") }!!.synced.map { it.timeMs to it.text })
            assertEquals(null, runBlocking { Server.ownLyrics("srv:nope") })
            // Told by its sound: without a key the server says why; with one, the answer comes with the list.
            assertEquals(listOf("a"), Subsonic.toIdentify(Server.songs.value, "tim", emptySet(), Server.PREFIX).map { it.id })
            IdentifyJob.pollMs = 100
            IdentifyJob.start(listOf("srv:a"), "")
            waitFor("refused") { IdentifyJob.state.value.message != null }
            assertEquals("Add your AcoustID key in Onda first.", IdentifyJob.state.value.message)
            IdentifyJob.start(listOf("srv:a"), "k3y")
            waitFor("told") { !IdentifyJob.state.value.running && Server.songs.value.firstOrNull()?.identified != null }
            val shown = Server.toTracks(Server.songs.value, Server.config.value, 0)
            assertEquals(listOf("Dune Choir" to "Glass Harbour"), Subsonic.identified(shown, Server.songs.value, Server.PREFIX).map { it.artist to it.title })
        }
    }

    /** 0.1.11: the page knows whether the server keeps a key, answers show during the round, and Stop ends it. */
    private fun identifyKnowsTheKeyShowsAnswersAsTheyComeAndStops() {
        MockOndaServer("0.1.11").use { s ->
            var listening = 0
            var keyKept = false
            s.answer = { method, q ->
                when (method) {
                    "search3" -> if (q["songOffset"] == "0") s.ok(""","searchResult3":{"song":[""" + (1..3).joinToString(",") { i ->
                        """{"id":"s$i","title":"Track 0$i","artist":"Music","parent":"tim"${if (i == 1 && listening < 5 && s.called("ondaIdentify").isNotEmpty()) ""","ondaIdentified":{"none":true}""" else ""}}"""
                    } + "]}") else s.ok(""","searchResult3":{"song":[]}""")
                    "ondaIdentify" -> when {
                        q["stop"] == "1" -> { listening = 0; s.ok(""","scanStatus":{"ondaIdentifying":0},"ondaRefused":[]""") }
                        q["key"] == null && !keyKept -> s.failed("Add your AcoustID key in Onda first.")
                        else -> { keyKept = true; listening = 100; s.ok(""","scanStatus":{"ondaIdentifying":100},"ondaRefused":[]""") }
                    }
                    "getScanStatus" -> { if (listening > 0) listening--; s.ok(""","scanStatus":{"scanning":false,"count":3,"ondaIdentifying":$listening,"ondaAcoustidKey":$keyKept}""") }
                    else -> null
                }
            }
            connect(s)
            IdentifyJob.watch()
            waitFor("asked about the key") { IdentifyJob.keyKept.value == false }
            IdentifyJob.pollMs = 100
            IdentifyJob.refreshMs = 0 // the list is read again on every look, so answers show as they come
            IdentifyJob.start(listOf("srv:s1", "srv:s2", "srv:s3"), "k3y")
            waitFor("the key is kept") { IdentifyJob.keyKept.value == true }
            waitFor("an answer during the round") { IdentifyJob.state.value.running && Server.songs.value.any { it.identified?.none == true } }
            IdentifyJob.stop()
            waitFor("stopped") { !IdentifyJob.state.value.running }
            assertEquals("1", s.called("ondaIdentify").last()["stop"])
            assertEquals("Stopped. What AcoustID found so far is below.", IdentifyJob.state.value.message)
            IdentifyJob.refreshMs = 120_000L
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
