package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.assertFailsWith

/** Backlog 15 and 21: the PC's freeze / crash report, and download failures noted in it. */
@OptIn(ExperimentalTestApi::class)
class ReportTest {
    private val dir = Files.createTempDirectory("onda-report").toFile()
    private val was = Report.file

    @Before fun use() { Report.file = File(dir, "notes.txt") }
    @After fun back() { Report.file = was; dir.deleteRecursively() }

    @Test fun aHangIsOnlyAHangWhileThePcIsAwake() {
        assertEquals(3_000L, Report.stalledFor(slept = 500, waited = 3_000))
        assertNull(Report.stalledFor(slept = 500, waited = 1_000)) // answered in time
        assertNull(Report.stalledFor(slept = 60_000, waited = 60_000)) // the PC was asleep
    }

    @Test fun notesKeepTheNewestAndClear() {
        repeat(15) { Report.event("Note $it") }
        val text = Report.recorded()!!
        assertEquals(12, Report.count())
        assertTrue("Note 14" in text); assertTrue("Note 2" !in text.replace("Note 1", ""))
        Report.error("Error in the window", IllegalStateException("broken on purpose"))
        assertTrue("IllegalStateException: broken on purpose" in Report.recorded()!!)
        Report.clear()
        assertEquals(0, Report.count()); assertNull(Report.recorded())
    }

    @Test fun theReportHoldsTheNotesAndBothLogs() {
        File(dir, "onda.log").writeText("this start's line")
        File(dir, "onda-previous.log").writeText("the last start's line")
        Report.event("Download failed: Velvet Hours - Paper Moon: HTTP 404")
        val r = Report.text("9.9.9", dir)
        assertTrue(r.startsWith("Onda for Linux 9.9.9"))
        assertTrue("Download failed: Velvet Hours - Paper Moon: HTTP 404" in r)
        assertTrue("this start's line" in r); assertTrue("the last start's line" in r)
        assertTrue(r.indexOf("== onda.log") < r.indexOf("== onda-previous.log"))
    }

    /** User report (phone, the PC the same): a song that stops coming partway was kept as if it were whole. */
    @Test fun aCutOffDownloadIsNotKept() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/cut") { ex ->
            ex.responseHeaders.add("Content-Type", "audio/mpeg")
            ex.sendResponseHeaders(200, 10_000) // says 10 000 bytes, sends 100 and closes
            runCatching { ex.responseBody.write(ByteArray(100)); ex.responseBody.flush() }
            ex.close()
        }
        server.start()
        try {
            val d = Files.createTempDirectory("onda-cut").toFile()
            assertFailsWith<IOException> { Downloads.save(d, Downloads.Item("Half Song", "Velvet Hours", "http://127.0.0.1:${server.address.port}/cut", null)) }
            assertEquals(emptyList<String>(), d.list()!!.toList()) // no song, no leftover part
        } finally {
            server.stop(0)
        }
    }

    @Test fun settingsShowsWhatOndaNoted() = runComposeUiTest {
        Report.event("Download failed: one")
        Report.event("Download failed: two")
        val s = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        onNodeWithTag("settings-list").performScrollToNode(hasTestTag("report-count"))
        onNodeWithText("Onda noted 2 things", substring = true).assertExists()
        onNodeWithText("Clear Onda's notes").performClick(); waitForIdle()
        onNodeWithText("Onda hasn't noted anything.").assertExists()
        assertEquals(0, Report.count())
    }
}
