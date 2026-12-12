package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
}
