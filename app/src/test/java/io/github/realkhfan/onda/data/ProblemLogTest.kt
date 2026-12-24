package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

/** Backlog 29: "a better logging for the server, phone and PC problems so its easier to see something is off". */
class ProblemLogTest {
    private val phone = Files.createTempDirectory("phone").toFile()
    private val pc = Files.createTempDirectory("pc").toFile()
    private val now = System.currentTimeMillis()
    private val day = 24 * 3_600_000L
    private fun onPhone() = ProblemLog.load(phone, ProblemLog.PHONE)
    private fun onPc() = ProblemLog.load(pc, ProblemLog.PC)
    private fun shown() = ProblemLog.problems.value

    @After fun leaveNothing() { ProblemLog.load(Files.createTempDirectory("none").toFile(), ProblemLog.PHONE) }

    @Test fun repeatsCountUpAndAreKeptAcrossARestart() {
        onPhone()
        ProblemLog.note("download", "“A” couldn't be downloaded", "HTTP 500", at = now - 5000)
        ProblemLog.note("play", "“B” stopped playing", at = now - 4000)
        ProblemLog.note("download", "“A” couldn't be downloaded", "HTTP 502", at = now - 1000)
        ProblemLog.flush(); onPhone()
        assertEquals(listOf("“A” couldn't be downloaded" to 2, "“B” stopped playing" to 1), shown().map { it.what to it.times }) // newest first
        assertEquals("HTTP 502", shown()[0].detail); assertEquals("phone", shown()[0].from)
        // The same moment told again (Android lists its crashes at every start) is one.
        repeat(3) { ProblemLog.note("crash", "Onda crashed", at = now - 3000) }
        assertEquals(1, shown().first { it.where == "crash" }.times)
        // More than a day apart it's a line of its own.
        ProblemLog.note("backup", "x", at = now - 3 * day); ProblemLog.note("backup", "x", at = now)
        assertEquals(2, shown().count { it.where == "backup" })
    }

    @Test fun twoWeeksThenTheyLeaveAndTheListHasAnEnd() {
        onPhone()
        ProblemLog.note("app", "old", at = now - 15 * day); ProblemLog.note("app", "newer", at = now - 13 * day)
        assertEquals(listOf("newer"), shown().map { it.what })
        repeat(ProblemLog.KEEP + 20) { ProblemLog.note("app", "n$it", at = now - 1000 + it) }
        assertEquals(ProblemLog.KEEP, shown().size); assertEquals("n${ProblemLog.KEEP + 19}", shown().first().what)
        // The server's own old ones are left out too.
        fun s(at: Long, what: String) = Subsonic.Problem(at, "scan", what, "tim")
        assertEquals(listOf("b"), ProblemLog.all(listOf(s(now - 15 * day, "a"), s(now - day, "b")), emptyList()).map { it.what })
    }

    @Test fun aLoginInAnAddressNeverGetsIn() {
        onPhone()
        ProblemLog.note("download", "failed: http://10.0.0.2/rest/stream?u=tim&t=abc123&s=s4lt&id=5", "GET /x?p=enc:736563&c=Onda", at = now)
        val all = shown().single().let { it.what + it.detail } + File(phone, "problems.json").also { ProblemLog.flush() }.readText()
        for (secret in listOf("abc123", "s4lt", "736563")) assertFalse(secret, secret in all)
        assertTrue("id=5" in all)
    }

    @Test fun notesFromBeforeItWasLoadedAreKept() {
        val f = ProblemLog::class.java.getDeclaredField("file").apply { isAccessible = true }
        ProblemLog.clear(1); f.set(ProblemLog, null) // a fresh start
        ProblemLog.note("play", "early", at = now)
        ProblemLog.ensure(pc, ProblemLog.PC)
        assertEquals("pc", shown().first { it.what == "early" }.from)
        ProblemLog.ensure(phone, ProblemLog.PHONE) // already loaded: stays
        assertEquals("pc", ProblemLog.device)
    }

    /** What a sync carries, as JSON: the phone's and the PC's, merged, back on both. */
    private fun sync() {
        fun trip(p: LinkSync.Problems) = LinkSync.fromJson(JSONObject(LinkSync.toJson(LinkSync.Snapshot(problems = p)).toString()))
        onPc(); val b = trip(ProblemLog.forSync())
        onPhone(); val m = trip(LinkSync.merge(null, LinkSync.Snapshot(problems = ProblemLog.forSync()), b).problems!!).problems!!
        ProblemLog.take(m); onPc(); seenOnPc = ProblemLog.take(m); ProblemLog.flush()
    }
    private var seenOnPc = 0L

