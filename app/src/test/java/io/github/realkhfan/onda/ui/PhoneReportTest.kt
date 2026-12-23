package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The user's phone report on 0.44.0 (23 Dec): Duplicates, the download button and songs only on the PC, where backups go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneReportTest {
    @get:Rule val rule = createComposeRule()

    @Test fun duplicatesIsOnlyInSettingsNow() {
        rule.setContent { DrawerSheet(onSettings = {}, onStats = {}, onHistory = {}) }
        rule.onNodeWithText("Settings").assertExists()
        assertEquals(0, rule.onAllNodesWithText("Duplicates").fetchSemanticsNodes().size)
    }

    /** "The download button is stuck at done … but still greyed out": done means the songs only on the PC are here too. */
    @Test fun aListIsDoneOnlyWhenNothingIsLeftOnThePc() {
        assertFalse(OfflineSwitch(on = true, kept = 3, total = 3, missing = 2) {}.done)
        assertTrue(OfflineSwitch(on = true, kept = 3, total = 3) {}.done)
        assertTrue(OfflineSwitch(on = false, kept = 0, total = 0) {}.done) // nothing to keep or get
        assertFalse(OfflineSwitch(on = false, kept = 0, total = 2) {}.done)
        assertEquals("2 songs only on your PC: the download button gets them", OfflineSwitch(true, 3, 3, 2) {}.note)
        assertEquals("Downloading: 1 of 3 on this phone", OfflineSwitch(true, 1, 3, 2) {}.note)
        assertEquals("On this phone: plays without a connection", OfflineSwitch(true, 3, 3) {}.note)
    }

    @Test fun theDownloadButtonGetsWhatsOnlyOnThePc() {
        val asked = mutableListOf<Boolean>()
        val song = Track("content://1", "content://1", "Paper Moon", "Velvet Hours", "Tides", "Velvet Hours", 1, 1000, "F", null)
        rule.setContent {
            TrackListScreen("Road trip", "Playlist", null, listOf(song), "Playlist", "p1", null, onBack = {}, onMenu = {}, onQueue = {},
                offline = OfflineSwitch(on = true, kept = 1, total = 1, missing = 2) { asked += it })
        }
        rule.onNodeWithText("2 songs only on your PC: the download button gets them").assertExists()
        rule.onNodeWithContentDescription("Download to this phone").performClick()
        assertEquals(listOf(true), asked) // gets them; it doesn't remove what's kept
    }

    @Test fun backupsSayWhereTheyGo() {
        assertEquals("Onda makes no daily backups until you choose a folder. Back up now asks where to save one.", backupWhere(null, 0))
        assertEquals("Saved as onda-backup-<date>.zip in Documents/Onda. None there yet.", backupWhere("Documents/Onda", 0))
        val now = java.util.Calendar.getInstance().apply { set(2026, 11, 23, 14, 30) }.timeInMillis
        val earlier = java.util.Calendar.getInstance().apply { set(2026, 11, 23, 9, 5) }.timeInMillis
        val before = java.util.Calendar.getInstance().apply { set(2026, 11, 20, 18, 0) }.timeInMillis
        assertEquals("Saved as onda-backup-<date>.zip in Documents/Onda. Last one: today, 09:05.", backupWhere("Documents/Onda", earlier, now))
        assertEquals("Saved as onda-backup-<date>.zip in Documents/Onda. Last one: 20 Dec, 18:00.", backupWhere("Documents/Onda", before, now))
    }
}
