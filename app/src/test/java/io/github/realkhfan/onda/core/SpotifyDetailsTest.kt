package io.github.realkhfan.onda.core

import io.github.realkhfan.onda.core.SpotifyImport.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Use Spotify's details for your songs": your files and Drive songs get the names they had in Spotify. */
class SpotifyDetailsTest {
    private fun t(id: String, title: String, artist: String, album: String = "", file: String = "") =
        Track(id, id, title, artist, album, artist, 0, 200_000, "Music", null, file)

    @Test fun yourSongsGetSpotifysNamesCaseAndAll() {
        val spotify = listOf(Song("All humans are Menhera", "takayan", "Menhera EP"), Song("Bad example", "takayan", "Bad example"))
        val mine = listOf(t("a", "All Humans Are Menhera", "Takayan", "Unknown album"), t("b", "Bad example", "takayan", "Bad example"))
        val d = SpotifyImport.details(spotify, mine)
        assertEquals(listOf("a"), d.map { it.from.id }) // b already has Spotify's details
        assertEquals(Triple("All humans are Menhera", "takayan", "Menhera EP"), d[0].let { Triple(it.title, it.artist, it.album) })
    }

    @Test fun aFileWithoutTagsMatchesByItsName() {
        val spotify = listOf(Song("THE FLOOR IS LAVA!", "Daegho", "LAVA"), Song("a lot", "21 Savage", "i am > i was"))
        val mine = listOf(t("c", "Track 01", "Unknown artist", file = "DAEGHO - THE FLOOR IS LAVA!.m4a"),
            t("d", "03", "Unknown artist", file = "21 Savage - a lot.mp3"))
        val d = SpotifyImport.details(spotify, mine).associateBy { it.from.id }
        assertEquals("Daegho", d["c"]?.artist)
        assertEquals("21 Savage", d["d"]?.artist) // a number that's part of the artist stays
        assertEquals(listOf("THE FLOOR IS LAVA!" to "Daegho"), SpotifyImport.fileNameParts("01 Daegho - THE FLOOR IS LAVA!.m4a").drop(1).map { it })
    }

    @Test fun versionsStayApartAndTheSameAlbumWins() {
        val spotify = listOf(Song("Glass - Live", "Dunes", "Live at Home"), Song("Glass", "Dunes", "Singles"), Song("Glass", "Dunes", "Best of"))
        val mine = listOf(t("e", "glass", "DUNES", "Best Of"), t("f", "Glass (Live)", "dunes", "Live at Home"))
        val d = SpotifyImport.details(spotify, mine).associateBy { it.from.id }
        assertEquals("Best of", d["e"]?.album) // the album you have, Spotify's spelling
        assertEquals("Glass", d["e"]?.title)
        assertEquals("Glass - Live", d["f"]?.title) // the live one stays live
    }

    @Test fun spotifysOwnLocalFilesAndUnknownSongsChangeNothing() {
        val spotify = listOf(Song("tides", "lumen trio", "sea", local = true), Song("Other", "Someone", "X"))
        val mine = listOf(t("g", "Tides", "Lumen Trio", "Sea"))
        assertTrue(SpotifyImport.details(spotify, mine).isEmpty())
        // No album on Spotify's side: yours stays.
        assertEquals("Sea", SpotifyImport.details(listOf(Song("TIDES", "Lumen Trio", "")), mine).single().album)
    }
}
