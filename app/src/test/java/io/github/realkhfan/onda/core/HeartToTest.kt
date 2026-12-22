package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** The heart opens Add to playlist with the places chosen in Settings ticked (both apps share this). */
class HeartToTest {
    private val exists = setOf("gym", "car")::contains

    @Test fun nothingChosenTicksWhereTheSongAlreadyIs() =
        assertEquals(setOf("gym") to false, HeartTo.ticks(setOf("gym"), false, emptyList(), exists, canLike = true))

    @Test fun theChosenPlacesStartTicked() {
        assertEquals(setOf("gym", "car") to true, HeartTo.ticks(emptySet(), false, listOf("liked", "gym", "car"), exists, canLike = true))
        // User report: liked from the menu, then the heart added it to "Every song" silently. Now it's ticked, and Done adds it.
        assertEquals(setOf("car") to true, HeartTo.ticks(emptySet(), true, listOf("liked", "car"), exists, canLike = true))
    }

    @Test fun aDeletedPlaylistAndLikedWhereItCantBeAreSkipped() {
        assertEquals(setOf("car") to false, HeartTo.ticks(emptySet(), false, listOf("gone", "car", "liked"), exists, canLike = false))
    }

    @Test fun readsAndWritesItsSetting() {
        assertEquals(listOf("liked", "gym"), HeartTo.parse(" liked, gym ,,liked"))
        assertEquals(emptyList<String>(), HeartTo.parse(null))
        assertEquals("liked,gym", HeartTo.text(listOf("liked", "gym", "gym")))
        assertEquals(listOf("liked", "gym"), HeartTo.parse(HeartTo.text(listOf("liked", "gym"))))
    }

    @Test fun saysWhatItDoes() {
        assertEquals("Opens Add to playlist, so you pick each time.", HeartTo.describe(emptyList()) { null })
        assertEquals("Opens Add to playlist with Liked Songs, Gym already ticked: Done adds it there.",
            HeartTo.describe(listOf("liked", "gym", "gone")) { if (it == "gym") "Gym" else null })
        assertEquals("Opens Add to playlist, so you pick each time.", HeartTo.describe(listOf("gone")) { null })
    }
}
