package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.SpotifyImport
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Spotify's details on many songs at once, and Undo. */
class OverridesManyTest {
    private fun song(id: String, title: String) = Track(id, id, title, "Takayan", "Unknown album", "Takayan", 0, 200_000, "Music", null, "$title.m4a")

    @Test fun manyEditsAtOnceAndUndoPutsBackWhatWasThere() {
        val dir = Files.createTempDirectory("ov-many").toFile()
        Overrides.load(dir)
        val a = song("content://many-a", "Bad Example")
        val b = song("content://many-b", "True Intention")
        Overrides.edit(b, "True Intention", "Takayan", "Old album", cover = "https://img/b.jpg")
        val before = Overrides.editMany(listOf(SpotifyImport.Details(a, "Bad example", "takayan", "Bad example"),
            SpotifyImport.Details(b, "True intention", "takayan", "Menhera EP")))
        val m = Overrides.meta.value
        assertEquals("Bad example", m.getValue(a.id).title)
        assertEquals("https://img/b.jpg", m.getValue(b.id).cover) // the cover you chose stays
        Overrides.load(dir)
        assertEquals("Menhera EP", Overrides.meta.value.getValue(b.id).album) // kept across a restart
        // Undo: b gets its own edit back (dated now, so the other device takes it back too); a has none again.
        val t0 = System.currentTimeMillis()
        Overrides.putBack(before)
        assertNull(Overrides.meta.value[a.id])
        assertEquals("Old album", Overrides.meta.value.getValue(b.id).album)
        assertTrue(Overrides.meta.value.getValue(b.id).at >= t0)
        assertTrue(Overrides.restoresForSync(listOf(a)).isNotEmpty()) // a's removal reaches the PC as a restore
    }

    /** "Replace all confident" on hundreds of songs froze the screen 3 s: the whole file was saved once per song. */
    @Test fun replacingHundredsOfMatchesSavesOnce() {
        val dir = Files.createTempDirectory("ov-replace").toFile()
        Overrides.load(dir)
        // A big library already edited, so each save is big.
        val old = (1..3000).map { song("content://old-$it", "Old $it") }
        Overrides.editMany(old.map { SpotifyImport.Details(it, it.title, "Someone", "Album") })
        val picks = (1..600).map { i ->
            song("content://match-$i", "Track $i") to io.github.realkhfan.onda.core.RemoteTrack(
                id = i.toLong(), title = "Song $i", artist = "Artist ${i % 7}", album = "", cover = "https://img/$i.jpg", preview = null,
                durationSec = 200, artistPicture = "https://img/artist${i % 7}.jpg")
        }
        val t0 = System.nanoTime()
        Overrides.replaceMany(picks)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("took $ms ms", ms < 1_500) // one save per song took well over 10 s here
        val m = Overrides.meta.value
        assertEquals("Song 600", m.getValue("content://match-600").title)
        assertEquals("Album", m.getValue("content://old-1").album) // the other edits stay
        assertEquals(7, (0 until 7).count { Overrides.artistPics.value["artist $it"] == "https://img/artist$it.jpg" })
        Overrides.load(dir)
        assertEquals(3600, Overrides.meta.value.keys.count { it.startsWith("content://match-") || it.startsWith("content://old-") }) // all saved
        assertEquals("https://img/600.jpg", Overrides.meta.value.getValue("content://match-600").cover)
    }
}
