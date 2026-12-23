package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Backlog 17 and 26 on the phone: tools with nothing to do are greyed out; Duplicates is in Match metadata too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsToolsTest {
    @get:Rule val rule = createComposeRule()
    private val song = Track("content://x/1", "content://x/1", "Paper Moon", "Velvet Hours", "Tides", "Velvet Hours", 1, 1000, "Music", null, "a.mp3")

    @Test fun greyedOutWithNothingToDoOpenWithWork() {
        var duplicates = false
        var imported = false
        rule.setContent {
            SettingsScreen(listOf("content://com.android.externalstorage.documents/tree/primary%3AMusic"), scanning = false, appleOn = false,
                onAppleChange = {}, freeOn = false, onFreeChange = {}, jamendoId = "", onJamendoChange = {}, matchRunning = false,
                onMatch = {}, onViewMatch = {}, onRename = {}, onImport = {}, onBack = {}, library = listOf(song),
                newSongs = 0, renames = 3, noCover = 1, duplicates = 2, onDuplicates = { duplicates = true }, onImportPlaylist = { imported = true })
        }
        rule.onNodeWithText("Match new songs").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Match all songs").assertIsEnabled()
        rule.onNodeWithText("Rename files from tags (3)").performScrollTo().assertIsEnabled()
        rule.onNodeWithText("Greyed out: No new songs since the last match.").performScrollTo()
        rule.onNodeWithText("Find duplicates (2)").performScrollTo().performClick()
        assertTrue(duplicates)
        rule.onNodeWithText("Import a playlist file", substring = true).performScrollTo().performClick()
        assertTrue(imported)
    }
}
