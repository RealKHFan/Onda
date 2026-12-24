package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.*
import com.sun.net.httpserver.HttpServer
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.data.ProblemLog
import io.github.realkhfan.onda.data.Subsonic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Problems page on the PC (backlog 29): this PC's, the phone's and the server's problems in one list. */
@OptIn(ExperimentalTestApi::class)
class ProblemsTest {
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }
    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 15_000
        while (!check()) { assertTrue(System.currentTimeMillis() < until, what); Thread.sleep(50) }
    }
    private val now = System.currentTimeMillis()
    private fun noted(where: String) = ProblemLog.problems.value.filter { it.where == where }

    @BeforeTest fun fresh() = ProblemLog.load(Files.createTempDirectory("problems").toFile(), ProblemLog.PC)

    @Test fun thePageShowsBothDevicesAndTheSidebarCountsTheNewOnes() = runDesktopComposeUiTest(1500, 900) {
        val s = AppState(CoroutineScope(ui))
        s.seeProblems(now - 45_000)
        ProblemLog.note("download", "Song A couldn't be downloaded", "HTTP 500 there", at = now - 60_000)
        ProblemLog.take(LinkSync.Problems(listOf(Subsonic.Problem(now - 30_000, "play", "“Tides” stopped playing", null, 3, "", "phone"))))
        waitFor("shown") { s.problems.size == 2 }
        assertEquals(1, s.newProblems)
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onNodeWithText("Problems").performClick(); waitForIdle()
        onNodeWithText("Phone · Playback · just now · 3 times").assertExists()
        onNodeWithText("Song A couldn't be downloaded").assertExists()
        assertEquals(1, onAllNodesWithText("New").fetchSemanticsNodes().size)
        assertEquals(0, s.newProblems)
        onNodeWithText("Phone 1").performClick(); waitForIdle()
        assertEquals(0, onAllNodesWithText("Song A couldn't be downloaded").fetchSemanticsNodes().size)
        onNodeWithText("All 2").performClick(); waitForIdle()
        onNodeWithText("Details").performClick(); waitForIdle()
        onNodeWithText("HTTP 500 there").assertExists()
        onNodeWithText("Clear").performClick(); waitForIdle()
        onAllNodesWithText("Clear").onLast().performClick()
        waitUntil(timeoutMillis = 5000) { onAllNodesWithText("No problems.", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(emptyList(), ProblemLog.problems.value)
    }

    @Test fun whatThePcNotesByItself() {
        val s = onUi { AppState(CoroutineScope(ui)) }
        val wasFile = Report.file; Report.file = Files.createTempFile("notes", ".txt").toFile()
        val wasDir = s.settings.backupDir
        try {
            Report.error("Error in the window", IllegalStateException("boom"))
            noted("crash").single().let { assertTrue("boom" in it.what && "ProblemsTest" in it.detail) }
            assertTrue("== Problems page" in Report.text(null, Files.createTempDirectory("logs").toFile()) && "boom" in ProblemLog.text()!!)
            onUi { s.setBackupDir("/tmp/onda-no-such-folder") }
            s.dailyBackup()
            assertEquals("/tmp/onda-no-such-folder", noted("backup").single().detail)
        } finally { onUi { s.setBackupDir(wasDir) }; Report.file = wasFile }
    }

    /** A server that says no is noted at once; one that doesn't answer only when it stays away. */
    @Test fun theServersSilenceAndRefusals() {
        val http = HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        var broken = false; var away = false
        http.createContext("/rest/") { ex ->
            val what = ex.requestURI.path
            val body = """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.20","playlists":{"playlist":[]},"searchResult3":{"song":[]},""" +
                """"scanStatus":{"scanning":false,"count":0},"ondaProblems":{"problem":[]}}}"""
            val code = if (away || (broken && "search3" in what)) 500 else 200
            ex.sendResponseHeaders(code, body.length.toLong()); ex.responseBody.use { it.write(body.toByteArray()) }
        }
        http.start()
        val s = onUi { AppState(CoroutineScope(ui)) }
        try {
            assertEquals(null, onUi { s.connect("http://127.0.0.1:${http.address.port}", "tim", "secret") })
            waitFor("connected") { !s.syncing && s.canShowProblems }
            assertEquals(emptyList(), noted("connection"))
            broken = true; onUi { s.sync() }; waitFor("synced") { !s.syncing }
            assertTrue("HTTP 500" in noted("connection").single().what)
            broken = false; ProblemLog.clear(); away = true; Thread.sleep(5)
            onUi { s.checkProblems() }; assertEquals(0, noted("connection").size) // once can be a hiccup
            onUi { s.checkProblems() }; assertEquals(1, noted("connection").size)
            onUi { s.checkProblems() }; assertEquals(1, noted("connection").single().times) // the same outage
            away = false; onUi { s.checkProblems() }; away = true
            repeat(2) { onUi { s.checkProblems() } }
            assertEquals(2, noted("connection").single().times)
        } finally { http.stop(0); onUi { s.disconnect() } }
    }

    /** A song that can't be played or fetched, and one the phone asks for in vain. */
    @Test fun songsThatFailAreNoted() {
        val player = onUi { Player(CoroutineScope(ui), audioSink = "fakesink") }
        try {
            onUi { player.play(listOf(Player.Item("1", "Low Tide", "Velvet Hours", "Tides", null, "file:/tmp/onda-none-here.mp3")), 0) }
            waitFor("noted") { noted("play").isNotEmpty() }
            assertTrue("Low Tide" in noted("play").first().what)
        } finally { onUi { player.close() } }
    }
}
