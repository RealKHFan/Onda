package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Subsonic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/** The user's report on 0.34.0's song lists (23 Dec): header alignment, Plays 0, hearts on liked rows, the search in the header. */
@OptIn(ExperimentalTestApi::class)
class ListPolishTest {
    private fun song(n: Int, ms: Long) = "file:/tmp/onda-polish/$n.mp3".let { Track(it, it, "Polish Song $n", "Polish Artist $n", "Polish Album", "Polish Artist $n", n, ms, "Music", null, "$n.mp3") }

    @Test fun aPlaylistsHeaderLinesUpWithItsRowsAndShowsPlaysAndHearts() = runDesktopComposeUiTest(1600, 900) {
        val s = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        val songs = listOf(song(1, 76_000), song(2, 89_000), song(3, 135_000))
        s.local = songs
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        // The test store keeps playlists between runs: earlier ones go, so this one's sidebar entry is in view.
        val name = "Polish list"
        val id = runOnIdle {
            s.collection.playlists.filter { it.name.startsWith(name) }.forEach { s.deletePlaylist(it.id) }
            s.setCompact(false)
            if (!s.isLiked(songs[0].id)) s.toggleLike(songs[0].id)
            s.createPlaylist(name, songs.map { it.id })
        }
        waitForIdle()
        onAllNodesWithText(name).onFirst().performScrollTo().performClick(); waitForIdle()
        // The draggable rows end in a handle: the header leaves room for it, so each heading sits over its column.
        val head = onNodeWithText("Plays", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        val zero = onAllNodesWithText("0", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot.left }
        assertTrue("Plays shows 0 for songs never played", zero.isNotEmpty())
        assertTrue("heading at $head, plays at $zero", zero.all { kotlin.math.abs(it - head) < 6f })
        val clock = onNodeWithContentDescription("Length").fetchSemanticsNode().boundsInRoot.left
        val length = onNodeWithText("1:16", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        assertTrue("length heading at $clock, value at $length", kotlin.math.abs(clock - length) < 6f)
        // A liked song's row has a heart, the others a ✓ (they're in this playlist).
        assertEquals(1, onAllNodesWithContentDescription("In Liked Songs, change playlists").fetchSemanticsNodes().size)
        assertEquals(2, onAllNodesWithContentDescription("In a playlist, change playlists").fetchSemanticsNodes().size)
        runOnIdle { s.deletePlaylist(id); s.toggleLike(songs[0].id) }
    }

    @Test fun theSearchOpensInTheHeaderWithoutMovingTheList() = runDesktopComposeUiTest(1600, 900) {
        val s = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        s.local = listOf(song(1, 76_000), song(2, 89_000), song(3, 135_000))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onAllNodesWithText("Songs").onFirst().performClick(); waitForIdle()
        val before = onNodeWithText("Polish Song 1").fetchSemanticsNode().boundsInRoot.top
        onAllNodesWithContentDescription("Find in this list").onFirst().performClick(); waitForIdle()
        val box = onNodeWithTag("list-search").fetchSemanticsNode().boundsInRoot
        // In the header row: left of the search button, Add to the queue (with a player) and Shuffle.
        val icon = onAllNodesWithContentDescription("Find in this list").onFirst().fetchSemanticsNode().boundsInRoot
        val shuffle = onNodeWithText("Shuffle", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the search sits in the header: $box, $icon, $shuffle", box.right <= icon.left && icon.right <= shuffle.left && box.bottom < before)
        assertEquals(before, onNodeWithText("Polish Song 1").fetchSemanticsNode().boundsInRoot.top, 1f)
        assertEquals(0, onAllNodesWithText("Filter your songs").fetchSemanticsNodes().size)
        onNodeWithTag("list-search").performTextInput("Song 2"); waitForIdle()
        assertEquals(0, onAllNodesWithText("Polish Song 1").fetchSemanticsNodes().size)
        onNodeWithText("Polish Song 2").assertExists()
    }

    @Test fun driveSongsGetTheirDateAddedFromTheServer() {
        assertEquals(1_763_197_920_000L, Subsonic.instant("2025-11-15T09:12:00Z"))
        assertEquals(1_763_197_920_000L, Subsonic.instant("2025-11-15T09:12:00.000Z"))
        assertEquals(1_763_197_920_000L, Subsonic.instant("2025-11-15T10:12:00+01:00"))
        assertEquals(0L, Subsonic.instant(null)); assertEquals(0L, Subsonic.instant("soon"))
        val song = Subsonic.Song("s1", "T", "A", "Al", "A", 1, 60, null, created = 1_763_197_920_000L)
        assertEquals(1_763_197_920_000L, Subsonic.songFrom(Subsonic.songJson(song)).created) // kept between starts
    }
}
