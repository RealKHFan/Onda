package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.data.Overrides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Write your edits into the files": real MP3s, written through a copy, the copy folder following. */
class WriteTagsTest {
    private val ui = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private fun <T> onUi(block: suspend () -> T): T = runBlocking { withContext(ui) { block() } }

    /** Silent MPEG-1 Layer III frames (128 kbps, 44.1 kHz), no tags. */
    private fun mp3(f: File, frames: Int = 200) = f.apply { parentFile.mkdirs(); writeBytes(ByteArray(0).let { _ ->
        val frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x64) + ByteArray(413)
        ByteArray(frame.size * frames) { frame[it % frame.size] }
    }) }

    private fun tags(f: File) = AudioFileIO.read(f).tag.let { t -> listOf(t.getFirst(FieldKey.TITLE), t.getFirst(FieldKey.ARTIST), t.getFirst(FieldKey.ALBUM)) }

    private fun waitFor(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!check()) { assertTrue(System.currentTimeMillis() < until, what); Thread.sleep(50) }
    }

    @Test fun theWriterChangesOnlyTheTagsAndNeverHalfAFile() {
        val dir = Files.createTempDirectory("onda-tags").toFile()
        val song = mp3(File(dir, "Takayan - Bad Example.mp3"))
        val audio = song.length()
        assertTrue(TagWriter.write(song, "Bad example", "takayan", "Unknown album")) // a placeholder isn't written
        assertEquals(listOf("Bad example", "takayan", ""), tags(song))
        assertTrue(song.length() > audio, "tags added in front of the same audio")
        // The album artist follows the artist it was the same as; one that differs (a compilation) stays.
        val withAlbumArtist = mp3(File(dir, "x.mp3")).also { f ->
            AudioFileIO.read(f).let { af -> af.tagOrCreateAndSetDefault.apply { setField(FieldKey.ARTIST, "Takayan"); setField(FieldKey.ALBUM_ARTIST, "Takayan") }; af.commit() }
        }
        assertTrue(TagWriter.write(withAlbumArtist, "X", "takayan", "EP"))
        assertEquals("takayan", AudioFileIO.read(withAlbumArtist).tag.getFirst(FieldKey.ALBUM_ARTIST))
        withAlbumArtist.delete()
        // Not audio: left exactly as it was, and no leftover copy.
        val notes = File(dir, "notes.mp3").apply { writeText("just text, not a song") }
        assertEquals(false, TagWriter.write(notes, "X", "Y", "Z"))
        assertEquals("just text, not a song", notes.readText())
        assertEquals(listOf("Takayan - Bad Example.mp3", "notes.mp3"), dir.list()!!.sorted())
        dir.deleteRecursively()
    }

    @Test fun aCoverGoesIntoTheFileAndReplacesTheOldOne() {
        val dir = Files.createTempDirectory("onda-cover").toFile()
        val song = mp3(File(dir, "Dunes - Glass.mp3"))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + "made-up picture".toByteArray()
        assertTrue(TagWriter.write(song, "Glass", "Dunes", "Sand", jpeg))
        assertTrue(TagWriter.write(song, "Glass", "Dunes", "Sand", jpeg + 1))
        val art = AudioFileIO.read(song).tag.artworkList
        assertEquals(1, art.size) // replaced, not a second one
        assertTrue(art[0].binaryData.contentEquals(jpeg + 1))
        // Read again, the new cover shows; another song of the same album shows its own (before 0.28.3 both kept the first one).
        val shown = Scanner.read(song, "Music").artUri!!
        assertTrue(File(shown).readBytes().contentEquals(jpeg + 1))
        val other = mp3(File(dir, "Dunes - Salt.mp3"))
        assertTrue(TagWriter.write(other, "Salt", "Dunes", "Sand", jpeg + 2))
        val otherShown = Scanner.read(other, "Music").artUri!!
        assertTrue(File(otherShown).readBytes().contentEquals(jpeg + 2))
        // After a scan, covers no song has any more go.
        Scanner.tidyArt(listOf(Scanner.read(song, "Music")))
        assertTrue(File(shown).exists())
        assertEquals(false, File(otherShown).exists())
        dir.deleteRecursively()
    }

    @Test fun lyricsComeFromAnLrcNextToTheFileThenFromTheFile() {
        val dir = Files.createTempDirectory("onda-lyrics").toFile()
        val song = mp3(File(dir, "Dunes - Glass.mp3"))
        assertEquals(null, FileLyrics.read(song))
        AudioFileIO.read(song).let { af -> af.tagOrCreateAndSetDefault.setField(FieldKey.LYRICS, "An invented line\nAnother invented line"); af.commit() }
        assertEquals("An invented line\nAnother invented line", FileLyrics.read(song)?.plain)
        File(dir, "Dunes - Glass.lrc").writeText("\uFEFF[00:01.00]Paper boats on the floor\n[00:03.50]Counting tiles\n")
        val synced = FileLyrics.read(song)!!.synced
        assertEquals(listOf(1_000L to "Paper boats on the floor", 3_500L to "Counting tiles"), synced.map { it.timeMs to it.text })
        dir.deleteRecursively()
    }

    @Test fun driveSongsMeasuredOnTheServerNeedNoMeasuringHere() {
        Loudness.server = mapOf("srv:loud" to Loudness.Gain(-8.0, 1.0), "srv:quiet" to Loudness.Gain(4.0, 0.5))
        try {
            assertTrue(Loudness.factor("srv:loud") < Loudness.factor("srv:quiet")) // the loud one turned down more
            assertEquals(Loudness.factorFor(-8.0, 1.0), Loudness.factor("srv:loud"))
        } finally { Loudness.server = emptyMap() }
    }

    @Test fun editsGoIntoYourFilesAndTheirCopies() {
        val music = Files.createTempDirectory("onda-music").toFile()
        val copies = Files.createTempDirectory("onda-copies").toFile()
        val song = mp3(File(music, "Takayan/Takayan - Bad Example.mp3"))
        val broken = File(music, "Takayan/Takayan - Broken.mp3").apply { writeBytes(ByteArray(3000) { 1 }) }
        val s = onUi { AppState(CoroutineScope(ui)) }
        val folders = s.settings.folders
        val copyDir = s.settings.copyDir
        try {
            onUi { s.addFolder(music.path); s.rescanNow(); s.setCopyDir(copies.path, everything = true) }
            // Copied (asked again while a scan from before still runs: the copy waits for scans).
            waitFor("copied") { File(copies, "Takayan/Takayan - Bad Example.mp3").isFile || run { onUi { s.copyNewSongs() }; false } }
            val t = onUi { s.local.first { it.id == song.toURI().toString() } }
            val b = onUi { s.local.firstOrNull { it.id == broken.toURI().toString() } }
            Overrides.edit(t, "Bad example", "takayan", "Menhera EP")
            b?.let { Overrides.edit(it, "Broken (Live)", "takayan", "") }
            val plan = onUi { s.toWrite }.filter { it.from.id in setOf(t.id, b?.id) }
            assertEquals(t.id, plan.first { it.from.id == t.id }.from.id)
            val r = onUi { s.writeTags(plan) }
            assertEquals(1, r.files)
            assertEquals(listOf("Bad example", "takayan", "Menhera EP"), tags(song))
            assertEquals(listOf("Bad example", "takayan", "Menhera EP"), tags(File(copies, "Takayan/Takayan - Bad Example.mp3")),
                "the copy folder gets it too, so your backup does")
            if (b != null) assertEquals(listOf("Broken"), r.failed.map { it.substringBefore(" (") }.filter { it == "Broken" })
            assertTrue(broken.readBytes().all { it == 1.toByte() }, "a file that can't be written stays as it was")
            assertEquals(emptyList(), File(music, "Takayan").list()!!.filter { it.startsWith(".onda") })
            // Read again from the file now: nothing left to write for it.
            onUi { s.rescanNow() }
            waitFor("re-read") { s.local.first { it.id == t.id }.title == "Bad example" }
            assertTrue(onUi { s.toWrite }.none { it.from.id == t.id })
            // Its edit still goes to the phone under the key its copy there has (old tags until the new file reaches it).
            val now = onUi { s.local.first { it.id == t.id } }
            val sent = onUi { s.linkSnapshot(emptyMap(), HashMap()) }.edits
            assertEquals("Bad example", sent[io.github.realkhfan.onda.core.LinkSync.fileKey(t)]?.title)
            assertEquals("Bad example", sent[io.github.realkhfan.onda.core.LinkSync.fileKey(now)]?.title)
        } finally {
            Overrides.restore(song.toURI().toString()); Overrides.restore(broken.toURI().toString())
            onUi { s.setCopyDir(copyDir); s.removeFolder(music.path); folders.filter { it !in s.settings.folders }.forEach(s::addFolder) }
            music.deleteRecursively(); copies.deleteRecursively()
        }
    }
}
