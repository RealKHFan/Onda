package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.data.Backup
import io.github.realkhfan.onda.data.ExitReports
import io.github.realkhfan.onda.data.Prefs
import io.github.realkhfan.onda.data.ProblemLog
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.Subsonic
import io.github.realkhfan.onda.data.Watchdog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

/** The Problems page on the phone (backlog 29) and Library's "Not in a playlist", shown also when it's empty (62). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class ProblemsScreenTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val now = System.currentTimeMillis()

    @Before fun fresh() = ProblemLog.load(Files.createTempDirectory("problems").toFile(), ProblemLog.PHONE)

    @Test fun thePageShowsBothDevicesFiltersAndClears() {
        ProblemLog.note("download", "Song A couldn't be downloaded", "HTTP 500 from the server", at = now - 60_000)
        ProblemLog.take(LinkSync.Problems(listOf(Subsonic.Problem(now - 30_000, "write", "Your edits couldn't be written into 1 file", null, 2, "", "pc"))))
        Server.seeProblems(now - 45_000)
        rule.setContent { ProblemsScreen(onBack = {}, onMessage = {}) }
        rule.waitForIdle()
        rule.onNodeWithText("What went wrong on this phone in the last 2 weeks").assertExists()
        rule.onNodeWithText("PC · Writing details into files · just now · 2 times").assertExists()
        assertEquals(1, rule.onAllNodesWithText("New").fetchSemanticsNodes().size) // only the PC's came after the last look
        assertTrue("seen now", Server.problemsSeen.value >= now)
        rule.onNodeWithText("Details").performClick(); rule.onNodeWithText("HTTP 500 from the server").assertExists()
        rule.onNodeWithText("PC 1").performClick(); rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithText("Song A couldn't be downloaded").fetchSemanticsNodes().size)
        rule.onNodeWithText("Clear").performClick(); rule.waitForIdle()
        rule.onNodeWithText("They're removed on this phone.").assertExists()
        rule.onAllNodesWithText("Clear").fetchSemanticsNodes().size.let { n -> rule.onAllNodesWithText("Clear")[n - 1].performClick() }
        rule.waitForIdle()
        rule.onNodeWithText("No problems.", substring = true).assertExists()
        assertTrue(ProblemLog.problems.value.isEmpty())
    }

    @Test fun theSideMenuAlwaysHasItWithARedCount() {
        val count = androidx.compose.runtime.mutableIntStateOf(0)
        var opened = false
        rule.setContent { DrawerSheet({}, {}, {}, problems = count.intValue, onProblems = { opened = true }) }
        rule.onNodeWithText("Problems").assertExists(); assertEquals(0, rule.onAllNodesWithText("0").fetchSemanticsNodes().size)
        count.intValue = 3; rule.waitForIdle()
        rule.onNodeWithText("3").assertExists()
        rule.onNodeWithText("Problems").performClick(); assertTrue(opened)
    }

    @Test fun notInAPlaylistIsThereAlsoWithNone() {
        val n = androidx.compose.runtime.mutableIntStateOf(0)
        var opened = 0
        rule.setContent {
            LibraryScreen(emptyList(), { null }, likedCount = 0, wantCount = 0, albums = emptyList(), artists = emptyList(), folders = emptyList(),
                songs = emptyList(), currentId = null, onAvatar = {}, onCreate = {}, onOpenLiked = {}, onOpenWant = {},
                onOpenSmart = {}, onOpenPlaylist = {}, onOpenAlbum = {}, onOpenArtist = {}, onOpenFolder = {}, savedAlbums = emptyList(),
                followed = emptyList(), serverPlaylists = emptyList(), onOpenServerPlaylist = {}, onOpenRemoteAlbum = {}, onOpenRemoteArtist = {},
                onPlaySongs = { _, _ -> }, onMenu = {}, onQueue = {}, noPlaylistCount = n.intValue, onOpenNoPlaylist = { opened++ })
        }
        rule.onNodeWithText("0 songs · all are in a playlist or Liked Songs").assertExists()
        rule.onNodeWithText("Not in a playlist").performClick(); assertEquals(1, opened)
        n.intValue = 1; rule.waitForIdle()
        rule.onNodeWithText("1 song in none of your playlists").assertExists()
    }

    @Test fun whatThePhoneNotesByItself() {
        // Hangs and Onda's memory.
        Watchdog.at(Files.createTempFile("hangs", ".txt").toFile())
        Watchdog.note("The screen's thread hasn't answered for 3.1 s", everyThread = false)
        Watchdog.note("The screen's thread hasn't answered for 4.2 s", everyThread = false)
        ProblemLog.problems.value.single().let { assertEquals("freeze" to 2, it.where to it.times); assertTrue("4.2 s" in it.detail) }
        // Crashes and freezes Android ended Onda for; not Android making room in the background.
        assertEquals("crash", ExitReports.problem(android.app.ApplicationExitInfo.REASON_CRASH)?.first)
        assertEquals("freeze", ExitReports.problem(android.app.ApplicationExitInfo.REASON_ANR)?.first)
        assertNull(ExitReports.problem(android.app.ApplicationExitInfo.REASON_LOW_MEMORY)); assertNull(ExitReports.problem(android.app.ApplicationExitInfo.REASON_USER_REQUESTED))
        ExitReports.noteProblems(ctx) // nothing kept: nothing noted
        // A daily backup whose folder is gone; without a folder there's nothing to say.
        Prefs.setBackupTree(ctx, null); Backup.autoIfDue(ctx)
        assertEquals(0, ProblemLog.problems.value.count { it.where == "backup" })
        Prefs.setBackupTree(ctx, "content://gone.provider/tree/x"); Backup.autoIfDue(ctx)
        assertEquals(1, ProblemLog.problems.value.count { it.where == "backup" })
        Prefs.setBackupTree(ctx, null)
    }
}
