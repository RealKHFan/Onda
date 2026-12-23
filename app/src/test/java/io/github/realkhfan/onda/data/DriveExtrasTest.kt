package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.SpotifyImport
import io.github.realkhfan.onda.core.Track
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** What Onda Server 0.1.7 adds to a song (loudness, lyrics, cover written, AcoustID's answer), kept between starts; covers to write. */
class DriveExtrasTest {
    private val song = """{"subsonic-response":{"status":"ok","searchResult3":{"song":[{"id":"a","title":"Track 01","artist":"Music","parent":"tim",
        "replayGain":{"trackGain":-6.5,"trackPeak":0.98},"ondaLyrics":true,"ondaCoverFrom":"https://pictures.example/a.jpg",
        "ondaIdentified":{"title":"Glass Harbour","artist":"Dune Choir","album":"Harbour","score":0.93},"ondaTagless":true},
        {"id":"b","title":"Plain","artist":"Someone","ondaIdentified":{"none":true}}]}}}"""

    @Test fun theNewFieldsAreReadAndKept() {
        val (a, b) = Subsonic.parseSongs(Subsonic.unwrap(song))
        assertEquals(-6.5 to 0.98, a.gain to a.peak)
        assertTrue(a.lyrics && a.tagless)
        assertEquals("https://pictures.example/a.jpg", a.coverFrom)
        assertEquals(Subsonic.Identified("Glass Harbour", "Dune Choir", "Harbour", 0.93), a.identified)
        assertEquals(true, b.identified?.none)
        assertNull(b.gain)
        // Kept between starts in both apps' caches, the same way.
        assertEquals(listOf(a, b), listOf(a, b).map { Subsonic.songFrom(JSONObject(Subsonic.songJson(it).toString())) })
    }

    @Test fun onlyUnnamedUneditedUnaskedSongsAreToldBySound() {
        val songs = Subsonic.parseSongs(Subsonic.unwrap(song)).map { it.copy(identified = null) } +
            Subsonic.Song("c", "x", "y", "z", "y", 0, 0, null, owner = "anna", tagless = true)
        assertEquals(listOf("a"), Subsonic.toIdentify(songs, "tim", emptySet(), "srv:").map { it.id }) // b names itself, c is anna's
        assertTrue(Subsonic.toIdentify(songs, "tim", setOf("srv:a"), "srv:").isEmpty()) // you edited it already
    }

    @Test fun ownLyricsAreTimedOrPlain() {
        assertEquals(listOf(1000L to "Paper boats"), OwnLyrics.from("﻿[00:01.00]Paper boats\n")!!.synced.map { it.timeMs to it.text })
        assertEquals("Just words\nNo times", OwnLyrics.from("Just words\nNo times")!!.plain)
        assertNull(OwnLyrics.from("  "))
        assertEquals("Dunes - Glass.lrc", OwnLyrics.lrcName("Dunes - Glass.flac"))
        val plain = JSONObject("""{"lyricsList":{"structuredLyrics":[{"synced":false,"line":[{"value":"One"},{"value":"Two"}]}]}}""")
        assertEquals("One\nTwo", OwnLyrics.fromServer(plain)!!.plain)
        assertNull(OwnLyrics.fromServer(JSONObject("""{"lyricsList":{"structuredLyrics":[]}}""")))
    }

    @Test fun aCoverCountsUntilTheFileHoldsIt() {
        Overrides.load(Files.createTempDirectory("ov-cover-write").toFile())
        val t = Track("srv:cw", "", "Glass", "Dunes", "Sand", "Dunes", 0, 0, "", null)
        Overrides.edit(t, t.title, t.artist, t.album, "https://pictures.example/glass.jpg")
        assertEquals(listOf("https://pictures.example/glass.jpg"), Overrides.toWrite(listOf(t)) { null }.map { it.cover })
        assertTrue(Overrides.toWrite(listOf(t)) { "https://pictures.example/glass.jpg" }.isEmpty()) // the file holds it
        // Your own files: what this device wrote is remembered.
        Overrides.coverWritten("srv:cw", "https://pictures.example/glass.jpg")
        assertTrue(Overrides.toWrite(listOf(t)).isEmpty())
        Overrides.restore(t.id)
        // Spotify's cover joins the details, unless the song has a cover you chose.
        val u = Track("srv:cw2", "", "Late", "Dunes", "Sand", "Dunes", 0, 0, "", null)
        Overrides.editMany(listOf(SpotifyImport.Details(u, "Late", "Dunes", "Sand", "https://pictures.example/late.jpg")))
        assertEquals("https://pictures.example/late.jpg", Overrides.meta.value[u.id]?.cover)
        Overrides.edit(u, u.title, u.artist, u.album, "onda-cover:mine")
        Overrides.editMany(listOf(SpotifyImport.Details(u, "Late", "Dunes", "Sand", "https://pictures.example/other.jpg")))
        assertEquals("onda-cover:mine", Overrides.meta.value[u.id]?.cover)
        Overrides.restore(u.id)
    }

    @Test fun aWriteCountsWhenTheListShowsItsCover() {
        val t = Track("srv:a", "", "Glass", "Dunes", "Sand", "Dunes", 0, 0, "", null)
        val d = SpotifyImport.Details(t, "Glass", "Dunes", "Sand", "https://pictures.example/a.jpg")
        val s = Subsonic.Song("a", "Glass", "Dunes", "Sand", "Dunes", 0, 0, null)
        assertTrue(Subsonic.written(listOf(s), "srv:", listOf(d)).isEmpty())
        assertEquals(listOf(d), Subsonic.written(listOf(s.copy(coverFrom = "https://pictures.example/a.jpg")), "srv:", listOf(d)))
    }

    /** User (23 Dec): "1 not done", and nothing said why. */
    @Test fun aWriteCountsWhateverTheSpacesAndTheServersReasonsAreFound() {
        assertTrue(Subsonic.sameText("FREAKY ", "FREAKY")); assertTrue(Subsonic.sameText("Caf\u00e9", "Cafe\u0301"))
        assertTrue(!Subsonic.sameText("FREAKY", "Freaky"))
        val p = listOf(Subsonic.Problem(5, "write", "new", "tim"), Subsonic.Problem(4, "scan", "other", "tim"), Subsonic.Problem(3, "write", "old", "tim"))
        assertEquals(listOf("new"), Subsonic.writeReasons(p, 3))
        val why = ArrayList<String>()
        val t = io.github.realkhfan.onda.core.Track("srv:1", "", "Song", "A", "", "A", 0, 0, "", null, "")
        val cfg = Subsonic.Config("http://127.0.0.1:1", "u", "s", "t")
        val items = DriveLists.writeItems(cfg, listOf(io.github.realkhfan.onda.core.SpotifyImport.Details(t, "Song", "A", "B", Overrides.OWN_COVER + "nope")), "srv:") { why += it }
        assertTrue(!items.single().has("cover")); assertTrue(why.single().contains("isn't on this device"))
        assertEquals(setOf("1"), DriveLists.send(cfg, "ondaWriteTags", items, why = { why += it }))
        assertTrue(why.last().startsWith("Onda Server didn't take the list"))
        assertTrue("no login in the reason", why.none { "t=t" in it })
    }
}