    @Test fun bothDevicesShowEachOthersAndClearingClearsBoth() {
        onPhone(); ProblemLog.note("play", "phone's", "d", at = now - 3000)
        onPc(); ProblemLog.note("write", "pc's", at = now - 2000); ProblemLog.note("write", "pc's", at = now - 1000)
        repeat(3) { sync() } // again and again: nothing twice
        for (device in listOf(::onPhone, ::onPc)) {
            device()
            assertEquals(listOf("pc's" to "pc", "phone's" to "phone"), shown().map { it.what to it.from })
            assertEquals(listOf(2, 1), shown().map { it.times })
        }
        onPhone(); ProblemLog.clear(now); assertTrue(shown().isEmpty())
        ProblemLog.note("play", "after", at = now + 5)
        sync()
        onPc(); assertEquals(listOf("after"), shown().map { it.what })
        // An Onda from before this one sends none: what's here stays, and the merge doesn't invent any.
        assertNull(LinkSync.merge(null, LinkSync.Snapshot(), LinkSync.Snapshot()).problems)
        assertEquals(1, LinkSync.merge(null, LinkSync.Snapshot(problems = ProblemLog.forSync().copy(items = shown())), LinkSync.Snapshot()).problems!!.items.size)
    }

    /** Seen on the phone is seen on the PC, but only what the phone had by then. */
    @Test fun lookingOnOneCountsOnTheOther() {
        onPhone(); ProblemLog.see(); assertEquals(0, ProblemLog.forSync().seen) // nothing came from a PC yet
        onPc(); ProblemLog.note("write", "first", at = now - 5000)
        sync()
        onPhone(); Thread.sleep(5); ProblemLog.see(); ProblemLog.flush()
        val had = ProblemLog.forSync().seen
        Thread.sleep(5)
        onPc(); val later = System.currentTimeMillis(); ProblemLog.note("write", "second", at = later); ProblemLog.flush()
        sync()
        assertEquals(had, seenOnPc)
        assertTrue(seenOnPc >= now - 5000 && seenOnPc < later)
    }

    /** A failing sync must not start the next one: only something new for the other device does. */
    @Test fun whatStartsASync() {
        onPhone()
        val quiet = ProblemLog.mark()
        ProblemLog.note("link", "The PC refused the sync (500).", at = now)
        assertEquals(quiet, ProblemLog.mark())
        ProblemLog.note("play", "x", at = now); val one = ProblemLog.mark()
        assertNotEquals(quiet, one)
        ProblemLog.note("play", "x", at = now + 1); assertEquals(one, ProblemLog.mark()) // a repeat waits for the next sync
        ProblemLog.clear(now + 2); assertNotEquals(one, ProblemLog.mark())
    }

    @Test fun inPlainWords() {
        val p = Subsonic.Problem(now - 5 * 60_000, "download", "x", null, 3, "", "phone")
        assertEquals("Phone · Downloads · 5 min ago · 3 times", Subsonic.problemLine(p, now))
        assertEquals("Server · 5 min ago", Subsonic.problemLine(p.copy(where = "server", from = "server", times = 1), now))
        assertTrue(Subsonic.problemText(p).lines()[0].endsWith(" · Phone · Downloads · 3 times"))
        assertEquals(emptyList<Pair<String, String>>(), Subsonic.problemFilters(listOf(p, p)))
        assertEquals(listOf("" to "All 3", "Phone" to "Phone 2", "Server" to "Server 1"), Subsonic.problemFilters(listOf(p, p, p.copy(from = "server"))))
        for (where in listOf("download", "play", "write", "rename", "link", "connection", "backup", "freeze", "crash", "app", "fetch"))
            assertNotEquals(where, "Onda Server", Subsonic.problemPlace(where))
    }

    @Test fun aSyncThatEmptiesYourListsIsNoted() {
        onPhone()
        fun s(n: Int) = LinkSync.Snapshot(playlists = listOf(LinkSync.Playlist("p", "P", "", (1..n).map { LinkSync.Song(null, "s$it", "A") })))
        val h = ListHistory(Files.createTempDirectory("lists").toFile())
        ListHistory.noteIfMany(h.keep(s(12), s(5)), "Settings"); assertTrue(shown().isEmpty()) // a few: you took them out
        ListHistory.noteIfMany(h.keep(s(12), s(2)), "Settings → Your PC")
        assertEquals("link", shown().single().where); assertTrue("Settings → Your PC → Playlists before a sync" in shown().single().what)
        assertEquals("10 songs", shown().single().detail)
    }
}
