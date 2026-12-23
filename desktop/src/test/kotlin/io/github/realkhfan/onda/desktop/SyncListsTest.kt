package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Overrides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** User (23 Dec): songs with a file here and a copy on Onda Server left their playlists with a sync, and came back with older details. */
class SyncListsTest {
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!check()) { assertTrue(System.currentTimeMillis() < until, what); Thread.sleep(50) }
    }
    private val problems = StringBuilder()
    private var why = "Couldn't write your details into Music/loose.mp3: it's a WebM or Matroska file inside"

    /** An Onda Server with [songs] (id, title, artist, seconds); it takes writes and never does them, with a reason. */
    private fun withServer(songs: () -> List<List<Any>>, test: (AppState) -> Unit) {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.19"$body}}"""
        http.createContext("/rest/") { ex ->
            val form = String(ex.requestBody.readBytes())
            val q = (ex.requestURI.rawQuery.split('&') + form.split('&')).filter { '=' in it }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> ok(""","searchResult3":{"song":[""" + (if (q["songOffset"] != "0") "" else songs().joinToString(",") { (id, title, artist, sec) ->
                    """{"id":"$id","title":"$title","artist":"$artist","album":"A","duration":$sec,"parent":"tim","path":"$id.mp3","ondaDriveId":"v~$id"}""" }) + "]}")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                "getScanStatus" -> ok(""","scanStatus":{"scanning":false,"count":1,"ondaWriting":0,"ondaWritingIds":[]}""")
                "ondaWriteTags" -> { problems.clear().append("""{"at":9000,"where":"write","what":"$why","user":"tim","detail":"","times":1}"""); ok(""","scanStatus":{"ondaWriting":1},"ondaRefused":[]""") }
                "ondaProblems" -> ok(""","ondaProblems":{"problem":[$problems]}""")
                else -> ok("")
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        val was = s.local
        try {
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("synced") { !s.syncing && s.serverSongs.size == songs().size && s.serverIsOnda }
            test(s)
        } finally {
            onUi { s.collection.playlists.filter { it.name.startsWith("Sync test") }.forEach { s.deletePlaylist(it.id) }; s.local = was; s.disconnect() }
            Overrides.twins = emptyMap()
            http.stop(0)
        }
    }

    private fun file(name: String, title: String, artist: String, sec: Int) =
        "file:/tmp/onda-test/$name.mp3".let { Track(it, it, title, artist, "A", artist, 0, sec * 1000L, "Music", null, "$name.mp3") }

    private val a = "a".repeat(20); private val b = "b".repeat(20); private val c = "c".repeat(20)

    /** The phone's side: what it holds after [s], sent back as it would (it only has the server's songs). */
    private fun phoneTurn(s: LinkSync.Snapshot, server: List<Track>): LinkSync.Snapshot {
        val lib = LinkSync.Library(server, server, emptyMap())
        fun back(l: List<LinkSync.Song>) = l.map(lib::id).distinct().mapNotNull(lib::song)
        return LinkSync.fromJson(LinkSync.toJson(s.copy(playlists = s.playlists.map { it.copy(songs = back(it.songs)) }, liked = back(s.liked))))
    }

    @Test fun listsKeepYourFilesThroughSyncsAndCopiesShareTheirEdit() =
        withServer({ listOf(listOf(a, "DREAM", "PR1SVX, PR1SVX", 143), listOf(b, "DREAM (Slowed)", "PR1SVX", 170), listOf(c, "New Galaxy", "JVLA", 120)) }) { s ->
            val dream = file("dream", "DREAM", "PR1SVX", 143); val galaxy = file("galaxy", "New Galaxy", "JVLA", 120)
            onUi { s.local = listOf(dream, galaxy) }
            assertEquals(mapOf("srv:$a" to dream.id, "srv:$c" to galaxy.id), onUi { s.hiddenCopies })
            val want = listOf(dream.id, "srv:$b", galaxy.id)
            val id = onUi { s.createPlaylist("Sync test", want) }
            val server = onUi { s.rawTracks.filter { it.id.startsWith("srv:") } }
            val known = HashMap<String, LinkSync.Song>()
            var base: LinkSync.Snapshot? = null
            repeat(3) { i ->
                onUi {
                    val mine = s.linkSnapshot(emptyMap(), known)
                    val merged = LinkSync.merge(base, phoneTurn(mine, server), mine)
                    s.applyLink(merged, known)
                    s.healMissing()
                    base = merged
                }
                assertEquals(want, onUi { s.collection.playlists.first { it.id == id }.trackIds }, "after sync ${i + 1}")
                assertEquals(emptyList(), onUi { s.inNoPlaylist }.map { it.title }, "after sync ${i + 1}")
            }
            // What 0.35.0 left behind: hidden copies in the list, one next to its file. Repaired by itself, nothing twice.
            onUi { s.setPlaylistForTest(id, listOf("srv:$a", "srv:$b", "srv:$c", dream.id)); s.healMissing() }
            assertEquals(want, onUi { s.collection.playlists.first { it.id == id }.trackIds })

            // The phone's edit of the copy (newer) shows on the file here; an older one doesn't come back.
            try {
                onUi { Overrides.edit(dream, "Dream", "PR1SVX", "Night") }
                val rawCopy = server.first { it.id == "srv:$a" }
                val now = System.currentTimeMillis()
                onUi { Overrides.fromSync(s.rawTracks, mapOf(LinkSync.fileKey(rawCopy) to LinkSync.Edit("DREAM old", "PR1SVX, PR1SVX", "A", null, 0, 1000),
                    LinkSync.fileKey(dream) to Overrides.meta.value.getValue(dream.id).let { LinkSync.Edit(it.title, it.artist, it.album, null, 0, now) })) }
                assertEquals("Dream", Overrides.meta.value["srv:$a"]?.title)
                assertEquals("Dream", Overrides.meta.value[dream.id]?.title)
            } finally { onUi { Overrides.restore(dream.id); Overrides.restore("srv:$a") } }

            // A sync that takes songs out can be undone.
            val before = Link.lists.entries().size
            onUi { s.linkSnapshot(emptyMap(), known).let { m -> s.applyLink(m.copy(playlists = m.playlists.map { if (it.id == id) it.copy(songs = it.songs.take(1)) else it }), known) } }
            assertEquals(listOf(dream.id), onUi { s.collection.playlists.first { it.id == id }.trackIds })
            val kept = Link.lists.entries().first()
            assertTrue(Link.lists.entries().size > before || before == io.github.realkhfan.onda.data.ListHistory.KEEP)
            assertEquals(2, kept.left)
            onUi { s.restoreLists(Link.lists.read(kept)!!) }
            assertEquals(want, onUi { s.collection.playlists.first { it.id == id }.trackIds })
        }

    /** User (23 Dec): "DREAM (Slowed)" couldn't be fetched from the PC: the list held a song this PC didn't have any more. */
    @Test fun anEntryWhoseSongIsGoneBecomesTheSongOfToday() {
        var songs = listOf(listOf(a, "DREAM (Slowed)", "PR1SVX, PR1SVX", 170), listOf(c, "New Galaxy", "JVLA", 120))
        withServer({ songs }) { s ->
            val id = onUi { s.createPlaylist("Sync test gone", listOf("srv:$a", "srv:$c")) }
            val known = HashMap<String, LinkSync.Song>()
            onUi { s.applyLink(s.linkSnapshot(emptyMap(), known), known) }
            Link.rememberForTest(known)
            songs = listOf(listOf(b, "DREAM (Slowed)", "PR1SVX", 170), listOf(c, "New Galaxy", "JVLA", 120)) // uploaded again: another file to Drive
            onUi { s.sync() }
            waitFor("listed again") { !s.syncing && s.serverSongs.any { it.id == b } }
            onUi { s.healMissing() }
            assertEquals(listOf("srv:$b", "srv:$c"), onUi { s.collection.playlists.first { it.id == id }.trackIds })
            songs = listOf(listOf(c, "New Galaxy", "JVLA", 120))
            onUi { Link.rememberForTest(HashMap<String, LinkSync.Song>().also { s.linkSnapshot(emptyMap(), it) }); s.sync() }
            waitFor("listed without it") { !s.syncing && s.serverSongs.size == 1 }
            onUi { s.healMissing() }
            // Gone for good: a greyed row that says what it was, on both devices, instead of one the phone asks for in vain.
            val left = onUi { s.playlistTracks(id) }
            assertEquals(listOf("DREAM (Slowed)", "New Galaxy"), left.map { it.title })
            assertTrue(LinkSync.isMissing(left[0].id))
        }
    }

    /** User (23 Dec): "Writing your edits: 1 not done: FREAKY", without a reason. */
    @Test fun aWriteThatFailsSaysWhy() {
        val notes = java.nio.file.Files.createTempFile("onda-notes", ".txt").toFile().also { it.delete() }
        val was = Report.file; Report.file = notes
        try {
            withServer({ listOf(listOf(a, "freaky", "Someone", 100)) }) { s ->
                s.serverPollMs = 50
                val t = onUi { s.library.first { it.id == "srv:$a" } }
                try {
                    onUi { Overrides.edit(t, "FREAKY", "Someone", "A") }
                    val r = onUi { s.writeTags(s.toWrite.filter { it.from.id == t.id }) }
                    assertEquals(listOf("freaky"), r.failed)
                    assertTrue(s.writeNote.orEmpty().contains("WebM"), "${s.writeNote}")
                    assertTrue(notes.readText().contains("Writing your edits: Couldn't write your details into Music/loose.mp3: it's a WebM"))
                } finally { onUi { Overrides.restore(t.id) } }
            }
        } finally { Report.file = was; notes.delete() }
    }
}
