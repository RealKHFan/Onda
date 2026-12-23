package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.*
import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.RemoteArtist
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.DriveLists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The user's list of 23 Dec for the PC (backlog 47 to 59). */
@OptIn(ExperimentalTestApi::class)
class BacklogFiftiesTest {
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
    private fun t(id: String, title: String, artist: String, album: String = "A", art: String? = "/tmp/none.jpg") =
        "file:/tmp/onda-fifty/$id.mp3".let { Track(it, it, title, artist, album, artist, 0, 100_000, "Music", art, "$artist - $title.mp3") }

    @Test fun theNumberSignTurnsEverySortOff() = runComposeUiTest {
        val s = AppState(CoroutineScope(ui))
        s.local = listOf(t("1", "Num Alpha", "Artist C"), t("2", "Num Bravo", "Artist A"), t("3", "Num Charlie", "Artist B"))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onAllNodesWithText("Songs").onFirst().performClick(); waitForIdle()
        fun order() = listOf("Num Alpha", "Num Bravo", "Num Charlie").sortedBy { onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        val own = order()
        onNodeWithTag("sort-off").assertIsNotEnabled()
        onNodeWithText("Artist").performClick(); onNodeWithText("Title").performClick(); onNodeWithContentDescription("Length").performClick(); waitForIdle()
        assertEquals(listOf("Num Bravo", "Num Charlie", "Num Alpha"), order())
        onNodeWithTag("sort-off").performClick(); waitForIdle()
        assertEquals(own, order())
        onNodeWithTag("sort-off").assertIsNotEnabled()
    }

    @Test fun artistsAndAlbumsAreSearchedInTheirHeader() = runComposeUiTest {
        val s = AppState(CoroutineScope(ui))
        s.local = listOf(t("1", "One", "Fifty Kites", "Harbour"), t("2", "Two", "Fifty Lamps", "Orchard"))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onAllNodesWithText("Artists").onFirst().performClick(); waitForIdle()
        onNodeWithText("Fifty Kites").assertExists(); onNodeWithText("Fifty Lamps").assertExists()
        onNodeWithContentDescription("Find in this list").performClick(); waitForIdle()
        onNodeWithTag("list-search").performTextInput("kite"); waitForIdle()
        onNodeWithText("Fifty Kites").assertExists(); assertEquals(0, onAllNodesWithText("Fifty Lamps").fetchSemanticsNodes().size)
        onNodeWithTag("list-search").performTextInput("zzz"); waitForIdle()
        onNodeWithText("No artist here fits", substring = true).assertExists()
        onNodeWithContentDescription("Find in this list").performClick(); waitForIdle() // closed: everything again
        onNodeWithText("Fifty Lamps").assertExists()
        onAllNodesWithText("Albums").onFirst().performClick(); waitForIdle()
        onNodeWithText("Orchard").assertExists()
        onNodeWithContentDescription("Find in this list").performClick(); waitForIdle()
        onNodeWithTag("list-search").performTextInput("lamps"); waitForIdle() // by its artist too
        onNodeWithText("Orchard").assertExists(); assertEquals(0, onAllNodesWithText("Harbour").fetchSemanticsNodes().size)
    }

    @Test fun theToolsAndTheSpotifyButtons() = runDesktopComposeUiTest(1600, 900) {
        val s = AppState(CoroutineScope(ui))
        s.local = listOf(t("1", "Lone", "Fifty Kites"), t("2", "Bare", "Fifty Kites", art = null))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        onNodeWithTag("settings-list").performScrollToNode(hasText("Songs without a cover (1)"))
        waitUntil(timeoutMillis = 5000) { onAllNodes(hasText("Find duplicates") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() } // none: greyed out
        // Another copy: it opens with how many.
        s.local = s.local + t("3", "Lone", "Fifty Kites").copy(id = "file:/tmp/onda-fifty/copy.mp3"); waitForIdle()
        waitUntil(timeoutMillis = 5000) { onAllNodes(hasText("Find duplicates (1)") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        // The three Spotify buttons on one line.
        onNodeWithTag("settings-list").performScrollToNode(hasText("Import playlist file (M3U)"))
        val tops = listOf("Choose Spotify export", "Use Spotify's details for your songs", "Import playlist file (M3U)").map { onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(1, tops.distinct().size, "$tops")
        // Songs without a cover: a click opens Edit details, and one with a cover leaves the page.
        onNodeWithTag("settings-list").performScrollToNode(hasText("Songs without a cover (1)"))
        onNodeWithText("Songs without a cover (1)").performClick(); waitForIdle()
        assertEquals(0, onAllNodesWithText("Lone").fetchSemanticsNodes().size)
        onNodeWithText("Bare").performClick(); waitForIdle()
        onNodeWithText("Edit details").assertExists()
        s.local = listOf(t("1", "Lone", "Fifty Kites")); waitForIdle()
        onAllNodesWithText("Every song has a cover.").onFirst().assertExists()
    }

    @Test fun theCacheHasASizeAndForgetsWhatYouDontPlay() {
        val s = onUi { AppState(CoroutineScope(ui)) }
        val was = s.settings.cacheMb
        assertEquals(2048, Store.Settings().cacheMb)
        val ids = (1..3).map { "srv:size-$it-${System.nanoTime()}" }
        try {
            for (id in ids) SongCache.put(id, File.createTempFile("onda", ".x").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(110L shl 20) } })
            ids.forEachIndexed { i, id -> SongCache.get(id)!!.setLastModified(System.currentTimeMillis() - (3 - i) * 60_000L) }
            onUi { s.setCacheMb(256) }
            val until = System.currentTimeMillis() + 5000
            while (SongCache.has(ids[0]) && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals(listOf(false, true, true), ids.map(SongCache::has)) // the one played longest ago left
            assertEquals(256, Store.settings().cacheMb)
            SongCache.get(ids[1])!!.setLastModified(System.currentTimeMillis() - 15L * 86_400_000)
            SongCache.tidy()
            assertEquals(listOf(false, false, true), ids.map(SongCache::has)) // two weeks unplayed
        } finally { ids.forEach { SongCache.get(it)?.delete() }; onUi { s.setCacheMb(was) } }
    }

    @Test fun startingAtLoginInTheTrayOrWithTheWindow() {
        val s = onUi { AppState(CoroutineScope(ui)) }
        val before = s.autostart; val tray = s.autostartInTray
        val f = File(System.getenv("XDG_CONFIG_HOME") ?: (System.getProperty("user.home") + "/.config"), "autostart/io.github.realkhfan.Onda.desktop")
        try {
            onUi { s.setAutostart(true, background = false) }
            assertFalse("--background" in f.readText()); assertFalse(s.autostartInTray)
            assertFalse(onUi { AppState(CoroutineScope(ui)) }.autostartInTray)
            onUi { s.setAutostart(true) }
            assertTrue("--background" in f.readText()); assertTrue(s.autostartInTray)
            assertTrue(onUi { AppState(CoroutineScope(ui)) }.let { it.autostart && it.autostartInTray })
        } finally { onUi { s.setAutostart(before, tray || !before) } }
    }

    /** "The sync now from proton drive instead of music server is slower": it waited for this PC's own list. */
    @Test fun syncingDriveIsDoneWithTheServersList() {
        val http = HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/rest/") { ex ->
            val first = "songOffset=0" in ex.requestURI.rawQuery
            val b = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.19","playlists":{"playlist":[]},"searchResult3":{"song":[${if (first && "search3" in ex.requestURI.path) """{"id":"q1","title":"Slow","artist":"B","duration":5}""" else ""}]}}}""".toByteArray()
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        http.start()
        val dir = java.nio.file.Files.createTempDirectory("proton-slow").toFile()
        val cli = File(dir, "proton-drive").apply {
            writeText("#!/bin/sh\n[ -e \"$(dirname \"$0\")/slow\" ] && sleep 4\necho '[]'\n"); setExecutable(true)
        }
        val s = onUi { AppState(CoroutineScope(ui)) }
        fun waitFor(what: String, check: () -> Boolean) { val until = System.currentTimeMillis() + 20_000; while (!check()) { assertTrue(System.currentTimeMillis() < until, what); Thread.sleep(20) } }
        try {
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            onUi { s.setProtonCli(cli.path).join(); s.addProtonFolder("/my-files/Music").join() }
            waitFor("set up") { !s.syncing && !s.protonBusy && s.serverIsOnda }
            File(dir, "slow").createNewFile()
            onUi { s.syncNow() }
            assertTrue(s.driveSyncing)
            waitFor("the server's list") { !s.driveSyncing }
            assertTrue(s.protonBusy, "this PC's own list goes on in the background")
            http.stop(0) // no server: that list is the sync now
            waitFor("own list done") { !s.protonBusy }
            onUi { s.syncNow() }; waitFor("server tried") { !s.syncing }
            assertTrue(s.driveSyncing)
            waitFor("done") { !s.driveSyncing }
        } finally { http.stop(0); onUi { s.disconnect(); s.removeProtonFolder("/my-files/Music").join() } }
    }

    @Test fun theServerPageOpensWhereYouSay() = runDesktopComposeUiTest(1600, 900) {
        val s = AppState(CoroutineScope(ui))
        val cfg = io.github.realkhfan.onda.data.Subsonic.Config("http://10.0.0.2:4747", "tim", "salt", "token")
        val opened = ArrayList<String>(); val was = openPage
        openPage = { opened += it }
        try {
            s.setServerForTest(cfg); s.serverIsOnda = true
            setContent { androidx.compose.foundation.layout.Column { MusicServerSettings(s) } }
            waitForIdle()
            onNodeWithText("Open the server page").performClick()
            onNode(hasSetTextAction()).performTextInput("onda.example.org"); waitForIdle()
            onNodeWithText("Open the server page").performClick()
            assertEquals(listOf("http://10.0.0.2:4747", "https://onda.example.org"), opened)
            assertEquals("onda.example.org", Store.settings().serverPage)
            assertEquals("onda.example.org", s.sharedSettings()["serverPage"]) // your phone gets it with a sync
            onNode(hasSetTextAction()).performTextReplacement("not a page"); waitForIdle()
            onNodeWithText("Open the server page").assertIsNotEnabled()
        } finally { openPage = was; s.setServerPage(""); s.setServerForTest(null) }
    }

    /** A WebP or GIF picture as a cover never got into the file: such a song stayed "not done" for good. */
    @Test fun anyPictureOfYoursGoesIntoTheFileAsAJpeg() {
        onUi { AppState(CoroutineScope(ui)) } // sets the converter
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(40, 30).apply { canvas.clear(org.jetbrains.skia.Color.RED) }
        val webp = surface.makeImageSnapshot().encodeToData(org.jetbrains.skia.EncodedImageFormat.WEBP, 90)!!.bytes
        val name = io.github.realkhfan.onda.data.Overrides.saveOwnCover(webp)!!
        val got = DriveLists.picture(name)!!
        assertEquals(listOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()), got.take(3))
        assertEquals(40, org.jetbrains.skia.Image.makeFromEncoded(got).width)
    }
}
