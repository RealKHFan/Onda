package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchTest {

    @Test fun normStripsBracketsFeatAndPunctuation() {
        assertEquals("dopa", Match.norm("Dopa (feat. Someone) [Remastered]"))
        assertEquals("song", Match.norm("Song feat. Other Artist"))
        assertEquals("crystals", Match.norm("CRYSTALS!"))
    }

    @Test fun normKeepsNonLatinScripts() {
        assertEquals("ドーパ", Match.norm("ドーパ"))
    }

    @Test fun sameMatchesCaseAndArtistLists() {
        assertTrue(Match.same("CRYSTALS", "PR1SVX", "Crystals", "PR1SVX"))
        assertTrue(Match.same("Dopa", "takayan", "Dopa", "takayan, Other"))
    }

    @Test fun mergeKeepsPrimaryAndAddsOnlyMissingSongs() {
        val dz = listOf(RemoteTrack(1, "Toy", "takayan", "", null, "p", 0))
        val apple = listOf(
            RemoteTrack(9, "Toy", "Takayan", "", null, "p", 0, Source.ITUNES), // same song, different catalog
            RemoteTrack(10, "Slave Dog", "Takayan", "", null, "p", 0, Source.ITUNES),
        )
        assertEquals(listOf("dz:1", "it:10"), Match.mergeTracks(dz, apple).map { it.key })
    }

    @Test fun localCopyWinsOverServerCopy() {
        fun t(id: String, title: String, artist: String) = Track(id, "u", title, artist, "A", artist, 0, 1000, "F", null)
        val local = listOf(t("content://1", "Toy", "takayan"))
        val server = listOf(t("srv:9", "Toy", "Takayan"), t("srv:10", "Underdog", "takayan"))
        assertEquals(listOf("content://1", "srv:10"), Match.mergeLibrary(local, server).map { it.id })
        assertEquals(local, Match.mergeLibrary(local, emptyList()))
    }

    @Test fun sourceKeysRoundTripAndIgnoreLocalIds() {
        assertEquals(Source.ITUNES to 10L, Source.parse("it:10"))
        assertEquals(Source.DEEZER to 5L, Source.parse("dz:5"))
        assertEquals(null, Source.parse("content://com.android.externalstorage/doc/1"))
    }

    @Test fun sameRejectsDifferentTitlesOrArtists() {
        assertFalse(Match.same("Dopa", "takayan", "Dopamine", "takayan"))
        assertFalse(Match.same("Dopa", "takayan", "Dopa", "Someone Else"))
        assertFalse(Match.same("", "takayan", "", "takayan"))
    }

    @Test fun titlesFindsWhatComparingEverySongFinds() {
        val library = (0 until 3000).map { i ->
            Track("id$i", "u$i", if (i % 3 == 0) "Song ${i / 3} (Remastered)" else "Song ${i / 3}", "Artist ${i % 50}", "", "", 0, 0, "", null)
        }
        val titles = Match.Titles(library)
        val asks = (0 until 1200).map { i -> "song ${i}" to "artist ${(i * 3) % 50}" } + listOf("Nothing" to "Nobody", "" to "")
        for ((title, artist) in asks) {
            assertEquals("$title / $artist", library.firstOrNull { Match.same(it.title, it.artist, title, artist) }, titles.find(title, artist))
        }
    }

    @Test fun titlesIsQuickForBigPlaylists() {
        // Opening Home looked up every playlist song against every song: 2000 lookups in a 2500-song library froze the PC for 16 s.
        val library = (0 until 2500).map { i -> Track("id$i", "u$i", "Song $i", "Artist ${i % 300}", "", "", 0, 0, "", null) }
        val start = System.nanoTime()
        val titles = Match.Titles(library)
        repeat(2000) { titles.find("Remote Song $it", "Remote Artist ${it % 200}") }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $ms ms", ms < 1500)
    }
}
