package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MouseButtonsTest {
    /** On Linux the thumb wheel comes as Compose's buttons 3/4 ("Back"/"Forward"!), the side buttons as 5/6. */
    @Test fun whatEachButtonDoes() {
        assertEquals(listOf(0, 0, 0, 0, 0, -1, 1, -1, 1), (0..8).map(MouseButtons::step))
        assertEquals(listOf(0, 0, 0, -1, 1, 0, 0), (0..6).map(MouseButtons::sideways))
    }

    /** User wish: the MX Master 3S's thumb wheel scrolls Home's rows sideways (each notch: a press of button index 4 = right). */
    @Test fun theThumbWheelScrollsARowSideways() = runComposeUiTest {
        setContent {
            ScrollRow { items(30) { i -> androidx.compose.material3.Text("Card $i", androidx.compose.ui.Modifier.width(120.dp)) } }
        }
        waitForIdle()
        val before = onNodeWithText("Card 0").fetchSemanticsNode().boundsInRoot.left
        onAllNodesWithTag("scroll-row").onFirst().performMouseInput { moveTo(center); press(MouseButton(4)); release(MouseButton(4)) }
        mainClock.advanceTimeBy(1000); waitForIdle()
        val after = runCatching { onNodeWithText("Card 0").fetchSemanticsNode().boundsInRoot.left }.getOrDefault(Float.NEGATIVE_INFINITY)
        assertTrue("the row moved left: $before → $after", after < before - 50)
        onAllNodesWithTag("scroll-row").onFirst().performMouseInput { press(MouseButton(3)); release(MouseButton(3)) } // and back
        mainClock.advanceTimeBy(1000); waitForIdle()
        assertEquals(before, onNodeWithText("Card 0").fetchSemanticsNode().boundsInRoot.left, 1f)
    }
}
