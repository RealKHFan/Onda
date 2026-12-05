package io.github.realkhfan.onda.ui

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Test

/** The heart in the player while this phone controls the PC: the PC's song is found among this phone's Liked Songs. */
class LikeWhilePcPlaysTest {
    private fun t(id: String, title: String, artist: String) = Track(id, id, title, artist, "", artist, 0, 0, "Music", null)
    private val mine = t("content://glass", "Glass", "Dunes")
    private val server = t("srv:9", "Tides", "Lumen Trio")
    private val library = listOf(mine, server)
    private val byId = library.associateBy { it.id }

    /** What the Liked sync stores here for a song liked on the PC. */
    private fun syncedId(title: String, artist: String) = LinkSync.Library(library, library, emptyMap()).id(LinkSync.Song(null, title, artist))

    @Test fun aPcSongYouHaveHereIsYourCopy() {
        val id = likeIdFor("file:/home/tim/Music/Dunes - Glass.mp3", "Glass", "Dunes", remote = true, byId, library, library)
        assertEquals("content://glass", id)
        assertEquals(syncedId("Glass", "Dunes"), id)
    }

    @Test fun aSongOnlyOnThePcIsThePcSongByName() {
        val id = likeIdFor("file:/home/tim/Music/Night Kites - Sombrero.flac", "Sombrero", "Night Kites", remote = true, byId, library, library)
        assertEquals(LinkSync.Library.PLACEHOLDER + "Night Kites\u001FSombrero", id)
        assertEquals(syncedId("Sombrero", "Night Kites"), id)
    }

    @Test fun theSameServerSongHasTheSameIdOnBoth() {
        assertEquals("srv:9", likeIdFor("srv:9", "Tides", "Lumen Trio", remote = true, byId, library, library))
    }

    @Test fun playingHereTheIdIsYourOwn() {
        assertEquals("deezer:1", likeIdFor("deezer:1", "Glass", "Dunes", remote = false, byId, library, library))
        assertEquals(null, likeIdFor(null, "", "", remote = true, byId, library, library))
    }
}
