package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.core.LinkCrypto
import io.github.realkhfan.onda.core.LinkSync
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The phone's side of the link, spoken by hand against the PC's server. */
class LinkTest {
    private fun post(path: String, body: ByteArray, phone: String? = null): Pair<Int, ByteArray?> {
        val c = java.net.URI("http://127.0.0.1:${LinkCrypto.PORT}$path").toURL().openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        phone?.let { c.setRequestProperty("X-Onda-Phone", it) }
        c.outputStream.use { it.write(body) }
        return c.responseCode to (if (c.responseCode == 200) c.inputStream.readBytes() else null)
    }

    @Test fun pairsSyncsAndRefusesStrangers() {
        val state = runBlocking { withContext(Dispatchers.Swing) { AppState(CoroutineScope(Dispatchers.Swing)) } }
        runBlocking(Dispatchers.Swing) { Link.load(state); Link.turn(true) }
        try {
            assertTrue(Link.on, Link.problem ?: "")
            // Found on the network.
            DatagramSocket().use { s ->
                s.soTimeout = 2000
                val ask = "ONDA-DISCOVER-1".toByteArray()
                s.send(DatagramPacket(ask, ask.size, InetAddress.getLoopbackAddress(), LinkCrypto.PORT))
                val p = DatagramPacket(ByteArray(256), 256); s.receive(p)
                assertTrue(String(p.data, 0, p.length).startsWith("ONDA1|"))
            }
            // No code shown: pairing is refused; a wrong code too.
            runBlocking(Dispatchers.Swing) { Link.newCode() }
            val code = Link.code!!
            val wrong = if (code == "000000") "111111" else "000000"
            assertEquals(403, post("/v1/pair", LinkCrypto.seal(LinkCrypto.pairKey(wrong), "{}".toByteArray(), "/v1/pair")).first)
            val key = LinkCrypto.pairKey(code)
            val (status, bytes) = post("/v1/pair", LinkCrypto.seal(key, JSONObject().put("id", "test-phone").put("name", "Test phone").toString().toByteArray(), "/v1/pair"))
            assertEquals(200, status)
            val token = JSONObject(String(LinkCrypto.open(key, bytes!!, "/v1/pair#r")!!)).getString("token")
            val link = LinkCrypto.linkKey(token)
            fun call(path: String, req: JSONObject = JSONObject()): Pair<Int, JSONObject?> {
                val (st, b) = post(path, LinkCrypto.seal(link, req.put("t", System.currentTimeMillis()).toString().toByteArray(), path), "test-phone")
                return st to b?.let { JSONObject(String(LinkCrypto.open(link, it, "$path#r")!!)) }
            }
            assertEquals(Link.name, call("/v1/hello").second!!.getString("name"))
            // Sync: read, then write back with a new playlist.
            val got = call("/v1/sync/get").second!!
            val snap = LinkSync.fromJson(got.getJSONObject("snapshot"))
            val withNew = snap.copy(playlists = snap.playlists + LinkSync.Playlist("link-test", "From the phone", "", listOf(LinkSync.Song("dz:5", "Tides", "Lumen Trio"), LinkSync.Song(null, "Only On The Phone", "Nobody Here"))),
                catalog = snap.catalog + io.github.realkhfan.onda.core.RemoteTrack(5, "Tides", "Lumen Trio", "Sea", null, null, 200))
            assertEquals(200, call("/v1/sync/put", JSONObject().put("version", got.getString("version")).put("snapshot", LinkSync.toJson(withNew))).first)
            assertTrue(state.collection.playlists.any { it.id == "link-test" && it.trackIds.first() == "dz:5" })
            // The song this PC doesn't have is kept and listed (greyed out), and never played.
            val missing = state.playlistTracks("link-test").last()
            assertTrue(LinkSync.isMissing(missing.id))
            assertEquals("Only On The Phone", missing.title)
            // The same old version again: changed meanwhile, so the phone must merge again.
            assertEquals(409, call("/v1/sync/put", JSONObject().put("version", got.getString("version")).put("snapshot", LinkSync.toJson(snap))).first)
            assertNotNull(call("/v1/player/state").second)
            // Problems go along both ways, and one noted while the phone merges doesn't make it start over.
            val log = io.github.realkhfan.onda.data.ProblemLog
            log.load(java.nio.file.Files.createTempDirectory("link-problems").toFile(), log.PC)
            log.clear(); Thread.sleep(5) // what other tests noted
            log.note("write", "Your edits couldn't be written into 1 file", "why")
            val withProblems = call("/v1/sync/get").second!!
            val pcs = LinkSync.fromJson(withProblems.getJSONObject("snapshot"))
            assertEquals(listOf("pc"), pcs.problems!!.items.map { it.from })
            log.note("play", "meanwhile")
            val phones = io.github.realkhfan.onda.data.Subsonic.Problem(System.currentTimeMillis(), "download", "The phone's", null, 1, "", "phone")
            assertEquals(200, call("/v1/sync/put", JSONObject().put("version", withProblems.getString("version"))
                .put("snapshot", LinkSync.toJson(pcs.copy(problems = pcs.problems!!.copy(items = pcs.problems!!.items + phones))))).first)
            assertEquals(setOf("The phone's", "meanwhile", "Your edits couldn't be written into 1 file"), log.problems.value.map { it.what }.toSet())
            // A stranger (or a changed message) gets nothing.
            assertEquals(401, post("/v1/sync/get", LinkCrypto.seal(LinkCrypto.linkKey("nope"), "{}".toByteArray(), "/v1/sync/get"), "test-phone").first)
            assertEquals(401, post("/v1/sync/get", LinkCrypto.seal(link, "{}".toByteArray(), "/v1/sync/get"), "someone-else").first)
            // Covers and folders: a cover the phone sends is kept by its hash and given back the same.
            val photo = ByteArray(5000) { (it * 7).toByte() }
            val hash = LinkSync.hashOf(photo)
            assertEquals(400, call("/v1/cover/put", JSONObject().put("hash", "wrong").put("data", java.util.Base64.getEncoder().encodeToString(photo))).first)
            assertEquals(200, call("/v1/cover/put", JSONObject().put("hash", hash).put("data", java.util.Base64.getEncoder().encodeToString(photo))).first)
            val got2 = call("/v1/sync/get").second!!
            val snap2 = LinkSync.fromJson(got2.getJSONObject("snapshot"))
            val withFolder = snap2.copy(folders = snap2.folders + LinkSync.Folder("link-folder", "Test folder"),
                playlists = snap2.playlists.map { if (it.id == "link-test") it.copy(cover = hash, folder = "link-folder") else it })
            assertEquals(200, call("/v1/sync/put", JSONObject().put("version", got2.getString("version")).put("snapshot", LinkSync.toJson(withFolder))).first)
            val pl = state.collection.playlists.first { it.id == "link-test" }
            assertEquals("link-folder", pl.folder)
            assertEquals(hash, pl.cover?.let { LinkSync.hashOf(java.io.File(it).readBytes()) })
            val (cst, cbytes) = post("/v1/cover/get", LinkCrypto.seal(link, JSONObject().put("hash", hash).put("t", System.currentTimeMillis()).toString().toByteArray(), "/v1/cover/get"), "test-phone")
            assertEquals(200, cst)
            assertTrue(LinkCrypto.open(link, cbytes!!, "/v1/cover/get#r")!!.contentEquals(photo))
            // A picture of yours as a song's cover from the phone: kept as a song cover too, and given back once an edit uses it.
            val pic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(700) { (it * 5).toByte() }
            val picHash = LinkSync.hashOf(pic)
            assertEquals(200, call("/v1/cover/put", JSONObject().put("hash", picHash).put("data", java.util.Base64.getEncoder().encodeToString(pic))).first)
            assertTrue(io.github.realkhfan.onda.data.Overrides.coverFile(picHash)!!.readBytes().contentEquals(pic))
            val edited = io.github.realkhfan.onda.core.Track("file:/tmp/link-cover.mp3", "file:/tmp/link-cover.mp3", "Tides", "Lumen Trio", "", "Lumen Trio", 0, 0, "", null, "link-cover.mp3")
            io.github.realkhfan.onda.data.Overrides.edit(edited, "Tides", "Lumen Trio", "Sea", cover = io.github.realkhfan.onda.data.Overrides.OWN_COVER + picHash)
            val (pst, pbytes) = post("/v1/cover/get", LinkCrypto.seal(link, JSONObject().put("hash", picHash).put("t", System.currentTimeMillis()).toString().toByteArray(), "/v1/cover/get"), "test-phone")
            assertEquals(200, pst)
            assertTrue(LinkCrypto.open(link, pbytes!!, "/v1/cover/get#r")!!.contentEquals(pic))
            io.github.realkhfan.onda.data.Overrides.restore(edited.id)
            // A song the phone sends lands in "Onda from phone" in the first music folder, in order only.
            val music = java.nio.file.Files.createTempDirectory("onda-music").toFile()
            val before = state.settings.folders
            runBlocking(Dispatchers.Swing) { before.forEach(state::removeFolder); state.addFolder(music.path) }
            val song = LinkSync.Song(null, "Sent Song", "Phone Artist")
            fun put(offset: Long, data: ByteArray) = call("/v1/file/put", JSONObject().put("song", LinkSync.songToJson(song)).put("ext", "mp3")
                .put("offset", offset).put("size", 6L).put("data", java.util.Base64.getEncoder().encodeToString(data))).first
            assertEquals(200, put(0, byteArrayOf(1, 2, 3)))
            assertEquals(409, put(5, byteArrayOf(9))) // a gap: refused
            assertEquals(200, put(3, byteArrayOf(4, 5, 6)))
            assertTrue(java.io.File(music, "Onda from phone/Phone Artist - Sent Song.mp3").readBytes().contentEquals(byteArrayOf(1, 2, 3, 4, 5, 6)))
            runBlocking(Dispatchers.Swing) { state.removeFolder(music.path); before.forEach(state::addFolder) }
            // A song that isn't a file here can't be read.
            val nope = call("/v1/file/stat", JSONObject().put("song", LinkSync.songToJson(LinkSync.Song(null, "Nope", "Nobody")))).second!!
            assertEquals(false, nope.getBoolean("found"))
            assertTrue(nope.getString("why").contains("isn't in this PC's library")) // the phone shows why
            // An old message (replayed later) is refused.
            val old = JSONObject().put("t", System.currentTimeMillis() - 3_600_000L).toString().toByteArray()
            assertEquals(408, post("/v1/hello", LinkCrypto.seal(link, old, "/v1/hello"), "test-phone").first)
            // The phone plays: this PC shows it, and its buttons reach the phone through its inbox.
            fun next(key: String): JSONObject { repeat(5) { call("/v1/inbox").second!!.let { if (it.has(key)) return it } }; error("no $key") }
            assertEquals(200, call("/v1/phone/now", JSONObject().put("has", true).put("playing", true).put("key", "dz:5").put("title", "Tides").put("artist", "Lumen Trio")
                .put("album", "Sea").put("pos", 5000).put("dur", 200_000).put("shuffle", true).put("repeat", 1)
                .put("next", org.json.JSONArray(listOf("A", "B", "C").map { JSONObject().put("title", it).put("artist", "Lumen Trio") }))).first)
            val now = runBlocking(Dispatchers.Swing) { Link.activePhone() }
            assertEquals("Tides", now?.s?.optString("title"))
            assertEquals("Test phone", now?.name)
            runBlocking(Dispatchers.Swing) { Link.phoneCommand("toggle"); Link.phoneCommand("shuffle") { put("on", false) } }
            assertEquals("toggle", next("cmd").getString("cmd"))
            assertEquals(false, next("cmd").getBoolean("on"))
            // Its queue: shown here, changed there (here at once; the phone's next report confirms it).
            runBlocking(Dispatchers.Swing) { Link.phoneCommand("move") { put("from", 0); put("to", 2) }; Link.phoneCommand("remove") { put("i", 0) } }
            assertEquals(0, next("cmd").let { assertEquals("move", it.getString("cmd")); it.getInt("from") })
            assertEquals(0, next("cmd").let { assertEquals("remove", it.getString("cmd")); it.getInt("i") })
            runBlocking(Dispatchers.Swing) {
                assertEquals(listOf("C", "A"), Link.phoneNow!!.s.getJSONArray("next").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("title") } })
            }
            // Shown at once: paused, shuffle off; still the place to play (it played a moment ago).
            runBlocking(Dispatchers.Swing) {
                assertEquals(false, Link.phoneNow?.playing)
                assertEquals(false, Link.phoneNow?.s?.optBoolean("shuffle"))
                assertNotNull(Link.activePhone())
                // "This PC": what the phone reported is the queue here (its song from where it is, then what's next, in that order).
                val q = Link.queueFromPhone(Link.phoneNow!!)
                assertEquals(listOf("Tides", "C", "A"), q.songs.map { it.title })
                assertEquals(listOf("dz:5", null, null), q.songs.map { it.key })
                assertEquals(listOf(5L), q.catalog.map { it.id }) // the catalog song travels as one
                assertTrue(q.positionMs >= 5000)
                assertEquals(1, q.repeat)
                assertTrue(Link.takeFromPhone())
            }
            val told = next("handover")
            assertTrue(told.getBoolean("started"), "this PC plays at once; the phone only pauses and becomes the remote")
            // A locked phone that missed its inbox hears it in the answer to its next report (once).
            val answer = call("/v1/phone/now", JSONObject().put("has", true).put("playing", true).put("title", "Tides")).second!!
            assertTrue(answer.getBoolean("handover") && answer.getBoolean("started"))
            assertEquals(told.getLong("id"), answer.getLong("id"), "the same takeover, so the phone acts on it once")
            assertEquals(false, call("/v1/phone/now", JSONObject().put("has", true).put("playing", false).put("title", "Tides")).second!!.optBoolean("handover"))
            // This PC playing again: the phone isn't the place to play any more, and hears it.
            runBlocking(Dispatchers.Swing) { Link.playingHere() }
            assertTrue(next("pcPlaying").getBoolean("pcPlaying"))
            assertEquals(null, runBlocking(Dispatchers.Swing) { Link.phoneNow })
            // A paused phone that hasn't played lately isn't shown.
            call("/v1/phone/now", JSONObject().put("has", true).put("playing", false).put("title", "Tides"))
            assertEquals(null, runBlocking(Dispatchers.Swing) { Link.activePhone() })
        } finally {
            runBlocking(Dispatchers.Swing) {
                // Leave the real collection as it was.
                state.applyLink(state.linkSnapshot(emptyMap(), HashMap()).let { s -> s.copy(playlists = s.playlists.filterNot { it.id == "link-test" }, folders = s.folders.filterNot { it.id == "link-folder" }) }, HashMap())
                Link.phones.filter { it.id == "test-phone" }.forEach(Link::forget)
                Link.turn(false)
            }
        }
    }

    /** Details edited on either side reach the other (found by the file's own artist and title), and so does undoing them. */
    @Test fun editedDetailsSyncBothWays() = runBlocking(Dispatchers.Swing) {
        val state = AppState(CoroutineScope(Dispatchers.Swing))
        val before = state.local
        val id = "file:/tmp/onda-edit-sync-test.mp3"
        val mine = io.github.realkhfan.onda.core.Track(id, id, "tides demo", "lumen trio", "", "lumen trio", 0, 200_000, "audio/mpeg", null, "onda-edit-sync-test.mp3")
        val key = LinkSync.fileKey(mine)
        try {
            state.local = before + mine
            // Edited on the PC: the phone gets it.
            io.github.realkhfan.onda.data.Overrides.edit(mine, "Tides", "Lumen Trio", "Sea")
            val snap = state.linkSnapshot(emptyMap(), HashMap())
            assertEquals("Tides", snap.edits[key]?.title)
            // Changed on the phone: this PC shows that.
            state.applyLink(snap.copy(edits = snap.edits + (key to LinkSync.Edit("Tides (Live)", "Lumen Trio", "Sea", null, 0))), HashMap())
            assertEquals("Tides (Live)", io.github.realkhfan.onda.data.Overrides.meta.value[id]?.title)
            // Original tags restored on the phone: restored here too.
            state.applyLink(snap.copy(edits = snap.edits - key), HashMap())
            assertEquals(null, io.github.realkhfan.onda.data.Overrides.meta.value[id])
        } finally {
            io.github.realkhfan.onda.data.Overrides.restore(id)
            state.local = before
        }
    }

    /**
     * The user's case: versions of one song (BAIXO, its ALT Version, slowed, super slowed) each keep their own edit through
     * a sync with a phone that had one edit stamped on all of them. The old loose key dropped "(…)", so all versions were
     * one song to the sync. Two files with exactly the same tags are told apart by their names.
     */
    @Test fun versionsOfASongKeepTheirOwnEdits() = runBlocking(Dispatchers.Swing) {
        val state = AppState(CoroutineScope(Dispatchers.Swing))
        val before = state.local
        fun song(file: String, title: String) = io.github.realkhfan.onda.core.Track("file:/tmp/$file.mp3", "file:/tmp/$file.mp3", title, "Xxanteria", "", "Xxanteria", 0, 200_000, "audio/mpeg", null, "$file.mp3")
        val plain = song("onda-baixo", "BAIXO")
        val versions = listOf(song("onda-baixo-alt", "BAIXO (ALT Version)"), song("onda-baixo-slowed", "BAIXO (slowed)"), song("onda-baixo-super", "BAIXO (super slowed)"),
            song("onda-baixo-x1", "BAIXO (sped up)"), song("onda-baixo-x2", "BAIXO (sped up)"))
        val all = versions + plain
        val loose = LinkSync.idOf("Xxanteria", "BAIXO")
        val ov = io.github.realkhfan.onda.data.Overrides
        try {
            state.local = before + all
            assertEquals(all.size, all.map(LinkSync::fileKey).toSet().size)
            // The phone (updated): one old edit on every version; the old loose key was agreed last time.
            val stamped = LinkSync.Edit("BAIXO (super slowed)", "Xxanteria", "BAIXO (super slowed)", null, 0, 1000)
            val phone = LinkSync.Snapshot(edits = all.associate { LinkSync.fileKey(it) to stamped })
            // Edited on the PC, each its own.
            val titles = versions.mapIndexed { i, t -> t to t.title + if (i >= 3) " #$i" else "" }.toMap()
            titles.forEach { (t, title) -> ov.edit(t, title, "Xxanteria", title) }
            val mine = state.linkSnapshot(mapOf(loose to stamped), HashMap())
            titles.forEach { (t, title) -> assertEquals(title, mine.edits[LinkSync.fileKey(t)]?.title) }
            assertTrue(mine.edits.keys.none { it.startsWith("~") }) // the old key is left behind
            val merged = LinkSync.merge(LinkSync.Snapshot(edits = mapOf(loose to stamped)), phone, mine)
            state.applyLink(merged, HashMap())
            // Back here after the sync: each version as edited here, none turned into another.
            titles.forEach { (t, title) -> assertEquals(title, ov.meta.value[t.id]?.title) }
            assertTrue(merged.edits.keys.none { it.startsWith("~") })
        } finally {
            all.forEach { ov.restore(it.id) }; ov.synced()
            state.local = before
        }
    }

    /** An edit only goes away by "Restore original tags": a song missing it for a moment (not loaded yet, renamed) keeps it. */
    @Test fun anEditIsOnlyRemovedByARestore() = runBlocking(Dispatchers.Swing) {
        val state = AppState(CoroutineScope(Dispatchers.Swing))
        val before = state.local
        val id = "file:/tmp/onda-edit-keep-test.mp3"
        val mine = io.github.realkhfan.onda.core.Track(id, id, "tides demo", "lumen trio", "", "lumen trio", 0, 200_000, "audio/mpeg", null, "onda-edit-keep-test.mp3")
        val key = LinkSync.fileKey(mine)
        val ov = io.github.realkhfan.onda.data.Overrides
        try {
            state.local = before + mine
            ov.edit(mine, "Tides", "Lumen Trio", "Sea")
            val agreed = state.linkSnapshot(emptyMap(), HashMap()).edits
            // The edit is missing here for a moment (as if it hadn't loaded): it's still sent as agreed, so nothing is lost.
            ov.migrateIds(mapOf(id to "file:/tmp/somewhere-else.mp3"))
            assertEquals("Tides", state.linkSnapshot(agreed, HashMap()).edits[key]?.title)
            ov.migrateIds(mapOf("file:/tmp/somewhere-else.mp3" to id))
            // Restored on purpose: then it's left out, so the phone restores it too.
            ov.restore(id)
            assertEquals(null, state.linkSnapshot(agreed, HashMap()).edits[key])
            // Once a sync took that in, the agreed edits no longer have it either.
            ov.synced()
            assertEquals(null, state.linkSnapshot(agreed - key, HashMap()).edits[key])
        } finally {
            ov.restore(id); ov.synced()
            state.local = before
        }
    }
}
