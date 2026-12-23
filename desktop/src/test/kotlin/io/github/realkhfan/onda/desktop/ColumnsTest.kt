package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executors

/** Backlog 5: song lists sort by clicking their columns, like Spotify; several at once, the ones further left first. */
@OptIn(ExperimentalTestApi::class)
class ColumnsTest {
    private fun t(id: String, title: String, artist: String, album: String = "A", no: Int = 0, ms: Long = 0) =
        Track(id, id, title, artist, album, artist, no, ms, "Music", null)

    @Test fun aClickGoesUpThenDownThenOff() {
        var on: Sorting = emptyMap()
        on = cycle(on, Col.TITLE); assertEquals(mapOf(Col.TITLE to true), on)
        on = cycle(on, Col.TITLE); assertEquals(mapOf(Col.TITLE to false), on)
        on = cycle(on, Col.TITLE); assertEquals(emptyMap<Col, Boolean>(), on)
    }

    @Test fun columnsFurtherLeftComeFirstWhateverOrderYouClicked() {
        val list = listOf(t("1", "b", "Zed", "B", 1), t("2", "a", "Amy", "B", 2), t("3", "c", "Amy", "A", 1), t("4", "d", "Zed", "A", 3))
        // Album clicked first, then Artist: Artist (left of Album) still leads.
        var on: Sorting = emptyMap()
        on = cycle(on, Col.ALBUM); on = cycle(on, Col.ARTIST)
        assertEquals(listOf("3", "2", "4", "1"), sorted(list, on, emptyMap()).map { it.id })
        // Artist descending, albums still ascending.
        on = cycle(on, Col.ARTIST)
        assertEquals(listOf("4", "1", "3", "2"), sorted(list, on, emptyMap()).map { it.id })
    }

    /** User (23 Dec): "multiple sorts aren't working, e.g. by title and artist". They share a column: artists, then titles A–Z. */
    @Test fun titleAndArtistTogetherGroupByArtist() {
        val list = listOf(t("1", "b", "Zed"), t("2", "a", "Zed"), t("3", "c", "Amy"), t("4", "a", "Amy"))
        var on: Sorting = emptyMap()
        on = cycle(on, Col.TITLE); on = cycle(on, Col.ARTIST)
        assertEquals(listOf(Col.ARTIST, Col.TITLE), precedence(on))
        assertEquals(listOf("4", "3", "2", "1"), sorted(list, on, emptyMap()).map { it.id })
        on = cycle(on, Col.TITLE) // titles Z→A within each artist
        assertEquals(listOf("3", "4", "1", "2"), sorted(list, on, emptyMap()).map { it.id })
    }

    @Test fun anAlbumsTrackOrderComesAfterTheOtherColumns() {
        val list = listOf(t("1", "x", "A", "One", 1, ms = 300), t("2", "y", "A", "One", 2, ms = 100))
        assertEquals(listOf("2", "1"), sorted(list, mapOf(Col.ALBUM to true, Col.LENGTH to true), emptyMap()).map { it.id })
    }

    @Test fun anAlbumKeepsItsTrackOrderEitherWay() {
        val list = listOf(t("2", "x", "A", "One", 2), t("9", "y", "A", "Two", 1), t("1", "z", "A", "One", 1))
        assertEquals(listOf("1", "2", "9"), sorted(list, mapOf(Col.ALBUM to true), emptyMap()).map { it.id })
        assertEquals(listOf("9", "1", "2"), sorted(list, mapOf(Col.ALBUM to false), emptyMap()).map { it.id })
    }

    @Test fun tiesKeepTheListsOwnOrderAndLengthAndPlaysSort() {
        val list = listOf(t("a", "s", "A", ms = 200), t("b", "s", "A", ms = 100), t("c", "s", "A", ms = 200))
        assertEquals(listOf("b", "a", "c"), sorted(list, mapOf(Col.LENGTH to true), emptyMap()).map { it.id })
        assertEquals(listOf("a", "c", "b"), sorted(list, mapOf(Col.LENGTH to false), emptyMap()).map { it.id })
        assertEquals(listOf("c", "a", "b"), sorted(list, mapOf(Col.PLAYS to false), mapOf("c" to 3, "a" to 1)).map { it.id })
        assertEquals(list, sorted(list, mapOf(Col.TITLE to true), emptyMap())) // all the same title: the list's order
    }

    @Test fun theDateAddedReadsLikeADate() {
        assertEquals("", addedOn(null)); assertEquals("", addedOn(0))
        val ms = java.time.LocalDate.of(2026, 12, 3).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("3 Dec 2026", addedOn(ms))
    }

    /** The Songs page (its own order is by title): Artist sorts A→Z, then Z→A, then off; the ⋮ sort menu is gone. */
    @Test fun clickingAColumnSortsTheSongsPage() = runComposeUiTest {
        val s = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))
        s.local = listOf(t("file:/tmp/onda-cols/1.mp3", "Col Bravo", "Artist A"), t("file:/tmp/onda-cols/2.mp3", "Col Charlie", "Artist B"),
            t("file:/tmp/onda-cols/3.mp3", "Col Alpha", "Artist C"))
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        onAllNodesWithText("Songs").onFirst().performClick(); waitForIdle()
        fun order() = listOf("Col Alpha", "Col Bravo", "Col Charlie").sortedBy { onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        val own = listOf("Col Alpha", "Col Bravo", "Col Charlie")
        assertEquals(own, order())
        assertEquals(0, onAllNodesWithText("Custom order").fetchSemanticsNodes().size)
        onNodeWithText("Artist").performClick(); waitForIdle()
        assertEquals(listOf("Col Bravo", "Col Charlie", "Col Alpha"), order())
        onNodeWithText("Artist").performClick(); waitForIdle()
        assertEquals(listOf("Col Alpha", "Col Charlie", "Col Bravo"), order())
        onNodeWithText("Artist").performClick(); waitForIdle()
        assertEquals(own, order())
        onNodeWithText("Title").performClick(); onNodeWithText("Title").performClick(); waitForIdle() // Z→A
        assertEquals(own.reversed(), order())
        onNodeWithContentDescription("Length").performClick(); waitForIdle() // the clock column takes a click too
        assertEquals(own.reversed(), order()) // all the same length: Title still decides
    }
}
