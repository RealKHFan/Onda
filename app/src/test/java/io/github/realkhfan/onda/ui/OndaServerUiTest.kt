package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.github.realkhfan.onda.core.LinkSync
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

    private fun connected(onda: Boolean) {
        Prefs.saveServer(ctx, Subsonic.Config("http://10.0.0.2:4747", "tim", "abc", "tok"))
        if (onda) marker.createNewFile() else marker.delete()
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
        fun t(id: String, title: String, artist: String) = Track(id, id, title, artist, "", artist, 0, 0, "Music server", null)
        val tracks = driveTracks(listOf(t("srv:1", "Glass", "Dunes")), listOf(LinkSync.missingTrack(LinkSync.Library.PLACEHOLDER + "Night Kites\u001FSombrero")!!))
        rule.setContent { ProtonScreen(tracks, fromServer = true, pc = null, player = null, onBack = {}, onMenu = {}, onQueue = {}, onGetAll = {}) }
        rule.onNodeWithText("2 songs · from Onda Server").assertIsDisplayed()
        rule.onNodeWithText("These play from Onda Server, at home or over your VPN. Songs only in Your PC's Drive folders (1 song) play through Your PC.")
            .assertIsDisplayed()
        rule.onNodeWithText("Glass").assertIsDisplayed()
        rule.onNodeWithText("Sombrero").assertIsDisplayed()
    }

    @Test fun anEmptyServerSaysWhereToChooseFolders() {
        rule.setContent { ProtonScreen(emptyList(), fromServer = true, pc = null, player = null, onBack = {}, onMenu = {}, onQueue = {}, onGetAll = {}) }
        rule.onNodeWithText("No songs yet: choose your Drive folders on the server's page (Settings → Music server → Open the server page).")
            .assertIsDisplayed()
    }
}
