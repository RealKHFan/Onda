package io.github.realkhfan.onda.data

import androidx.test.core.app.ApplicationProvider
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket

/** User report: "Download all" got nowhere, the progress never ended, and nothing said why. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadFailuresTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun t(id: String) = Track("srv:$id", "", "Song $id", "Dunes", "Sand", "Dunes", 0, 0, "", null)
    private val notes get() = File(ctx.filesDir, "hangs.txt").takeIf { it.isFile }?.readText().orEmpty()
    private fun run() = runBlocking { Downloads.run(Robolectric.buildService(DownloadService::class.java).create().get()) }

    @Before fun setUp() {
        Downloads.retryMs = 1
        Offline.load(ctx)
        Offline.clear(ctx)
        Prefs.setMobileDownloads(ctx, true)
        File(ctx.filesDir, "hangs.txt").delete()
    }

    @After fun tearDown() {
        Downloads.retryMs = 5_000
        Offline.clear(ctx)
        Watchdog.clear() // the notes are one file for the whole run: no other test should read these
    }

    @Test fun aSongCutOffMidwayIsNotKeptAndTheReportSaysWhy() {
        MockOndaServer("0.1.16").use { s ->
            s.file = { method, _ -> if (method == "download") ByteArray(2000) { 3 } else null }
            s.claim = { 4000 } // says 4000 bytes, sends 2000: the connection ends early
            val cfg = Subsonic.Config(s.url, "tim", "t", "s")
            Offline.sync(ctx, setOf("srv:a"), listOf(t("a")), cfg, { "aaaaaaaa" }) { "mp3" }
            run()
            assertFalse("no broken file kept", "a" in Offline.files.value)
            val st = Downloads.state.value
            assertEquals(1, st.failed)
            assertTrue(st.failures.single(), st.failures.single().startsWith("Song a: cut off at"))
            assertEquals(3, s.called("download").size) // tried three times
            assertTrue(notes, "Download failed: “Song a” by Dunes from your music server, after 3 tries · cut off at" in notes)
            assertFalse(st.running)
        }
    }

    @Test fun aServerThatCanNotBeReachedPausesTheRestInsteadOfTryingEverySong() {
        val port = ServerSocket(0).use { it.localPort } // nothing listens there any more
        val cfg = Subsonic.Config("http://127.0.0.1:$port", "tim", "t", "s")
        Offline.sync(ctx, setOf("srv:a", "srv:b", "srv:c"), listOf(t("a"), t("b"), t("c")), cfg, { null }) { "mp3" }
        run()
        val st = Downloads.state.value
        assertTrue(st.paused)
        assertEquals("Your music server can't be reached", st.why)
        assertEquals(0, st.failed) // paused, not failed: they go on later
        assertTrue(notes, "Downloads paused: Your music server can't be reached, 3 left" in notes)
        assertTrue("kept for next time", File(ctx.filesDir, "downloads.json").readText().contains("Song c"))
    }
}
