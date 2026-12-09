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
}
