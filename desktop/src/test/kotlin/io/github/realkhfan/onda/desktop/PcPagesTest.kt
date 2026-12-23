package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.realkhfan.onda.core.RemoteArtist
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

/** The user's report on 0.34.0's pages (23 Dec): Folders, Albums, Artists, the report button, the taskbar. */
@OptIn(ExperimentalTestApi::class)
class PcPagesTest {
    private fun state() = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
    private fun t(id: String, title: String, artist: String, album: String) = Track(id, id, title, artist, album, artist, 1, 1000, "Music", null, "x.mp3")

    /** "Folders > the folder I added shows 0 songs": a folder kept by another path to the same place (Bazzite's /home is /var/home). */
    @Test fun aFolderCountsItsSongsWhateverPathLedThere() {
        val real = Files.createTempDirectory("onda-real").toFile()
        val link = File(real.parentFile, real.name + "-link").also { it.delete() }
        Files.createSymbolicLink(link.toPath(), real.toPath())
        try {
            File(real, "sub").mkdirs()
            val songs = listOf(File(real, "a.mp3"), File(real, "sub/b.mp3")).map { f -> f.toURI().toString().let { t(it, f.name, "A", "B") } }
            val files = folderFiles(songs)
            assertEquals(2, folderCount(files, real.path))
            assertEquals(2, folderCount(files, link.path)) // the folder as the setting has it
            assertEquals(2, folderCount(files, link.path + "/")) // with a trailing slash
            assertEquals(1, folderCount(files, File(link, "sub").path))
        } finally { link.delete(); real.deleteRecursively() }
    }

    @Test fun albumsSortByNameOrByArtistAndFollowedArtistsStandApart() = runDesktopComposeUiTest(1600, 900) {
        val s = state()
        s.local = listOf(t("file:/tmp/onda-pages/1.mp3", "One", "Aaa Pages", "Zebra Pages"), t("file:/tmp/onda-pages/2.mp3", "Two", "Zzz Pages", "Apple Pages"))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onAllNodesWithText("Albums").onFirst().performClick(); waitForIdle()
        fun firstAlbum() = listOf("Zebra Pages", "Apple Pages").minBy { n -> onNodeWithText(n).fetchSemanticsNode().boundsInRoot.let { it.top * 10_000 + it.left } }
        assertEquals("Apple Pages", firstAlbum()) // Name: by the album's name
        onNodeWithText("Artist").performClick(); waitForIdle()
        assertEquals("Zebra Pages", firstAlbum()) // by artist: Aaa first
        onNodeWithText("Name").performClick(); waitForIdle()
        assertEquals("Apple Pages", firstAlbum())

        runOnIdle { if (s.collection.followed.none { it.id == 77L }) s.toggleFollow(RemoteArtist(77L, "Followed Pages", null)) }
        onAllNodesWithText("Artists").onFirst().performClick(); waitForIdle()
        // The heading (each followed artist's row also says "Following" under the name).
        val following = onAllNodesWithText("Following", useUnmergedTree = true).fetchSemanticsNodes().minOf { it.boundsInRoot.top }
        val yours = onNodeWithText("In your library", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top
        val followed = onNodeWithText("Followed Pages").fetchSemanticsNode().boundsInRoot.top
        val mine = onNodeWithText("Aaa Pages").fetchSemanticsNode().boundsInRoot.top
        assertTrue(following < followed && followed < yours && yours < mine)
        runOnIdle { s.toggleFollow(RemoteArtist(77L, "Followed Pages", null)) }
    }

    @Test fun theReportButtonIsGreyedOutWithNothingNoted() = runDesktopComposeUiTest(1600, 900) {
        val dir = Files.createTempDirectory("onda-report-btn").toFile()
        val was = Report.file
        Report.file = File(dir, "notes.txt")
        try {
            val s = state()
            setContent { OndaDesktop(s, null) }
            waitForIdle()
            s.navRequest = "settings"; waitForIdle()
            onNodeWithTag("settings-list").performScrollToNode(hasTestTag("report-count"))
            onNodeWithText("Save report").assertIsNotEnabled()
            Report.event("Download failed: one")
            s.navRequest = "back"; waitForIdle(); s.navRequest = "settings"; waitForIdle()
            onNodeWithTag("settings-list").performScrollToNode(hasTestTag("report-count"))
            onNodeWithText("Save report").assertIsEnabled()
        } finally { Report.file = was; dir.deleteRecursively() }
    }

    /** "The app is separate from the one in my taskbar": 0.34.0's watchdog named the windows "java-lang-Thread". */
    @Test fun theWindowsAreNamedAfterOndaNotItsWatchdog() {
        val notes = Files.createTempFile("onda-probe", ".txt").toFile()
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(javaBin, "--add-opens", "java.desktop/sun.awt.X11=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
            WmClassProbe::class.java.name, notes.path).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText() // the probe ends itself (the window system would keep it running)
        p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
        notes.delete()
        assertTrue(out, out.lines().any { it == "CLASS=io-github-realkhfan-onda-desktop-WmClassProbe" })
    }
}
