package io.github.realkhfan.onda.desktop

import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.FileNames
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
        fun song(id: String, title: String, artist: String, path: String, owner: String, suffix: String = "mp3", kbps: Int = 320) =
            """{"id":"$id","title":"$title","artist":"$artist","album":"A","duration":200,"ondaDriveId":"v~$id","path":"$path","suffix":"$suffix","bitRate":$kbps,"parent":"$owner"}"""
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
                "getScanStatus" -> (statusCalls.incrementAndGet() >= 3).let { done -> scanned = done; ok(""","scanStatus":{"scanning":${!done},"count":${if (done) 4 else 3}}""") }
                "ondaRename" -> { renamed += "${q["id"]}:${q["name"]}"; ok(""","song":{}""") }
                "ondaWriteTags" -> { written += "${q["id"]}:${q["title"]}|${q["artist"]}|${q["album"]}"; ok(""","scanStatus":{"ondaWriting":1}""") }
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

            // Write your edits into the files: tim's Drive songs go to the server, which writes them in the background.
            val glass = onUi { s.library.first { it.id == "srv:s2" } }
            io.github.realkhfan.onda.data.Overrides.edit(glass, "Glass (2024)", "Dunes", "Singles")
            val toWrite = onUi { s.toWrite }.filter { it.from.id.startsWith("srv:") }
            assertEquals(listOf("srv:s2"), toWrite.map { it.from.id })
            val w = onUi { s.writeTags(toWrite) }
            assertEquals(1, w.drive)
            assertEquals(listOf("s2:Glass (2024)|Dunes|Singles"), written.toList())
            io.github.realkhfan.onda.data.Overrides.restore(glass.id)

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
