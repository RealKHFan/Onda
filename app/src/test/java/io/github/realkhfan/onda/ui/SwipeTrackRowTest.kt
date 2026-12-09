package io.github.realkhfan.onda.ui

import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.test.swipe
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A song row: right adds it to the queue, left to a playlist. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SwipeTrackRowTest {
    @get:Rule val rule = createComposeRule()
    private val did = mutableListOf<String>()
    private val song = Track("s1", "content://s1", "Tides", "Lumen Trio", "Sea", "Lumen Trio", 0, 180_000, "", null, "")

    private fun row(missing: Boolean = false) = rule.setContent {
        Box(Modifier.width(360.dp).testTag("row")) {
            SwipeTrackRow(song, false, onQueue = { did += "queue" }, onMenu = {}, missing = missing, onAddTo = { did += "playlist" }) { did += "play" }
        }
    }

    @Test fun rightQueuesLeftAddsToAPlaylist() {
        row()
        rule.onNodeWithTag("row").performTouchInput { swipeRight() }
        rule.waitForIdle()
        rule.onNodeWithTag("row").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(listOf("queue", "playlist"), did)
    }

    @Test fun aSongOnlyOnYourPcCanOnlyGoIntoAPlaylist() {
        row(missing = true)
        rule.onNodeWithTag("row").performTouchInput { swipeRight() }
        rule.waitForIdle()
        rule.onNodeWithTag("row").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertEquals(listOf("playlist"), did)
    }

    @Test fun scrollingPastARowWithASidewaysWobbleDoesNothingToIt() {
        // A list to scroll: the finger goes up a lot and sideways a little (as thumbs do).
        rule.setContent {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.width(360.dp).height(600.dp).testTag("list")) {
                items(40) { i -> SwipeTrackRow(song.copy(id = "s$i"), false, onQueue = { did += "queue$i" }, onMenu = {}, onAddTo = { did += "playlist$i" }) { did += "play$i" } }
            }
        }
        rule.onNodeWithTag("list").performTouchInput {
            swipe(androidx.compose.ui.geometry.Offset(60f, 500f), androidx.compose.ui.geometry.Offset(330f, 300f), durationMillis = 300)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("list").performTouchInput {
            swipe(androidx.compose.ui.geometry.Offset(300f, 500f), androidx.compose.ui.geometry.Offset(60f, 150f), durationMillis = 300)
        }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), did)
        // A clear sideways swipe still works in the list.
        rule.onNodeWithTag("list").performTouchInput { swipe(androidx.compose.ui.geometry.Offset(20f, 30f), androidx.compose.ui.geometry.Offset(340f, 40f), durationMillis = 300) }
        rule.waitForIdle()
        assertEquals(1, did.size)
        assertTrue(did[0], did[0].startsWith("queue"))
    }

    @Test fun aSwipeMustBeClearlySideways() {
        row()
        // Up and to the right at once (a thumb starting to scroll): not a swipe, though it goes far enough sideways.
        rule.onNodeWithTag("row").performTouchInput {
            swipe(androidx.compose.ui.geometry.Offset(20f, centerY), androidx.compose.ui.geometry.Offset(width - 20f, centerY - 250f), durationMillis = 300)
        }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), did)
        rule.onNodeWithTag("row").performTouchInput { swipe(androidx.compose.ui.geometry.Offset(20f, centerY), androidx.compose.ui.geometry.Offset(width - 20f, centerY + 30f), durationMillis = 300) }
        rule.waitForIdle()
        assertEquals(listOf("queue"), did) // a slight slope is still a swipe
    }
}
