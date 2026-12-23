package io.github.realkhfan.onda.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every song row has Spotify's ⊕ (in no playlist) or a filled ✓ (in one), and both open Add to playlist. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RowButtonTest {
    @get:Rule val rule = createComposeRule()
    private val inList = Track("content://1", "content://1", "Paper Moon", "Velvet Hours", "Tides", "Velvet Hours", 1, 1000, "F", null)
    private val loose = inList.copy(id = "content://2", uri = "content://2", title = "Low Tide")

    private val liked = inList.copy(id = "content://3", uri = "content://3", title = "Night Drive")

    /** User (23 Dec): a song Liked Songs holds shows a heart, not the ✓. */
    @Test fun aPlusATickOrAHeartAndEachOpensThePicker() {
        val opened = mutableListOf<String>()
        rule.setContent {
            CompositionLocalProvider(LocalHeld provides Held(setOf(inList.id, liked.id), { opened += it }, liked = setOf(liked.id))) {
                androidx.compose.foundation.layout.Column {
                    SwipeTrackRow(inList, false, onQueue = {}, onMenu = {}) {}
                    SwipeTrackRow(loose, false, onQueue = {}, onMenu = {}) {}
                    SwipeTrackRow(liked, false, onQueue = {}, onMenu = {}) {}
                }
            }
        }
        rule.onNodeWithContentDescription("In a playlist, change playlists: Paper Moon").performClick()
        rule.onNodeWithContentDescription("Add to playlist: Low Tide").performClick()
        rule.onNodeWithContentDescription("In Liked Songs, change playlists: Night Drive").performClick()
        assertEquals(listOf(inList.id, loose.id, liked.id), opened)
    }
}
