package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.LinkSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors

class ProtonTest {
    /** A stand-in for Proton's Drive tool: answers like it does (JSON lists, downloads into a folder, "login first"). */
    private fun fakeCli(): File {
        val dir = Files.createTempDirectory("proton-cli").toFile()
        val f = File(dir, "proton-drive")
        f.writeText("""
            #!/bin/sh
            n() { printf '{"uid":"%s","name":{"ok":true,"value":"%s"},"type":"%s","activeRevision":{"claimedSize":%s}}' "${'$'}1" "${'$'}2" "${'$'}3" "${'$'}4"; }
            case "${'$'}1 ${'$'}2" in
              "filesystem list")
                case "${'$'}3" in
                  /my-files) printf '[\n'; n v~1 Music folder 0; printf '\n]\n' ;;
                  /my-files/Music) printf '[\n'; n v~2 "Night Kites" folder 0; printf ',\n'; n v~3 "Dunes - Glass.mp3" file 1000; printf ',\n'; n v~4 cover.jpg file 50
                    printf ',\n{"uid":"v~9","name":{"ok":false,"error":{}},"type":"file"}\n]\n' ;;
                  "/my-files/Music/Night Kites") printf '[\n'; n v~5 Sombrero folder 0; printf '\n]\n' ;;
                  "/my-files/Music/Night Kites/Sombrero") printf '[\n'; n v~6 "01 Sombrero.flac" file 2000; printf '\n]\n' ;;
                  /my-files/Out) echo "You need to login first" >&2; exit 1 ;;
                  *) echo "Node not found" >&2; exit 1 ;;
                esac ;;
              "filesystem download") printf 'fLaC-song-bytes' > "${'$'}4/$(basename "${'$'}3")" ;;
              "filesystem rename") printf '%s -> %s\n' "${'$'}3" "${'$'}4" >> "$(dirname "${'$'}0")/renames.log" ;;
              *) echo "Unknown command" >&2; exit 1 ;;
            esac
        """.trimIndent() + "\n")
        f.setExecutable(true)
        return f
    }

    @Test fun songsAreListedByNameAndDownloadedWhenTheyPlay() {
        val cli = fakeCli()
        val songs = Proton.scan(cli, listOf("/my-files/Music"))
        // Folders inside the chosen one too; only audio files; a name the tool couldn't read is left out.
        assertEquals(listOf("Dunes - Glass.mp3", "Night Kites/Sombrero/01 Sombrero.flac"), songs.map { it.rel })
        val glass = Proton.track(songs[0])
        assertEquals(listOf("Glass", "Dunes", ""), listOf(glass.title, glass.artist, glass.album))
        val sombrero = Proton.track(songs[1])
        assertEquals(listOf("Sombrero", "Night Kites", "Sombrero", "1"), listOf(sombrero.title, sombrero.artist, sombrero.album, sombrero.trackNo.toString()))
        assertEquals("proton:v~6", sombrero.id)

        val id = Proton.PREFIX + songs[1].uid
        try {
            val f = Proton.fetch(cli, songs[1])
            assertEquals("fLaC-song-bytes", f.readText())
            assertTrue(SongCache.has(id)) // kept: it plays without the internet next time
            assertEquals(f, Proton.fetch(File("/nonexistent"), songs[1])) // and isn't downloaded again
        } finally { SongCache.get(id)?.delete() }
    }

    @Test fun signedOutIsToldApartFromOtherProblems() {
        val cli = fakeCli()
        val out = runCatching { Proton.list(cli, "/my-files/Out") }.exceptionOrNull() as Proton.Failed
        assertTrue(out.signedOut)
        val missing = runCatching { Proton.list(cli, "/my-files/Nope") }.exceptionOrNull() as Proton.Failed
        assertEquals(false, missing.signedOut)
        assertEquals("Node not found", missing.message)
    }

