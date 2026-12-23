package io.github.realkhfan.onda.desktop

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

@OptIn(ExperimentalTestApi::class)
class NavigationTest {
    private fun state() = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))

    /** User report: opening "Rename files from tags" from Settings and going back put Settings at the top again. */
    @Test fun settingsKeepsItsPlaceWhenYouComeBack() = runComposeUiTest {
        val s = state()
        s.local = listOf(io.github.realkhfan.onda.core.Track("file:/tmp/onda-nav/1.mp3", "file:/tmp/onda-nav/1.mp3", "Bare", "Kites", "A", "Kites", 1, 1000, "Music", null, "Kites - Bare.mp3"))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        val button = hasText("Songs without a cover", substring = true) and androidx.compose.ui.test.hasClickAction() // its songs have none
        onNodeWithTag("settings-list").performScrollToNode(button)
        waitForIdle()
        fun scrolled() = onNodeWithTag("settings-list").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scrolled()
        assertTrue(before > 0f)
        onNode(button).performClick(); waitForIdle()
        onNodeWithTag("settings-list").assertDoesNotExist()
        s.navRequest = "back"; waitForIdle()
        assertEquals(before, scrolled())
        onNode(button).assertIsDisplayed()
        // Forward goes to the page again; back once more, still in place.
        s.navRequest = "forward"; waitForIdle()
        onNodeWithTag("settings-list").assertDoesNotExist()
        s.navRequest = "back"; waitForIdle()
        assertEquals(before, scrolled())
    }

    /** The mouse's back button goes back from sidebar pages too (Settings → Search → back → Settings). */
    @Test fun sidebarPagesAreInTheHistory() = runComposeUiTest {
        val s = state()
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        s.navRequest = "search"; waitForIdle()
        onNodeWithTag("settings-list").assertDoesNotExist()
        s.navRequest = "back"; waitForIdle()
        onNodeWithTag("settings-list").assertExists()
    }

    /** User screenshot: in the small sidebar (Ctrl+B), New playlist and New folder sat side by side, off the icons' line. */
    @Test fun theSmallSidebarLinesUp() = runComposeUiTest {
        val s = state()
        val was = s.settings.compact
        s.setCompact(true)
        try {
            setContent { OndaDesktop(s, null) }
            waitForIdle()
            fun centre(n: androidx.compose.ui.test.SemanticsNodeInteraction) = n.fetchSemanticsNode().boundsInRoot.center.x
            val line = centre(onNode(androidx.compose.ui.test.hasContentDescription("Wider sidebar")))
            assertEquals(line, centre(onNodeWithTag("side-new-playlist")), 1f)
            assertEquals(line, centre(onNodeWithTag("side-new-folder")), 1f)
            assertTrue(onNodeWithTag("side-new-folder").fetchSemanticsNode().boundsInRoot.top >= onNodeWithTag("side-new-playlist").fetchSemanticsNode().boundsInRoot.bottom)
        } finally {
            s.setCompact(was)
        }
    }

    /** User report: on a smaller window it wasn't clear that Your library could scroll back up. */
    @Test fun theSidebarShowsThereIsMoreAboveOrBelow() = runComposeUiTest {
        val s = state()
        val made = (1..40).map { s.createPlaylist("Sidebar hint $it") }
        try {
            setContent { OndaDesktop(s, null) }
            waitForIdle()
            val up = androidx.compose.ui.test.hasContentDescription("Scroll to the top of your library")
            val down = androidx.compose.ui.test.hasContentDescription("Scroll to the end of your library")
            onNode(up).assertDoesNotExist()
            onNode(down).assertExists()
            onNodeWithTag("side-list").performScrollToNode(hasText("Sidebar hint 40"))
            waitForIdle()
            onNode(up).assertExists()
            onNode(up).performClick()
            waitForIdle()
            onNode(up).assertDoesNotExist()
        } finally {
            made.forEach(s::deletePlaylist)
        }
    }

    @Test fun historyGoesBackAndForthFiveStepsEachWay() {
        val forgotten = mutableListOf<String>()
        val h = History("home").apply { forget = { forgotten += it } }
        h.go("settings"); h.push("rename"); h.go("search")
        assertEquals(listOf("home", "settings", "rename", "search"), h.pages.map { it.view })
        assertEquals("settings", h.pages[2].root) // the sidebar shows Settings while on its sub-page
        h.go("search") // the same page again: nothing new
        assertEquals(4, h.pages.size)
        assertTrue(h.back()); assertEquals("rename", h.current.view)
        assertTrue(h.forward()); assertEquals("search", h.current.view)
        assertFalse(h.forward())
        h.back(); h.push("x") // going somewhere new drops what was ahead
        assertFalse(h.canForward)
        assertEquals(listOf("page3"), forgotten) // its saved state goes too
        repeat(10) { h.push("p$it") }
        assertEquals(6, h.pages.size) // the page shown and five back
        repeat(10) { h.back() }
        assertEquals(1, h.pages.size)
        assertEquals(5, h.ahead.size) // five forward
        assertEquals(setOf<String>(), forgotten.groupingBy { it }.eachCount().filter { it.value > 1 }.keys) // each key forgotten once
    }
}
