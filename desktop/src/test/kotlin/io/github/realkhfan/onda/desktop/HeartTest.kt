package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/** The heart in the player bar and the mini player opens Add to playlist instead of liking at once (the user's wish). */
@OptIn(ExperimentalTestApi::class)
class HeartTest {
    private val song = Track("file:///heart/1.flac", "file:///heart/1.flac", "Glass Harbor", "Pale Signal", "Low Tide", "Pale Signal", 1, 201_000, "Music", null)

    private fun playing(state: AppState): Player {
        val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val player = runBlocking { withContext(ui) { Player(CoroutineScope(ui), audioSink = "fakesink") } }
        runBlocking { withContext(ui) { player.restore(listOf(state.item(song)), 0, 0, false, 0) } }
        return player
    }

    @Test fun theMiniPlayersHeartAsksTheMainWindowForThePicker() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        if (state.isLiked(song.id)) state.toggleLike(song.id)
        val player = playing(state)
        var opened = false
        setContent { MiniPlayer(state, player) { opened = true } }
        onNodeWithContentDescription("Add to playlist").performClick()
        assertEquals(listOf(song.id), state.pickFor)
        assertTrue(opened)
        assertFalse(state.isLiked(song.id)) // nothing liked until you tick Liked Songs
    }

    /** A cover set while the song is queued (here or synced from the phone) shows in the player at once (user report, phone). */
    @Test fun aQueuedSongShowsItsNewCover() = runComposeUiTest {
        io.github.realkhfan.onda.data.Overrides.edit(song, song.title, song.artist, song.album, "https://covers.example/new.jpg")
        try {
            val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
            state.local = listOf(song)
            val player = playing(state) // queued as the file is, as before the edit arrived
            assertEquals(null, player.current?.art)
            player.describe = state::describe
            assertEquals("https://covers.example/new.jpg", player.shown?.art)
            assertEquals("the queue keeps its own item", null, player.current?.art)
            assertEquals(song.id, player.shown?.id)
        } finally {
            io.github.realkhfan.onda.data.Overrides.restore(song.id)
        }
    }

    /** User reports: an edit made while a song plays didn't show until it was written into the file; the queue had no own covers. */
    @Test fun anEditWhileItPlaysShowsAtOnceAlsoInTheQueue() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        state.start() // follows edits live, as the app does
        val player = playing(state)
        player.describe = state::describe
        setContent { OndaDesktop(state, player) }
        waitForIdle()
        onNodeWithContentDescription("Queue").performClick(); waitForIdle()
        try {
            io.github.realkhfan.onda.data.Overrides.edit(song, "Edited While Playing", song.artist, song.album, "https://covers.example/live.jpg")
            waitUntil(timeoutMillis = 5_000) { player.shown?.title == "Edited While Playing" }
            assertEquals("https://covers.example/live.jpg", player.shown?.art)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Edited While Playing").fetchSemanticsNodes().size >= 2 } // the player bar and the queue's Now playing
        } finally {
            io.github.realkhfan.onda.data.Overrides.restore(song.id)
        }
    }

    /** User report: the "Added to …" message pushed the whole window up. It floats at the top now; nothing moves. */
    @Test fun messagesFloatAtTheTopWithoutMovingAnything() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        val player = playing(state)
        setContent { OndaDesktop(state, player) }
        waitForIdle()
        val queue = onNodeWithContentDescription("Queue")
        val before = queue.fetchSemanticsNode().boundsInRoot
        val gym = state.createPlaylist("Floating note list")
        try {
            onNodeWithContentDescription("Add to playlist").performClick(); waitForIdle()
            // Its row in the picker, scrolled to first: the test store keeps other tests' playlists, and a click outside the
            // picker closes it.
            onAllNodesWithText("Floating note list").onLast().performScrollTo().performClick()
            onNodeWithText("Done").performClick(); waitForIdle()
            onNodeWithTag("top-note").assertExists()
            assertTrue(onNodeWithTag("top-note").fetchSemanticsNode().boundsInRoot.top < 60f) // at the very top
            assertEquals(before, queue.fetchSemanticsNode().boundsInRoot) // the player bar didn't move
        } finally {
            state.deletePlaylist(gym)
        }
    }

    @Test fun thePlayerBarsHeartOpensThePicker() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        if (!state.isLiked(song.id)) state.toggleLike(song.id)
        val player = playing(state)
        setContent { OndaDesktop(state, player) }
        val likedRows = onAllNodesWithText("Liked Songs").fetchSemanticsNodes().size
        onNodeWithContentDescription("In Liked Songs, add to playlist").performClick()
        onNodeWithText("+ New playlist").assertIsDisplayed() // the picker (the heart's tooltip says "Add to playlist" too)
        assertEquals(likedRows + 1, onAllNodesWithText("Liked Songs").fetchSemanticsNodes().size) // its first row
        assertTrue(state.isLiked(song.id)) // still liked: the heart no longer takes it away
        onNodeWithText("Done").performClick()
        // What the mini player hands over opens it in the main window too.
        state.pickFor = listOf(song.id)
        waitForIdle()
        onNodeWithText("+ New playlist").assertIsDisplayed() // the picker (the heart's tooltip says "Add to playlist" too)
        assertNull(state.pickFor)
    }

    /** Settings → Heart button: the heart opens the picker with the chosen places ticked; nothing is added until Done. */
    @Test fun theHeartOpensThePickerWithTheChosenPlacesTicked() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        if (!state.isLiked(song.id)) state.toggleLike(song.id) // liked from its menu first (the user's case)
        val gym = state.createPlaylist("Gym")
        val before = state.settings.heartTo
        try {
            state.setHeartTo(listOf(io.github.realkhfan.onda.core.HeartTo.LIKED, gym))
            assertEquals(listOf("liked", gym), Store.settings().heartTo) // kept
            assertEquals("liked,$gym", state.sharedSettings()["heartTo"]) // and synced with the phone
            val player = playing(state)
            setContent { OndaDesktop(state, player) }
            onNodeWithContentDescription("In Liked Songs, add to playlist").performClick()
            onNodeWithText("+ New playlist").assertIsDisplayed() // the picker, every time
            assertEquals(emptyList<String>(), state.playlistTracks(gym).map { it.id }) // nothing added behind your back
            onNodeWithText("Done").performClick()
            assertTrue(state.isLiked(song.id))
            assertEquals(listOf(song.id), state.playlistTracks(gym).map { it.id }) // Gym was ticked: Done added it
        } finally {
            state.setHeartTo(before)
            state.deletePlaylist(gym)
            if (state.isLiked(song.id)) state.toggleLike(song.id)
        }
    }

    /** Only in a chosen playlist (not liked): the heart still shows the song is saved. */
    @Test fun aSongInAChosenPlaylistShowsAsSaved() {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        if (state.isLiked(song.id)) state.toggleLike(song.id)
        val gym = state.createPlaylist("Gym", listOf(song.id))
        val before = state.settings.heartTo
        try {
            assertFalse(state.hearted(song.id))
            state.setHeartTo(listOf(gym))
            assertTrue(state.hearted(song.id))
        } finally {
            state.setHeartTo(before)
            state.deletePlaylist(gym)
        }
    }

    /** Full-screen lyrics shrink back to the side panel when you go to another page (the page stayed hidden behind them). */
    @Test fun goingToAnotherPageLeavesFullScreenLyrics() = runComposeUiTest {
        val state = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        state.local = listOf(song)
        val player = playing(state)
        setContent { OndaDesktop(state, player) }
        waitForIdle()
        mainClock.autoAdvance = false // the lyrics views draw every frame, so the UI is never idle: step the clock by hand
        fun step() = mainClock.advanceTimeBy(500)
        onNodeWithContentDescription("Lyrics").performClick(); step()
        onNodeWithContentDescription("Show lyrics full screen").performClick(); step()
        onNodeWithContentDescription("Back to the side panel").assertExists()
        state.navRequest = "settings"; step() // the avatar's Settings, Ctrl+, or any sidebar entry go the same way
        onNodeWithContentDescription("Back to the side panel").assertDoesNotExist()
        onNodeWithContentDescription("Show lyrics full screen").assertExists() // the side panel is still there
    }
}
