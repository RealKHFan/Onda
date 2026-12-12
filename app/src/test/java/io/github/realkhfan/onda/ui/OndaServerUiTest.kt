package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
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

    /** Drive rows swipe like every song list: right to the queue, left to a playlist (only right did before). */
    @Test fun driveRowsSwipeBothWays() {
        val t = Track("srv:1", "srv:1", "Glass", "Dunes", "", "Dunes", 0, 0, "Music server", null)
        val did = mutableListOf<String>()
        rule.setContent { ProtonScreen(listOf(t), fromServer = true, pc = null, player = null, onBack = {}, onMenu = {},
            onQueue = { did += "queue " + it.title }, onGetAll = {}, onAddTo = { did += "playlist " + it.title }) }
        rule.onNodeWithText("Glass").performTouchInput { swipeRight() }
        rule.waitForIdle()
        rule.onNodeWithText("Glass").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertTrue(did.toString(), did == listOf("queue Glass", "playlist Glass"))
    }

    private fun song(id: String, tagless: Boolean = false, identified: Subsonic.Identified? = null) =
        Subsonic.Song(id, "Track $id", "Music", "", "Music", 0, 200, null, owner = "tim", tagless = tagless, identified = identified)

    /** Identify by sound says what it does and how far it got, and offers more than the songs without names. */
    @Test fun identifyExplainsItselfAndOffersEverySong() {
        val songs = listOf(song("1"), song("2"), song("3", identified = Subsonic.Identified("Glass", "Dunes", "", 0.9)),
            song("4", identified = Subsonic.Identified("", "", "", 0.0, none = true)))
        val view = Subsonic.identifyView(songs, "tim", emptySet(), "srv:")
        val shown = songs.associate { "srv:" + it.id to Track("srv:" + it.id, "", it.title, it.artist, "", it.artist, 0, 0, "", null) }
        val found = listOf(io.github.realkhfan.onda.core.SpotifyImport.Details(shown.getValue("srv:3"), "Glass", "Dunes", "Singles"))
        rule.setContent { IdentifyScreen(view, found, shown, can = true, onBack = {}) }
        rule.onNodeWithText("Your Proton Drive: 4 songs").assertIsDisplayed()
        rule.onNodeWithText("0 with no title or artist in their tags").assertIsDisplayed()
        rule.onNodeWithText("2 checked so far: 1 found by AcoustID · 1 not known to it").assertIsDisplayed()
        rule.onNodeWithText("Check 2 songs not checked yet").assertIsDisplayed()
        rule.onNodeWithText("Check all 4 songs again").assertExists()
        rule.onNodeWithText("Different from your details (1)").assertExists()
        rule.onNodeWithText("Not known to AcoustID (1)").assertExists()
        @OptIn(com.github.takahirom.roborazzi.ExperimentalRoborazziApi::class)
        com.github.takahirom.roborazzi.captureScreenRoboImage("screenshots/identify.png")
        rule.onNodeWithText("Show them").performClick()
        rule.onNodeWithText("Music - Track 4").assertExists()
    }

    @Test fun nothingCheckedYetStillOffersToCheckEverySong() {
        val view = Subsonic.identifyView(listOf(song("1"), song("2")), "tim", emptySet(), "srv:")
        rule.setContent { IdentifyScreen(view, emptyList(), emptyMap(), can = true, onBack = {}) }
        rule.onNodeWithText("0 checked so far: 0 found by AcoustID · 0 not known to it").assertIsDisplayed()
        rule.onNodeWithText("Check 2 songs not checked yet").assertIsDisplayed()
        rule.onNodeWithText("Every Drive song of yours has tags that name it", substring = true).assertDoesNotExist() // the old dead end
        rule.onNodeWithText("Check all", substring = true).assertDoesNotExist()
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
        rule.onNodeWithText("Update Onda Server to 0.1.7 or newer", substring = true).assertIsDisplayed()
    }

    @Test fun aNewServerOffersCheckingDriveNow() {
        connected(onda = true, version = "0.1.7")
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Check Proton Drive now").assertIsDisplayed()
        rule.onNodeWithText("Update Onda Server", substring = true).assertDoesNotExist()
    }

    @Test fun aServerWithoutBackgroundRenamesIsToldToUpdate() {
        connected(onda = true, version = "0.1.4")
        rule.setContent { ServerSection() }
        rule.onNodeWithText("Check Proton Drive now").assertIsDisplayed()
        rule.onNodeWithText("renames your Drive files and writes your edits and covers into them", substring = true).assertIsDisplayed()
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
