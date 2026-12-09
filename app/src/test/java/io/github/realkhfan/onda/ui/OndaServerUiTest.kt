package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Prefs
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.Subsonic
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** With Onda Server as the music server: Settings shows its page button instead of quality, and Library → Proton Drive lists its songs. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h914dp-xxhdpi")
class OndaServerUiTest {
    @get:Rule val rule = createComposeRule()
    private val ctx = RuntimeEnvironment.getApplication()
    private val marker get() = File(ctx.filesDir, "server_onda")

    private fun connected(onda: Boolean, version: String = "") {
        Prefs.saveServer(ctx, Subsonic.Config("http://10.0.0.2:4747", "tim", "abc", "tok"))
        if (onda) marker.writeText(version) else marker.delete()
        Server.load(ctx)
    }

    @After fun out() { Server.disconnect(ctx) }

    @Test fun ondaServerIsKnownAtStartAndOffersItsPage() {
        connected(onda = true)
        assertTrue(Server.onda.value)
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Connected to Onda Server as tim").assertIsDisplayed()
        rule.onNodeWithText("Open the server page").assertIsDisplayed()
        rule.onNodeWithText("Streaming quality").assertDoesNotExist()
        Server.disconnect(ctx)
        assertFalse(Server.onda.value)
        assertFalse("disconnecting forgets it", marker.exists())
    }

    @Test fun eachSongsDriveFileIsKeptWithTheList() {
        File(ctx.filesDir, "server_songs.json").writeText("""[{"id":"a","title":"Glass","artist":"Dunes","drive":"vol~g"},{"id":"b","title":"Tides","artist":"Lumen Trio"}]""")
        connected(onda = true)
        assertTrue(Server.songs.value.map { it.driveId } == listOf("vol~g", null))
    }

    @Test fun anotherServerKeepsItsQualityChoice() {
        connected(onda = false)
        assertFalse(Server.onda.value)
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Connected to http://10.0.0.2:4747 as tim").assertIsDisplayed()
        rule.onNodeWithText("Streaming quality").assertIsDisplayed()
        rule.onNodeWithText("Open the server page").assertDoesNotExist()
    }

    @Test fun theProtonDrivePageListsTheServersSongs() {
        fun t(id: String, title: String, artist: String, album: String = "") = Track(id, id, title, artist, album, artist, 0, 0, "Music server", null)
        val tracks = listOf(t("srv:1", "Glass", "Dunes"), t("srv:2", "Sombrero", "Night Kites", "Hats"), t("srv:3", "Tides", "Lumen Trio"))
        rule.setContent { ProtonScreen(tracks, fromServer = true, pc = null, player = null, onBack = {}, onMenu = {}, onQueue = {}, onGetAll = {}) }
        rule.onNodeWithText("3 songs · from Onda Server").assertIsDisplayed()
        rule.onNodeWithText("These play from Onda Server, at home or over your VPN.").assertIsDisplayed()
        rule.onNodeWithText("Glass").assertIsDisplayed()
        // Search: title, artist or album, any case and accents.
        rule.onNodeWithText("Search Proton Drive").performTextInput("hats")
        rule.onNodeWithText("Sombrero").assertIsDisplayed()
        rule.onNodeWithText("Glass").assertDoesNotExist()
        rule.onNodeWithText("Tides").assertDoesNotExist()
        rule.onNodeWithContentDescription("Clear the search").performClick()
        rule.onNodeWithText("Tides").assertIsDisplayed()
        rule.onNodeWithText("Search Proton Drive").performTextInput("zzz")
        rule.onNodeWithText("No song here matches “zzz”.").assertIsDisplayed()
    }

    @Test fun anEmptyServerSaysWhereToChooseFolders() {
        rule.setContent { ProtonScreen(emptyList(), fromServer = true, pc = null, player = null, onBack = {}, onMenu = {}, onQueue = {}, onGetAll = {}) }
        rule.onNodeWithText("No songs yet: choose your Drive folders on the server's page (Settings → Music server → Open the server page).")
            .assertIsDisplayed()
    }

    @Test fun anOlderServerIsToldToUpdateInsteadOfOfferingWhatItCant() {
        connected(onda = true, version = "0.1.2")
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Connected to Onda Server 0.1.2 as tim").assertIsDisplayed()
        rule.onNodeWithText("Check Proton Drive now").assertDoesNotExist()
        rule.onNodeWithText("Update Onda Server to 0.1.6 or newer", substring = true).assertIsDisplayed()
    }

    @Test fun aNewServerOffersCheckingDriveNow() {
        connected(onda = true, version = "0.1.6")
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Check Proton Drive now").assertIsDisplayed()
        rule.onNodeWithText("Update Onda Server", substring = true).assertDoesNotExist()
    }

    @Test fun aServerWithoutBackgroundRenamesIsToldToUpdate() {
        connected(onda = true, version = "0.1.4")
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Check Proton Drive now").assertIsDisplayed()
        rule.onNodeWithText("renames your Drive files and writes your edits into them in the background", substring = true).assertIsDisplayed()
    }

    @Test fun writingIntoDriveFilesNeedsANewerServer() {
        val t = Track("srv:1", "srv:1", "Glass", "Dunes", "", "Dunes", 0, 0, "Music server", null, "Dunes - Glass.mp3")
        val plan = listOf(io.github.realkhfan.onda.core.SpotifyImport.Details(t, "Glass (2024)", "Dunes", "Singles"))
        rule.setContent { WriteTagsScreen(plan, canWrite = false, onBack = {}) }
        rule.onNodeWithText("Update Onda Server to 0.1.6 or newer for this", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Write into 1 file").assertDoesNotExist()
        rule.onNodeWithText("Dunes - Glass (2024) · Singles").assertIsDisplayed()
    }
}
