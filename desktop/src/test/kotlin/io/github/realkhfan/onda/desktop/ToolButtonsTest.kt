package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Overrides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Test
import java.util.concurrent.Executors

/** Backlog 17 (user: "match new songs should be grayed out if no new songs are there, same to rename files from tags and so on"). */
@OptIn(ExperimentalTestApi::class)
class ToolButtonsTest {
    private fun song(n: Int) = "file:/tmp/onda-tools-grey/Grey Artist - Grey Song $n.mp3".let {
        Track(it, it, "Grey Song $n", "Grey Artist", "Grey Album", "Grey Artist", n, 1000, "Music", null, "Grey Artist - Grey Song $n.mp3")
    }

    @Test fun toolsWithNothingToDoAreGreyedOutAndSayWhy() = runComposeUiTest {
        val s = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        val first = song(1)
        Overrides.keep(listOf(first.id)) // already matched
        s.local = listOf(first) // already named "Artist - Title", no edits
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        onNodeWithTag("settings-list").performScrollToNode(hasText("Match all songs"))
        onNodeWithText("Match new songs").assertIsNotEnabled()
        onNodeWithText("Rename files from tags").assertIsNotEnabled()
        onNodeWithText("Write your edits into the files").assertIsNotEnabled()
        onNodeWithText("No new songs since the last match.", substring = true).assertExists()
        // A new song: the button opens again, with how many.
        s.local = listOf(first, song(2)); waitForIdle()
        onNodeWithText("Match new songs (1)").assertIsEnabled()
    }
}
