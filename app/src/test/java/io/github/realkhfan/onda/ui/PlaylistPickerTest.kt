package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import io.github.realkhfan.onda.data.PlaylistStore
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Add to playlist like Spotify: every playlist with a box, several at once, untick to take out, Liked Songs too. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaylistPickerTest {
    @get:Rule val rule = createComposeRule()
    private val road = PlaylistStore.Playlist("p1", "Road trip", trackIds = listOf("s1"))
    private val gym = PlaylistStore.Playlist("p2", "Gym", trackIds = emptyList())
    private val calm = PlaylistStore.Playlist("p3", "Calm evenings", trackIds = emptyList())

    @Test fun tickSeveralUntickOneAndLike() {
        var done: PlaylistPicks? = null
        rule.setContent {
            AddToPlaylistSheet(listOf(road, gym, calm), { null }, listOf("s1"), liked = emptySet(), onDismiss = {}, onDone = { done = it }, onCreate = {})
        }
        rule.onNodeWithText("Road trip").assertIsOn() // it's there already
        rule.onNodeWithText("Gym").assertIsOff()
        rule.onNodeWithText("Road trip").performScrollTo().performClick()
        rule.onNodeWithText("Gym").performScrollTo().performClick()
        rule.onNodeWithText("Calm evenings").performScrollTo().performClick()
        rule.onNodeWithText("Liked Songs").performScrollTo().performClick()
        rule.onNodeWithText("Done").performClick()
        val p = done!!
        assertEquals(listOf("Gym", "Calm evenings"), p.add.map { it.name })
        assertEquals(listOf("Road trip"), p.remove.map { it.name })
        assertEquals(true, p.like)
        assertEquals("Added to 2 playlists · Removed from Road trip · Saved to Liked Songs", p.note(1))
    }

    /** The heart: the places chosen in Settings start ticked, and Done adds the song there. */
    @Test fun theHeartsPlacesStartTicked() {
        var done: PlaylistPicks? = null
        rule.setContent {
            AddToPlaylistSheet(listOf(road, gym, calm), { null }, listOf("s9"), liked = emptySet(), onDismiss = {}, onDone = { done = it }, onCreate = {},
                preTick = listOf("liked", gym.id))
        }
        rule.onNodeWithText("Gym").assertIsOn()
        rule.onNodeWithText("Road trip").assertIsOff()
        rule.onNodeWithText("Done").performClick()
        val p = done!!
        assertEquals(listOf("Gym"), p.add.map { it.name })
        assertEquals(true, p.like)
    }

    @Test fun findAPlaylistAndCatalogSongsHaveNoLikedSongs() {
        rule.setContent {
            AddToPlaylistSheet(listOf(road, gym, calm), { null }, listOf("dz:1"), liked = null, onDismiss = {}, onDone = {}, onCreate = {})
        }
        rule.onNodeWithText("Liked Songs").assertDoesNotExist()
        rule.onNodeWithText("Find a playlist").performTextInput("calm")
        rule.onNodeWithText("Calm evenings").assertIsOff()
        rule.onNodeWithText("Gym").assertDoesNotExist()
        assertEquals("Added 3 songs to Gym", PlaylistPicks(listOf(gym), emptyList(), null).note(3))
        assertEquals(null, PlaylistPicks(emptyList(), emptyList(), null).note(1))
    }
}
