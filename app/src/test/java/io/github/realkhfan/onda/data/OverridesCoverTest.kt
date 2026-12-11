package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Your own picture as a song's cover, and the details to write into files. */
class OverridesCoverTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) + ByteArray(200) { it.toByte() }
    private fun song(id: String) = Track(id, id, "Bad Example", "Takayan", "Unknown album", "Takayan", 0, 200_000, "Music", "https://dz/cover.jpg", "x.m4a")

    @Test fun aPictureOfYoursIsKeptAndShownAndOnlyRealPicturesAre() {
        val dir = Files.createTempDirectory("ov-cover").toFile()
        Overrides.filePrefix = "file://"
        Overrides.load(dir)
        val name = Overrides.saveOwnCover(png)!!
        val hash = LinkSync.hashOf(png)
        assertEquals(Overrides.OWN_COVER + hash, name)
        assertEquals("file://" + File(dir, "song-covers/$hash").path, Overrides.coverUri(name))
        assertEquals("https://x/y.jpg", Overrides.coverUri("https://x/y.jpg"))
        assertNull(Overrides.saveOwnCover("just text, not a picture at all".toByteArray()))
        assertNull(Overrides.saveOwnCover(ByteArray(21 * 1024 * 1024) { 0xFF.toByte() }))
        // From the other device: only the picture that was asked for.
        assertFalse(Overrides.putCover("0123456789abcdef01234567", png))
        assertFalse(Overrides.putCover("../escape", png))
        // Shown on the song once edited; not there yet (still on its way): the song's own cover meanwhile.
        val t = song("content://cover-a")
        Overrides.edit(t, t.title, t.artist, t.album, cover = name)
        assertEquals(Overrides.coverUri(name), Overrides.apply(listOf(t), Overrides.meta.value).single().artUri)
        assertEquals(setOf(hash), Overrides.ownCovers())
        val elsewhere = Overrides.OWN_COVER + "abcdefabcdefabcdefabcdef"
        assertEquals("https://dz/cover.jpg", Overrides.apply(listOf(t), mapOf(t.id to Overrides.Meta("a", "b", "c", elsewhere, 0))).single().artUri)
        // A picture that arrives after its edit counts, so what's shown is worked out again and shows it.
        val arrived = Overrides.coversHere.value
        val png2 = png + byteArrayOf(1, 2, 3)
        assertTrue(Overrides.putCover(LinkSync.hashOf(png2), png2))
        assertEquals(arrived + 1, Overrides.coversHere.value)
        assertTrue(Overrides.putCover(LinkSync.hashOf(png2), png2)) // already here: nothing new
        assertEquals(arrived + 1, Overrides.coversHere.value)
        // Another cover picked: the picture nobody uses goes at the next start.
        Overrides.edit(t, t.title, t.artist, t.album, cover = "https://other/cover.jpg")
        Overrides.load(dir)
        assertFalse(File(dir, "song-covers/$hash").exists())
        Overrides.filePrefix = ""
    }

    @Test fun onlyEditsTheFileDoesntSayYetAreWritten() {
        val dir = Files.createTempDirectory("ov-write").toFile()
        Overrides.load(dir)
        val a = song("content://write-a")
        val b = song("content://write-b")
        Overrides.edit(a, "Bad example", "takayan", "Bad example")
        Overrides.edit(b, b.title, b.artist, b.album) // the same as the file
        val w = Overrides.toWrite(listOf(a, b, song("content://write-c")))
        assertEquals(listOf("content://write-a"), w.map { it.from.id })
        assertEquals(Triple("Bad example", "takayan", "Bad example"), w.single().let { Triple(it.title, it.artist, it.album) })
        assertTrue(Overrides.toWrite(emptyList()).isEmpty())
    }
}
