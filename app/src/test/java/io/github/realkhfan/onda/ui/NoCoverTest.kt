package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Smart
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Subsonic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The user's list of 23 Dec on the phone: Songs without a cover, Find duplicates greyed out, Identify last, the server page's address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
class NoCoverTest {
    @get:Rule val rule = createComposeRule()
    private fun t(id: String, title: String, artist: String, art: String?) = Track(id, id, title, artist, "Tides", artist, 1, 1000, "Music", art, "$id.mp3")

    @Test fun songsWithoutACoverAreListedAndOpenEditDetails() {
        val all = listOf(t("1", "With", "B", "file:///x.jpg"), t("2", "Bare", "b", null), t("3", "Alone", "A", null), LinkSync.missingTrack("~song:X\u001FGone")!!)
        val bare = Smart.withoutCover(all)
        assertEquals(listOf("Alone", "Bare"), bare.map { it.title })
        var edited: Track? = null
        rule.setContent { NoCoverScreen(bare, onBack = {}) { edited = it } }
        rule.onNodeWithText("2 songs. Tap one", substring = true).assertExists()
        rule.onNodeWithText("Bare").performClick()
        assertEquals("2", edited?.id)
    }

    @Test fun theToolsAreGreyedOutWithNothingToDo() {
        var opened = false
        rule.setContent {
            SettingsScreen(emptyList(), scanning = false, appleOn = false, onAppleChange = {}, freeOn = false, onFreeChange = {}, jamendoId = "", onJamendoChange = {},
                matchRunning = false, onMatch = {}, onViewMatch = {}, onRename = {}, onImport = {}, onBack = {}, duplicates = 0, noCover = 4, onNoCover = { opened = true })
        }
        rule.onNodeWithText("Find duplicates").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("No song is in your library twice.", substring = true).performScrollTo()
        rule.onNodeWithText("Songs without a cover (4)").performScrollTo().assertIsEnabled().performClick()
        assertTrue(opened)
    }

    @Test fun duplicatesCountTheSureAndThePossibleOnes() {
        val a = t("1", "CALA - Slowed", "DJ", null); val b = t("2", "CALA (Slowed)", "DJ", null)
        val c = t("3", "Tide", "Kites", null)
        assertEquals(1, Smart.duplicateGroups(listOf(a, b, c), emptySet()))
        assertEquals(0, Smart.duplicateGroups(listOf(a, b, c), setOf(Smart.groupKey(listOf(a, b)))))
        assertEquals(1, Smart.duplicateGroups(listOf(c, c.copy(id = "4")), emptySet()))
    }

    @Test fun theServerPagesAddress() {
        val c = "http://10.0.0.2:4747"
        assertEquals(c, Subsonic.pageUrl("  ", c))
        assertEquals("https://onda.example.org", Subsonic.pageUrl("onda.example.org", c))
        assertEquals("http://10.0.0.2:8080", Subsonic.pageUrl("10.0.0.2:8080", c))
        assertEquals("http://onda.example.org/x", Subsonic.pageUrl("http://onda.example.org/x", c))
        assertNull(Subsonic.pageUrl("javascript://alert", c)); assertNull(Subsonic.pageUrl("file:///etc/passwd", c)); assertNull(Subsonic.pageUrl("not a page", c))
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        io.github.realkhfan.onda.data.Prefs.applyShared(ctx, mapOf("serverPage" to "onda.example.org"))
        assertEquals("onda.example.org", io.github.realkhfan.onda.data.Prefs.shared(ctx)["serverPage"])
        assertTrue("serverPage" in LinkSync.SETTINGS)
    }
}
