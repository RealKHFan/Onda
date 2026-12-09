package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.FileNames
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** "Check Proton Drive now", renaming Drive files and the quality line, against a stand-in Onda Server. */
class OndaServerToolsTest {
    @Test fun checkingDriveRenamingFilesAndTheQualityLine() {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
        fun waitFor(what: String, check: () -> Boolean) {
            val until = System.currentTimeMillis() + 15_000
            while (!check()) { assertTrue(what, System.currentTimeMillis() < until); Thread.sleep(50) }
        }
        // tim's two songs, and anna's shared with him (not his to rename). A scan finds a third one of his.
        val statusCalls = AtomicInteger()
        var scanned = false
        val renamed = Collections.synchronizedList(ArrayList<String>())
        // What the server renamed (its list shows the new names); 0.1.5 queues them and does one each time it's asked how far it is.
        val names = java.util.concurrent.ConcurrentHashMap<String, String>()
        val queue = Collections.synchronizedList(ArrayList<Pair<String, String>>())
        var failedInQueue = 0
        // 0.1.6 writes details the same way: queued, one done each time it's asked; its list then shows them.
        val details = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        val writes = Collections.synchronizedList(ArrayList<Pair<String, List<String>>>())
        fun song(id: String, title: String, artist: String, path: String, owner: String, suffix: String = "mp3", kbps: Int = 320): String {
            val now = names[id]?.let { n -> path.substringBeforeLast('/', "").let { if (it.isEmpty()) n else "$it/$n" } } ?: path
            val (t, a, al) = details[id] ?: listOf(title, artist, "A")
            return """{"id":"$id","title":"$t","artist":"$a","album":"$al","duration":200,"ondaDriveId":"v~$id","path":"$now","suffix":"$suffix","bitRate":$kbps,"parent":"$owner"}"""
        }
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var version = "0.1.4"
        val written = Collections.synchronizedList(ArrayList<String>())
        fun ok(body: String) = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"$version"$body}}"""
        fun failed(m: String) = """{"subsonic-response":{"status":"failed","version":"1.16.1","type":"onda","serverVersion":"$version","error":{"code":0,"message":"$m"}}}"""
        http.createContext("/rest/") { ex ->
            val q = ex.requestURI.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = when (ex.requestURI.path.removePrefix("/rest/")) {
                "search3" -> if (q["songOffset"] == "0") ok(""","searchResult3":{"song":[""" + listOfNotNull(
                    song("s1", "Bad example", "takayan", "takayan/Takayan - Bad Example.flac", "tim", "flac", 905),
                    song("s2", "Glass", "Dunes", "Dunes - Glass.mp3", "tim"),
                    song("s3", "Tides", "Lumen Trio", "Tides.mp3", "anna"),
                    if (scanned) song("s4", "Late", "Arrival", "Arrival - Late.mp3", "tim") else null,
                ).joinToString(",") + "]}") else ok(""","searchResult3":{"song":[]}""")
                "getPlaylists" -> ok(""","playlists":{"playlist":[]}""")
                // Still looking the first two times it's asked, then done (and the new song is listed).
                "getScanStatus" -> if (queue.isNotEmpty()) {
                    val (id, name) = queue.removeAt(0)
                    if ("(edit)" in name) failedInQueue++ else names[id] = name // a name taken meanwhile
                    ok(""","scanStatus":{"scanning":false,"count":4,"ondaRenaming":${queue.size},"ondaRenameFailed":$failedInQueue}""")
                } else if (writes.isNotEmpty()) {
                    val (id, d) = writes.removeAt(0)
                    if (id.isNotEmpty()) details[id] = d
                    ok(""","scanStatus":{"scanning":false,"count":4,"ondaWriting":${writes.size}}""")
                } else (statusCalls.incrementAndGet() >= 3).let { done -> scanned = done; ok(""","scanStatus":{"scanning":${!done},"count":${if (done) 4 else 3}}""") }
                "ondaRename" -> {
                    renamed += "${q["id"]}:${q["name"]}" + if (q["queue"] == "1") " (queued)" else ""
                    if (q["queue"] == "1") { queue += q.getValue("id") to q.getValue("name"); ok(""","scanStatus":{"ondaRenaming":${queue.size}}""") }
                    else { names[q.getValue("id")] = q.getValue("name"); ok(""","song":{}""") }
                }
                "ondaWriteTags" -> {
                    written += "${q["id"]}:${q["title"]}|${q["artist"]}|${q["album"]}"
                    writes += q.getValue("id") to listOf(q.getValue("title"), q.getValue("artist"), q.getValue("album").ifEmpty { "A" })
                    ok(""","scanStatus":{"ondaWriting":${writes.size}}""")
                }
                "startScan" -> if (version == "0.1.2") failed("startScan isn't supported by Onda Server.") else ok(""","scanStatus":{"scanning":true,"count":3}""")
                else -> ok("")
            }.toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.use { it.write(body) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        try {
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("server synced") { s.serverSongs.size == 3 && s.serverIsOnda && !s.syncing }

            // The quality line: what the server says of the original file.
            assertEquals("FLAC · 905 kbps", onUi { s.serverQuality("srv:s1") })
            assertEquals("MP3 · 320 kbps", onUi { s.serverQuality("srv:s2") })

            // "Check Proton Drive now": the server looks, Onda waits for it, then lists the songs again.
            onUi { s.scanServer() }
            waitFor("scan asked for") { s.serverScanning }
            waitFor("scan done and listed again") { !s.serverScanning && !s.syncing && s.serverSongs.size == 4 }
            assertTrue(statusCalls.get() >= 3)

            // Rename files: only tim's own Drive songs, named from their details (a name differing only in case too).
            val files = onUi { s.driveFiles }
            assertEquals(listOf("srv:s1", "srv:s2", "srv:s4"), files.map { it.id }.sorted())
            val plan = FileNames.plan(files)
            assertEquals(listOf("Takayan - Bad Example.flac" to "takayan - Bad example.flac"), plan.map { it.from to it.to })
            val r = onUi { s.renameFiles(plan) }
            assertEquals(listOf("s1:takayan - Bad example.flac"), renamed.toList())
            assertEquals(listOf(FileNames.Rename("srv:s1", "takayan - Bad example.flac", "Takayan - Bad Example.flac")), r.undo)
            assertTrue(r.failed.isEmpty())
            assertTrue("srv:s1" in r.moved)

            // 0.1.4 lists the whole Drive again for each file to write: its Drive songs aren't offered for writing.
            val glass = onUi { s.library.first { it.id == "srv:s2" } }
            io.github.realkhfan.onda.data.Overrides.edit(glass, "Glass (2024)", "Dunes", "Singles")
            assertEquals(emptyList<String>(), onUi { s.toWrite }.filter { it.from.id.startsWith("srv:") }.map { it.from.id })

            // 0.1.5: all renames are handed over at once; the server works through them while Onda only asks how far it is.
            waitFor("no sync running") { !s.syncing }
            version = "0.1.5"
            onUi { s.sync() }
            waitFor("newer server known") { s.serverVersion == "0.1.5" && !s.syncing }
            assertTrue(s.canRenameLater)
            s.serverPollMs = 300
            renamed.clear()
            val later = listOf(
                FileNames.Rename("srv:s2", "Dunes - Glass.mp3", "Dunes - Glass (live).mp3"),
                FileNames.Rename("srv:s4", "Arrival - Late.mp3", "Arrival - Late (edit).mp3"),
            )
            val job = CoroutineScope(ui).async { s.renameFiles(later) }
            var sawServerWorking = false
            waitFor("renamed on the server") { sawServerWorking = sawServerWorking || (s.renaming?.onServer ?: 0) > 0; job.isCompleted }
            assertTrue(sawServerWorking)
            val r2 = runBlocking { job.await() }
            assertEquals(listOf("s2:Dunes - Glass (live).mp3 (queued)", "s4:Arrival - Late (edit).mp3 (queued)"), renamed.toList())
            assertEquals(listOf("srv:s2"), r2.undo.map { it.id }) // only what the list shows renamed
            assertEquals(listOf("Arrival - Late.mp3"), r2.failed)
            assertEquals(null, s.renaming)
            assertEquals(null, s.renameNote)

            // 0.1.6: your edits go to the server at once, it writes them one after another, Onda shows how far it is.
            version = "0.1.6"
            onUi { s.sync() }
            waitFor("newest server known") { s.serverVersion == "0.1.6" && !s.syncing }
            assertTrue(s.canWriteTags)
            val toWrite = onUi { s.toWrite }.filter { it.from.id.startsWith("srv:") }
            assertEquals(listOf("srv:s2"), toWrite.map { it.from.id })
            val wj = CoroutineScope(ui).async { s.writeTags(toWrite) }
            var sawWriting = false
            waitFor("written on the server") { sawWriting = sawWriting || (s.writing?.onServer ?: 0) > 0; wj.isCompleted }
            assertTrue(sawWriting)
            val w = runBlocking { wj.await() }
            assertEquals(listOf("s2:Glass (2024)|Dunes|Singles"), written.toList())
            assertEquals(1, w.drive)
            assertTrue(w.failed.isEmpty())
            assertEquals(null, s.writeNote)
            assertEquals(emptyList<String>(), onUi { s.toWrite }.filter { it.from.id.startsWith("srv:") }.map { it.from.id }) // its list says so now
            io.github.realkhfan.onda.data.Overrides.restore(glass.id)

            // Writes the server still works through (asked for on the phone): shown until they're done.
            repeat(2) { writes += "" to emptyList() }
            onUi { s.watchServerQueues() }
            waitFor("seen") { s.writing != null }
            waitFor("done there") { s.writing == null }

            // An older server: it answers, but can't; Onda says so (not "out of reach") and offers none of it.
            waitFor("no sync running") { !s.syncing }
            version = "0.1.2"
            onUi { s.sync() }
            waitFor("older server known") { s.serverVersion == "0.1.2" && !s.syncing }
            assertEquals(false, s.canScanAndRename)
            assertTrue(onUi { s.driveFiles }.isEmpty())
            assertTrue(onUi { s.toWrite }.none { it.from.id.startsWith("srv:") })
            onUi { s.scanServer() }
            waitFor("refused") { !s.serverScanning && s.serverNote != null }
            assertTrue(s.serverNote!!, s.serverNote!!.contains("(0.1.2) can't look through your Drive on request yet"))
        } finally {
            http.stop(0)
            onUi { s.disconnect() }
        }
    }
}