    @Test fun namesWithoutADashTakeTheArtistFromTheFolders() {
        fun t(rel: String) = Proton.track(Proton.Song("u", "/my-files/x/$rel", rel, 0)).let { listOf(it.title, it.artist, it.album, it.trackNo.toString()) }
        assertEquals(listOf("Tides", "Lumen Trio", "Blue", "3"), t("Lumen Trio/Blue/03 - Tides.mp3"))
        assertEquals(listOf("Tides", "Lumen Trio", "", "0"), t("Lumen Trio/Tides.mp3")) // one folder: the artist's
        assertEquals(listOf("2026!", "Unknown artist", "", "0"), t("2026!.mp3")) // a number that's the title stays
        assertEquals(listOf("Glass", "Dunes", "Singles", "0"), t("Singles/Dunes - Glass.m4a"))
    }

    @Test fun withOndaServerEachSongShowsOnceAndThisPcsDriveIsTheFallback() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        fun waitFor(what: String, check: () -> Boolean) {
            val until = System.currentTimeMillis() + 10_000
            while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
        }
        // A stand-in Onda Server with one song: "Glass" by Dunes (this PC's Drive folder has it too, plus "Sombrero").
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda"$body}}"""
        http.createContext("/rest/") { ex ->
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> if ("songOffset=0" in ex.requestURI.rawQuery)
                    ok(""","searchResult3":{"song":[{"id":"s1","title":"Glass","artist":"Dunes","album":"Singles","duration":200}]}""")
                    else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                else -> ok("")
            }.toByteArray()
            // Said to be JSON, as a real server does: the song cache never keeps an answer like this as the song (it did when the
            // copy made while it streamed was done before the fallback was asked for).
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        val cli = fakeCli()
        SongCache.get("srv:s1")?.delete() // kept by an earlier run: it would play from there
        try {
            onUi { s.setProtonCli(cli.path).join(); s.addProtonFolder("/my-files/Music").join() }
            waitFor("Drive listed") { s.proton.songs.size == 2 && !s.protonBusy }
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("server synced") { s.serverSongs.size == 1 && s.serverIsOnda && !s.syncing }

            // Each song once: Glass from the server, Sombrero only from this PC's Drive.
            val lib = onUi { s.library }.filter { it.title in setOf("Glass", "Sombrero") }
            assertEquals(listOf("srv:s1", "proton:v~6"), lib.map { it.id }.sorted().reversed())
            assertEquals(listOf("Glass", "Sombrero"), onUi { s.driveLibrary }.map { it.title })
            assertEquals(1, onUi { s.driveOnlyHere }) // Sombrero: the page says the phone won't list it

            // The server answers: Glass streams from it. It doesn't: this PC fetches Glass from Drive itself.
            val glass = onUi { s.item(s.library.first { it.id == "srv:s1" }) }
            assertTrue(runBlocking { s.resolve(glass) }.uri.startsWith("http://127.0.0.1"))
            http.stop(0)
            s.serverSeen = 0L to true
            val fallback = runBlocking { s.resolve(glass) }.uri
            assertTrue(fallback, fallback.startsWith("file:"))
            assertEquals("fLaC-song-bytes", File(java.net.URI(fallback)).readText())

            // Settings shows the server's page, not a quality choice it wouldn't apply.
            @OptIn(ExperimentalTestApi::class)
            runComposeUiTest {
                setContent { MusicServerSettings(s) }
                onNodeWithText("Open the server page").assertIsDisplayed()
                onNodeWithText("Streaming quality").assertDoesNotExist()
            }
            // Known at the next start before any sync, and forgotten with the server.
            assertTrue(onUi { AppState(CoroutineScope(ui)) }.serverIsOnda)
            onUi { s.disconnect() }
            assertFalse(File(Store.data, "server-onda").exists())
            assertFalse(onUi { AppState(CoroutineScope(ui)) }.serverIsOnda)
        } finally {
            http.stop(0)
            onUi { s.disconnect(); s.removeProtonFolder("/my-files/Music").join() }
            SongCache.get("proton:v~3")?.delete()
        }
    }

    @Test fun theSameDriveFileIsOneSongWhateverTheNamesSay() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        fun waitFor(what: String, check: () -> Boolean) {
            val until = System.currentTimeMillis() + 10_000
            while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
        }
        // The server read the tags ("Glass (Live)" by The Dune Collective); this PC named the same file "Glass" by Dunes.
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda"$body}}"""
        http.createContext("/rest/") { ex ->
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> if ("songOffset=0" in ex.requestURI.rawQuery) ok(""","searchResult3":{"song":[
                    {"id":"s3","title":"Glass (Live)","artist":"The Dune Collective","duration":200,"ondaDriveId":"v~3"},
                    {"id":"s6","title":"Sombrero","artist":"Night Kites","duration":200,"ondaDriveId":"v~6"}]}""")
                    else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                else -> ok("")
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        try {
            onUi { s.setProtonCli(fakeCli().path).join(); s.addProtonFolder("/my-files/Music").join() }
            waitFor("Drive listed") { s.proton.songs.size == 2 && !s.protonBusy }
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("server synced") { s.serverSongs.size == 2 && s.serverIsOnda && !s.syncing }
            assertEquals(listOf("v~3", "v~6"), Store.serverSongs().map { it.driveId }) // kept for the next start

            val ids = onUi { s.library }.map { it.id }.filter { it.startsWith("srv:") || it.startsWith("proton:") }.sorted()
            assertEquals(listOf("srv:s3", "srv:s6"), ids)
            assertEquals(listOf("Glass (Live)", "Sombrero"), onUi { s.driveLibrary }.map { it.title }.sorted())
            assertEquals(0, onUi { s.driveOnlyHere }) // the same Drive files: the phone lists exactly these

            // Liked twice: once as this PC's own Drive copy (a name from the phone landed there), once as the server's. One row, the server's.
            fun unlike() = onUi { s.collection.liked.filter { it == "proton:v~3" || it == "srv:s3" }.forEach(s::toggleLike) }
            unlike()
            onUi { s.toggleLike("proton:v~3"); s.toggleLike("srv:s3"); s.healMissing() }
            assertEquals(listOf("srv:s3"), onUi { s.collection.liked.filter { it == "proton:v~3" || it == "srv:s3" } })
            // And a name arriving from the phone lands on the server's copy, not on this PC's fallback copy.
            val lib = onUi { LinkSync.Library(s.byId.values.toList(), s.rawTracks, emptyMap()) }
            assertEquals("srv:s6", lib.id(LinkSync.Song(null, "Sombrero", "Night Kites")))
            unlike()

            // With the server gone, the PC plays that very file from Drive itself.
            http.stop(0)
            s.serverSeen = 0L to true
            val glass = onUi { s.item(s.library.first { it.id == "srv:s3" }) }
            assertEquals("fLaC-song-bytes", File(java.net.URI(runBlocking { s.resolve(glass) }.uri)).readText())
        } finally {
            http.stop(0)
            onUi { s.disconnect(); s.removeProtonFolder("/my-files/Music").join() }
            SongCache.get("proton:v~3")?.delete()
        }
    }

    /**
     * The user's leftover "(2)" copies: this PC's own Drive list held files gone from Drive, shown next to the server's songs
     * (as duplicates once edited alike). Files in the trash are never listed, and with Onda Server a list this PC can't refresh
     * (signed out) isn't shown.
     */
    @Test fun leftoversOfThisPcsOwnDriveListDontShow() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        fun waitFor(what: String, check: () -> Boolean) {
            val until = System.currentTimeMillis() + 10_000
            while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
        }
        val dir = Files.createTempDirectory("proton-cli2").toFile()
        val cli = File(dir, "proton-drive")
        cli.writeText("""
            #!/bin/sh
            n() { printf '{"uid":"%s","name":{"ok":true,"value":"%s"},"type":"file","activeRevision":{"claimedSize":10}%s}' "${'$'}1" "${'$'}2" "${'$'}3"; }
            case "${'$'}1 ${'$'}2" in
              "filesystem list")
                [ -f "$(dirname "${'$'}0")/out" ] && { echo "You need to login first" >&2; exit 1; }
                case "${'$'}3" in
                  /my-files) printf '[]
' ;;
                  /my-files/Music) printf '[
'; n v~1 "kxttn - hex.m4a" ""; printf ',
'; n v~2 "kxttn - hex demo.m4a" ""
                    printf ',
'; n v~3 "kxttn - gone.m4a" ',"trashTime":"2026-12-14T10:00:00.000Z"'
                    printf ',
'; n v~4 "UNDERGROUND DRIFT - KXTTN - HEX (Music Video).m4a" ""; printf '
]
' ;;
                  *) echo "Node not found" >&2; exit 1 ;;
                esac ;;
              "auth logout") touch "$(dirname "${'$'}0")/out" ;;
              *) echo "Unknown command" >&2; exit 1 ;;
            esac
        """.trimIndent() + "\n")
        cli.setExecutable(true)
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda"$body}}"""
        http.createContext("/rest/") { ex ->
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> if ("songOffset=0" in ex.requestURI.rawQuery) ok(""","searchResult3":{"song":[
                    {"id":"s1","title":"hex","artist":"kxttn","duration":200,"ondaDriveId":"v~1"}]}""")
                    else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                else -> ok("")
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        http.start()
        // An edit left by a run that stopped halfway would hide the song from the start.
        if (io.github.realkhfan.onda.data.Overrides.meta.value.containsKey("proton:v~4")) io.github.realkhfan.onda.data.Overrides.restore("proton:v~4")
        val s = onUi { AppState(CoroutineScope(ui)) }
        try {
            onUi { s.setProtonCli(cli.path).join(); s.addProtonFolder("/my-files/Music").join() }
            waitFor("Drive listed") { s.proton.songs.isNotEmpty() && !s.protonBusy }
            assertEquals(listOf("v~1", "v~2", "v~4"), s.proton.songs.map { it.uid }.sorted()) // the trashed file isn't listed
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("server synced") { s.serverSongs.size == 1 && s.serverIsOnda && !s.syncing }
            fun drive() = onUi { s.library }.map { it.id }.filter { it.startsWith("srv:") || it.startsWith("proton:") }.sorted()
            // Signed in: the file the server doesn't list is really in this PC's Drive folder, so it shows.
            assertEquals(listOf("proton:v~2", "proton:v~4", "srv:s1"), drive())
            // One listed under another name (Proton's tool kept a name from before the server renamed it), edited to the server
            // song's name: the same song, shown once.
            val old = onUi { Proton.track(s.proton.songs.first { it.uid == "v~4" }) }
            io.github.realkhfan.onda.data.Overrides.edit(old, "hex", "kxttn", "")
            try {
                // Edits are followed live once the window starts (start()); a new AppState reads them as they are.
                val again = onUi { AppState(CoroutineScope(ui)) }
                assertEquals(listOf("proton:v~2", "srv:s1"), onUi { again.library }.map { it.id }.filter { it.startsWith("srv:") || it.startsWith("proton:") }.sorted())
            } finally { io.github.realkhfan.onda.data.Overrides.restore(old.id) }
            // Signed out: this PC can't list its Drive again, so its old list isn't shown; the server's song stays.
            onUi { s.protonSignOut().join() }
            assertEquals(listOf("srv:s1"), drive())
            assertEquals(listOf("srv:s1"), onUi { s.driveLibrary }.map { it.id })
        } finally {
            http.stop(0)
            onUi { s.disconnect(); s.removeProtonFolder("/my-files/Music").join() }
        }
    }

    /**
     * Proton's tool lists from the names it kept and takes in Drive's changes while it lists, so a file renamed elsewhere shows
     * its old name once more (here: the first list says the old name). Sync now looks twice and gets the new one, without the
     * tool reading every name again (which took minutes and timed out).
     */
    @Test fun syncNowShowsARenameMadeElsewhere() {
        val dir = Files.createTempDirectory("proton-late").toFile()
        val cli = File(dir, "proton-drive").apply {
            writeText("""
                #!/bin/sh
                seen="${'$'}(dirname "${'$'}0")/seen"
                if [ -e "${'$'}seen" ]; then name="New Name.mp3"; else name="Old Name.mp3"; touch "${'$'}seen"; fi
                printf '[{"uid":"v~1","name":{"ok":true,"value":"%s"},"type":"file","activeRevision":{"claimedSize":10}}]\n' "${'$'}name"
            """.trimIndent() + "\n")
            setExecutable(true)
        }
        assertEquals(listOf("/my-files/Music/Old Name.mp3"), Proton.scan(cli, listOf("/my-files/Music")).map { it.path })
        File(dir, "seen").delete()
        assertEquals(listOf("/my-files/Music/New Name.mp3"), Proton.scan(cli, listOf("/my-files/Music"), twice = true).map { it.path })
    }

    @Test fun listAgeIsSaidPlainly() {
        val now = 10_000_000_000L
        assertEquals("just now", Proton.since(now - 20_000, now))
        assertEquals("5 min ago", Proton.since(now - 5 * 60_000, now))
        assertEquals("3 h ago", Proton.since(now - 3 * 3_600_000, now))
        assertEquals("4 days ago", Proton.since(now - 4 * 86_400_000L, now))
    }

    @Test fun thisPcsOwnDriveSongsAreRenamedWithItsTool() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        val s = onUi { AppState(CoroutineScope(ui)) }
        val cli = fakeCli()
        try {
            onUi { s.setProtonCli(cli.path).join(); s.addProtonFolder("/my-files/Music").join() }
            val until = System.currentTimeMillis() + 10_000
            while (s.proton.songs.size != 2 || s.protonBusy) { assertTrue(System.currentTimeMillis() < until); Thread.sleep(50) }
            // Named from its folders ("Night Kites/Sombrero/01 Sombrero.flac"): "Night Kites - Sombrero.flac"; the other one already fits.
            val plan = io.github.realkhfan.onda.core.FileNames.plan(onUi { s.ownDriveFiles })
            assertEquals(listOf("01 Sombrero.flac" to "Night Kites - Sombrero.flac"), plan.map { it.from to it.to })
            val r = onUi { s.renameFiles(plan) }
            assertEquals(listOf("/my-files/Music/Night Kites/Sombrero/01 Sombrero.flac -> Night Kites - Sombrero.flac"), File(cli.parentFile, "renames.log").readLines())
            assertEquals(listOf("proton:v~6"), r.moved.keys.toList()) // the same song (Drive keeps its id)
            assertEquals("/my-files/Music/Night Kites/Sombrero/Night Kites - Sombrero.flac", s.proton.songs.first { it.uid == "v~6" }.path)
            assertTrue(io.github.realkhfan.onda.core.FileNames.plan(onUi { s.ownDriveFiles }).isEmpty())
            // A name differing only in case goes through a temporary one (Drive may compare names without case).
            val again = Proton.rename(cli, s.proton.songs.first { it.uid == "v~6" }, "night kites - sombrero.flac")
            assertEquals("night kites - sombrero.flac", again.rel.substringAfterLast('/'))
            val steps = File(cli.parentFile, "renames.log").readLines().drop(1)
            assertEquals(2, steps.size)
            assertTrue(steps[0], steps[0].contains("-> .onda-"))
        } finally {
            onUi { s.removeProtonFolder("/my-files/Music").join() }
        }
    }
}
