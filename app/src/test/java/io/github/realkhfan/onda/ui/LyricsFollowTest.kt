package io.github.realkhfan.onda.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import io.github.realkhfan.onda.core.LyricLine
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Lyrics follow the sung line, stay where you scroll them (up or down alike), and follow again a few seconds after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LyricsFollowTest {
    @get:Rule val rule = createComposeRule()
    private val lines = (0 until 40).map { LyricLine(it * 5_000L, "Made-up line $it") }
    private var pos by mutableLongStateOf(0L)

    private fun show(at: Int) {
        pos = at * 5_000L
        // Inside Robolectric's 320×470 dp screen.
        rule.setContent { Box(Modifier.width(320.dp).height(400.dp)) { SyncedLyrics(lines, pos, 1f) { pos = it } } }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
    }

    /** The song moves on (on the UI thread, as the player would). */
    private fun at(ms: Long) {
        rule.runOnUiThread { pos = ms }
        rule.waitForIdle() // taken in, before time moves on
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    private fun settle(ms: Long = 1_000) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }

    private fun scroll(up: Boolean) = repeat(3) {
        rule.onNodeWithTag("lyrics").performTouchInput { if (up) swipeDown() else swipeUp() }
        settle(300)
    }

    @Test fun scrollingUpNearTheEndStaysUntilYouLetGoAWhile() {
        show(30)
        rule.onNodeWithText("Made-up line 30").assertIsDisplayed()
        scroll(up = true)
        at(31 * 5_000L) // the next line comes: it doesn't pull you back down
        settle()
        rule.onNodeWithText("Made-up line 31").assertIsNotDisplayed()
        settle(LYRICS_RESUME_MS)
        rule.onNodeWithText("Made-up line 31").assertIsDisplayed()
        // Following on: Onda's own scrolling doesn't count as yours.
        at(38 * 5_000L)
        settle()
        rule.onNodeWithText("Made-up line 38").assertIsDisplayed()
    }

    @Test fun scrollingDownNearTheStartWorksTheSameWay() {
        show(3)
        rule.onNodeWithText("Made-up line 3").assertIsDisplayed()
        scroll(up = false)
        at(4 * 5_000L)
        settle()
        rule.onNodeWithText("Made-up line 4").assertIsNotDisplayed()
        settle(LYRICS_RESUME_MS)
        rule.onNodeWithText("Made-up line 4").assertIsDisplayed()
    }

    @Test fun tappingALineFollowsAtOnce() {
        show(30)
        scroll(up = true)
        settle(1_500) // the fling has stopped (a tap during it would only stop it), the 4 s haven't passed
        rule.onNodeWithTag("lyrics").performTouchInput { click(androidx.compose.ui.geometry.Offset(40f, 80f)) } // seeks to that line
        settle()
        at(36 * 5_000L) // following again at once: no waiting
        settle()
        rule.onNodeWithText("Made-up line 36").assertIsDisplayed()
    }
}
