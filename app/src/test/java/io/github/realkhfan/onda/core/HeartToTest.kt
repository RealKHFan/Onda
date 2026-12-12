package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Where the heart adds a song, as chosen in Settings (both apps share this). */
class HeartToTest {
    private val playlists = mapOf("gym" to setOf("s1"), "car" to emptySet<String>())
    private fun missing(chosen: List<String>, song: String, liked: Set<String> = emptySet()) =
        HeartTo.missing(chosen, playlists::containsKey) { if (it == HeartTo.LIKED) song in liked else song in playlists.getValue(it) }

    @Test fun nothingChosenOpensThePicker() = assertEquals(emptyList<String>(), missing(emptyList(), "s1"))

    @Test fun addsOnlyWhereTheSongIsntYet() {
        assertEquals(listOf("liked", "car"), missing(listOf("liked", "gym", "car"), "s1"))
        assertEquals(listOf("gym", "car"), missing(listOf("liked", "gym", "car"), "s2", liked = setOf("s2")))
    }

    @Test fun inAllOfThemAlreadyOpensThePicker() = assertEquals(emptyList<String>(), missing(listOf("liked", "gym"), "s1", liked = setOf("s1")))

    @Test fun aDeletedPlaylistIsSkipped() {
        assertEquals(listOf("car"), missing(listOf("gone", "car"), "s1"))
        assertEquals(emptyList<String>(), missing(listOf("gone"), "s1")) // only a deleted one: the picker, never nothing at all
    }

    @Test fun readsAndWritesItsSetting() {
        assertEquals(listOf("liked", "gym"), HeartTo.parse(" liked, gym ,,liked"))
        assertEquals(emptyList<String>(), HeartTo.parse(null))
        assertEquals("liked,gym", HeartTo.text(listOf("liked", "gym", "gym")))
        assertEquals(listOf("liked", "gym"), HeartTo.parse(HeartTo.text(listOf("liked", "gym"))))
    }

    @Test fun saysWhatItDoes() {
        assertEquals("Opens Add to playlist, so you pick each time.", HeartTo.describe(emptyList()) { null })
        assertEquals("Adds the song to Liked Songs, Gym. Tap it again on a song that's already there to change its playlists.",
            HeartTo.describe(listOf("liked", "gym", "gone")) { if (it == "gym") "Gym" else null })
        assertEquals("Opens Add to playlist, so you pick each time.", HeartTo.describe(listOf("gone")) { null })
    }
}
