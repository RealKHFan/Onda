package io.github.realkhfan.onda.core

import io.github.realkhfan.onda.core.SpotifyImport.Song
import io.github.realkhfan.onda.data.SpotifyLookup
import io.github.realkhfan.onda.data.SpotifyMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** "Use Spotify's details for your songs", precise: title words, artist words, length, album; unsure and unmapped songs listed. */
class SpotifyMatchTest {
    private fun t(id: String, title: String, artist: String, file: String = "", ms: Long = 0, album: String = "", folder: String = "Music") =
        Track(id, id, title, artist, album, artist, 0, ms, folder, null, file)

    @Test fun aFileWithoutAnArtistMatchesByTitleAndLength() {
        val spotify = listOf(Song("Hollow Hunger (Epic Version)", "B-Lion", "Epic", durationMs = 200_500), Song("Hollow Hunger", "B-Lion", "Hunger", durationMs = 180_000))
        val mine = t("a", "Hollow Hunger (Epic Version)", "Unknown artist", "Hollow Hunger (Epic Version).m4a", 201_000)
        val m = SpotifyImport.match(spotify, listOf(mine))
        assertEquals(listOf("B-Lion" to "Hollow Hunger (Epic Version)"), m.details.map { it.artist to it.title })
        // Without the length nothing tells the song is B-Lion's: you're asked.
        val unsure = SpotifyImport.match(spotify.map { it.copy(durationMs = 0) }, listOf(mine.copy(durationMs = 0)))
        assertTrue(unsure.details.isEmpty())
        assertEquals("Hollow Hunger (Epic Version)", unsure.unsure.single().options.first().title)
    }

    @Test fun wordsInTheFileNameCountInAnyOrder() {
        val spotify = listOf(Song("Hollow Hunger (Epic Version)", "B-Lion", "Epic"))
        val m = SpotifyImport.match(spotify, listOf(t("b", "b lion hollow hunger epic version", "Unknown artist", "b lion hollow hunger epic version.mp3")))
        assertEquals("B-Lion", m.details.single().artist)
        val folder = SpotifyImport.match(spotify, listOf(t("c", "Hollow Hunger Epic Version", "Unknown artist", "07 Hollow Hunger Epic Version.mp3", folder = "B-Lion")))
        assertEquals("B-Lion", folder.details.single().artist) // the artist's folder
    }

    @Test fun someoneElsesSongOrAnotherLengthIsNoMatch() {
        val spotify = listOf(Song("Glass", "Other Band", "X", durationMs = 200_000), Song("Tides", "Dunes", "Y", durationMs = 200_000))
        val m = SpotifyImport.match(spotify, listOf(t("d", "Glass", "Dunes"), t("e", "Tides", "Dunes", ms = 300_000)))
        assertTrue(m.details.isEmpty() && m.unsure.isEmpty())
        assertEquals(listOf("d", "e"), m.unmatched.map { it.id })
        assertEquals(listOf("Glass", "Tides"), m.missing.map { it.title }) // Spotify songs none of your files is
    }

    @Test fun twoSongsAboutAsGoodAreYoursToPick() {
        val spotify = listOf(Song("Intro", "Alpha", "A"), Song("Intro", "Beta", "B"))
        val m = SpotifyImport.match(spotify, listOf(t("f", "Intro", "Unknown artist", "Intro.mp3")))
        assertEquals(listOf("Alpha", "Beta"), m.unsure.single().options.map { it.artist }.sorted())
        assertTrue(m.missing.size == 2)
    }

    @Test fun featAndRemasterEndingsAndSeveralArtists() {
        val spotify = listOf(Song("Song (feat. Ana) - Remastered 2011", "Dunes, Ana", "Best"))
        val m = SpotifyImport.match(spotify, listOf(t("g", "Song", "Ana"), t("h", "Song (Live)", "Dunes")))
        assertEquals(listOf("g"), m.details.map { it.from.id }) // either artist counts; the live take isn't the studio one
        assertEquals(listOf("h"), m.unmatched.map { it.id })
    }

    @Test fun aShortTitleDoesntMatchALongerOne() {
        val spotify = listOf(Song("Love", "Dunes", "X"))
        val m = SpotifyImport.match(spotify, listOf(t("i", "Love Story Of The Sea", "Dunes")))
        assertTrue(m.details.isEmpty())
    }

    @Test fun exportifyGivesLengthAndIsrcAndSeveralArtists() {
        val csv = "Track URI,Track Name,Artist Name(s),Album Name,Album Image URL,Track Duration (ms),ISRC\n" +
            "spotify:track:1,Glass,\"Dunes,Ana\",Sand,https://i.scdn.co/image/x,201000,usabc1234567\n"
        val song = SpotifyImport.csv("Mix.csv", csv).second.single()
        assertEquals(Song("Glass", "Dunes, Ana", "Sand", durationMs = 201_000, isrc = "USABC1234567"), song) // Spotify's picture link isn't kept
        assertEquals(215_000L, SpotifyImport.localUri("spotify:local:Lumen:Sea:Tides:215")?.durationMs)
    }

    @Test fun lookupsAreRememberedAndFillLengthAndCover(): Unit = runBlocking {
        SpotifyLookup.pauseMs = 0
        val cache = File.createTempFile("lookups", ".json").also { it.delete() }
        var asked = 0
        val find: suspend (Song) -> SpotifyLookup.Found? = { s -> asked++; if (s.title == "Glass") SpotifyLookup.Found(200_000, "https://cdn.example/glass.jpg") else null }
        val songs = listOf(Song("Glass", "Dunes", "Sand"), Song("Gone", "Nobody", "X"))
        val filled = SpotifyLookup.fill(songs, cache, find = find)
        assertEquals(200_000L, filled[0].durationMs)
        assertEquals("https://cdn.example/glass.jpg", filled[0].cover)
        SpotifyLookup.fill(songs, cache, find = find)
        assertEquals(2, asked) // the second time (also for the one not found) nothing is asked again
        cache.delete()
    }

    @Test fun theJobLooksUpOnlySongsThatFitAndUsesTheirCovers() {
        SpotifyLookup.pauseMs = 0
        val asked = ArrayList<String>()
        val songs = listOf(Song("Hollow Hunger (Epic Version)", "B-Lion", "Epic"), Song("Elsewhere", "Nobody", "X"))
        SpotifyMatch.start(songs, listOf(t("j", "Hollow Hunger (Epic Version)", "Unknown artist", "Hollow Hunger (Epic Version).m4a", 200_000)),
            null, CoroutineScope(Dispatchers.Default)) { s -> asked += s.title; SpotifyLookup.Found(201_000, "https://cdn.example/hh.jpg") }
        val until = System.currentTimeMillis() + 10_000
        while (SpotifyMatch.state.value.result == null && System.currentTimeMillis() < until) Thread.sleep(20)
        val r = SpotifyMatch.state.value.result!!
        assertEquals(listOf("Hollow Hunger (Epic Version)"), asked)
        assertEquals("https://cdn.example/hh.jpg", r.details.single().cover) // sure now: the length agrees
        assertNull(r.unsure.firstOrNull())
        SpotifyMatch.clear()
    }
}
