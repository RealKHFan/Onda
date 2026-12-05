package io.github.realkhfan.onda.ui

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtonTracksTest {
    @Test fun driveSongsYouHaveHerePlayAsYoursTheRestThroughThePc() {
        val mine = Track("content://glass", "content://glass", "Glass", "Dunes", "Singles", "Dunes", 1, 200_000, "Music", null, "Dunes - Glass.mp3")
        val drive = listOf(LinkSync.Song(null, "Glass", "Dunes"), LinkSync.Song(null, "Sombrero", "Night Kites", "Sombrero", 180_000))
        val rows = protonTracks(drive, listOf(mine))
        assertEquals("content://glass", rows[0].id) // got onto the phone before: plays anywhere
        assertTrue(LinkSync.isMissing(rows[1].id)) // only on the PC's Drive: through the PC
        assertEquals(listOf("Sombrero", "Night Kites", "Sombrero", "180000"), rows[1].let { listOf(it.title, it.artist, it.album, it.durationMs.toString()) })
    }

    @Test fun thePcsDriveListTravelsInTheSync() {
        val list = listOf(LinkSync.Song(null, "Sombrero", "Night Kites", "Sombrero", 180_000))
        assertEquals(list, LinkSync.fromJson(LinkSync.toJson(LinkSync.Snapshot(proton = list))).proton)
        assertEquals(null, LinkSync.fromJson(LinkSync.toJson(LinkSync.Snapshot())).proton) // an older PC: nothing changes
    }

    @Test fun withOndaServerItsSongsComeFirstAndThePcAddsOnlyWhatItLacks() {
        fun t(id: String, title: String, artist: String) = Track(id, id, title, artist, "", artist, 0, 0, "Music server", null)
        val server = listOf(t("srv:1", "Glass", "Dunes"), t("srv:2", "Tides", "Lumen Trio"))
        val pc = protonTracks(listOf(LinkSync.Song(null, "Glass", "Dunes"), LinkSync.Song(null, "Sombrero", "Night Kites")), server)
        // The PC's Glass is the server's song here (same name), so it shows once; Sombrero is only in the PC's folders.
        assertEquals(listOf("srv:1", "srv:2"), driveTracks(server, pc).take(2).map { it.id })
        assertEquals(listOf("Glass", "Tides", "Sombrero"), driveTracks(server, pc).map { it.title })
        assertTrue(LinkSync.isMissing(driveTracks(server, pc)[2].id))
        assertEquals(pc, driveTracks(emptyList(), pc)) // no Onda Server: the PC's list as before
    }
}
