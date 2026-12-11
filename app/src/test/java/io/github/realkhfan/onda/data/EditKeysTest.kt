package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A song's edit travels by its file's own artist and title ([LinkSync.fileKey]). Writing the edit into the file changes those,
 * while the other device's copy keeps the old tags until the new file reaches it: both copies must still get the newest edit.
 * Two devices, each with its own Overrides folder, synced the way Link (phone) and AppState (PC) do it.
 */
class EditKeysTest {
    private fun device(name: String) = Files.createTempDirectory(name).toFile().also { File(it, "overrides.json").writeText("{}") }
    private fun song(id: String, title: String, artist: String) =
        Track(id, id, title, artist, "", artist, 0, 200_000, "audio/mpeg", null, "tides demo.mp3")

    private val pc = device("pc")
    private val phone = device("phone")
    private var foreign = emptyMap<String, LinkSync.Edit>() // what the PC keeps for songs it doesn't have
    private var base: LinkSync.Snapshot? = null // the phone's last merged snapshot

    private fun sync(pcRaw: List<Track>, phoneRaw: List<Track>) {
        Overrides.load(pc)
        val fromPc = LinkSync.Snapshot(edits = Overrides.forSync(pcRaw, foreign), restores = Overrides.restoresForSync(pcRaw))
        Overrides.load(phone)
        val fromPhone = LinkSync.Snapshot(edits = Overrides.forSync(phoneRaw, base?.edits.orEmpty()), restores = Overrides.restoresForSync(phoneRaw))
        val merged = LinkSync.merge(base, fromPhone, fromPc)
        Overrides.fromSync(phoneRaw, merged.edits)
        Overrides.synced()
        base = merged
        Overrides.load(pc)
        foreign = Overrides.fromSync(pcRaw, merged.edits)
        Overrides.synced()
    }

    private fun coverOn(device: File, id: String): String? {
        Overrides.load(device)
        return Overrides.meta.value[id]?.cover
    }

    @Test fun aCoverChangedAfterWritingIntoTheFileReachesTheOtherCopy() {
        val pcOld = song("file:/music/tides demo.mp3", "tides demo", "lumen trio")
        val phoneOld = song("content://phone/tides demo.mp3", "tides demo", "lumen trio")
        Overrides.load(pc)
        Overrides.edit(pcOld, "Tides", "Lumen Trio", "Sea", "https://covers.example/first.jpg")
        sync(listOf(pcOld), listOf(phoneOld))
        assertEquals("https://covers.example/first.jpg", coverOn(phone, phoneOld.id))

        // "Write edits into files" on the PC: its file now says Tides / Lumen Trio. The phone's copy still has the old tags.
        val pcWritten = pcOld.copy(title = "Tides", artist = "Lumen Trio")
        sync(listOf(pcWritten), listOf(phoneOld))
        // Then a new cover of yours on the PC.
        Overrides.load(pc)
        Thread.sleep(2)
        Overrides.edit(pcWritten, "Tides", "Lumen Trio", "Sea", "onda-cover:" + "ab".repeat(16))
        sync(listOf(pcWritten), listOf(phoneOld))
        assertEquals("the phone's copy with the old tags", "onda-cover:" + "ab".repeat(16), coverOn(phone, phoneOld.id))
        assertEquals("onda-cover:" + "ab".repeat(16), coverOn(pc, pcWritten.id))

        // The written file reaches the phone (FolderSync): still the newest cover, on both.
        val phoneWritten = phoneOld.copy(title = "Tides", artist = "Lumen Trio")
        sync(listOf(pcWritten), listOf(phoneWritten))
        assertEquals("onda-cover:" + "ab".repeat(16), coverOn(phone, phoneOld.id))
        assertEquals("onda-cover:" + "ab".repeat(16), coverOn(pc, pcWritten.id))

        // And a change made on the phone now reaches the PC's written file.
        Overrides.load(phone)
        Thread.sleep(2)
        Overrides.edit(phoneWritten, "Tides", "Lumen Trio", "Sea", "https://covers.example/phone.jpg")
        sync(listOf(pcWritten), listOf(phoneWritten))
        assertEquals("https://covers.example/phone.jpg", coverOn(pc, pcWritten.id))
    }

    @Test fun anEditWrittenBeforeAnySyncStillReachesTheOtherCopy() {
        val pcOld = song("file:/music/tides demo.mp3", "tides demo", "lumen trio")
        val phoneOld = song("content://phone/tides demo.mp3", "tides demo", "lumen trio")
        Overrides.load(pc)
        Overrides.edit(pcOld, "Tides", "Lumen Trio", "Sea", "https://covers.example/first.jpg")
        Overrides.rememberKeys(listOf(pcOld)) // what "Write edits into files" does before it writes
        val pcWritten = pcOld.copy(title = "Tides", artist = "Lumen Trio")
        sync(listOf(pcWritten), listOf(phoneOld))
        assertEquals("https://covers.example/first.jpg", coverOn(phone, phoneOld.id))
        Overrides.load(phone)
        assertEquals("Tides", Overrides.meta.value[phoneOld.id]?.title)
        // Remembered over a restart.
        Overrides.load(pc)
        Overrides.load(pc)
        assertEquals(setOf(LinkSync.fileKey(pcWritten), LinkSync.fileKey(pcOld)), Overrides.forSync(listOf(pcWritten)).keys)
    }

    @Test fun aRestoreReachesBothCopies() {
        val pcOld = song("file:/music/tides demo.mp3", "tides demo", "lumen trio")
        val phoneOld = song("content://phone/tides demo.mp3", "tides demo", "lumen trio")
        Overrides.load(pc)
        Overrides.edit(pcOld, "Tides", "Lumen Trio", "Sea", "https://covers.example/first.jpg")
        Overrides.rememberKeys(listOf(pcOld))
        val pcWritten = pcOld.copy(title = "Tides", artist = "Lumen Trio")
        sync(listOf(pcWritten), listOf(phoneOld))
        Overrides.load(pc)
        Thread.sleep(2)
        Overrides.restore(pcWritten.id)
        sync(listOf(pcWritten), listOf(phoneOld))
        assertEquals(null, coverOn(phone, phoneOld.id))
        assertEquals(null, coverOn(pc, pcWritten.id))
    }

    @Test fun anotherSongWithTheSameFileNameIsLeftAlone() {
        // Two albums, each with a "tides demo.mp3": an edit of one must not land on the other.
        val a = song("file:/music/a/tides demo.mp3", "tides demo", "lumen trio")
        val b = song("file:/music/b/tides demo.mp3", "tides demo", "other band")
        val phoneA = song("content://phone/a/tides demo.mp3", "tides demo", "lumen trio")
        val phoneB = song("content://phone/b/tides demo.mp3", "tides demo", "other band")
        Overrides.load(pc)
        Overrides.edit(a, "Tides", "Lumen Trio", "Sea", "https://covers.example/a.jpg")
        sync(listOf(a, b), listOf(phoneA, phoneB))
        assertEquals("https://covers.example/a.jpg", coverOn(phone, phoneA.id))
        assertEquals(null, coverOn(phone, phoneB.id))
        assertEquals(null, coverOn(pc, b.id))
    }

    /**
     * 0.38.2 froze the phone at every sync: Onda Server's songs have no file name, so each was compared with every other one's
     * edit (with text work each time), millions of times, on the screen's thread. A library this size must sync in a blink.
     */
    @Test fun aBigLibraryWithDriveSongsSyncsQuickly() {
        fun drive(i: Int) = Track("srv:$i", "srv:$i", "Song $i", "Artist ${i % 300}", "Album", "Artist ${i % 300}", 0, 200_000, "Music server", null)
        val files = (0 until 3000).map { song("content://phone/$it.mp3", "Song $it", "Artist ${it % 300}").copy(fileName = "Artist - Song $it.mp3") }
        val songs = (0 until 1500).map(::drive)
        val edits = (songs + files).associate { t -> LinkSync.fileKey(t) to LinkSync.Edit(t.title + " (Edit)", t.artist, "Sea", null, 0, 1000) } +
            files.take(1000).associate { t -> LinkSync.fileKey(t.copy(title = "old " + t.title)) to LinkSync.Edit(t.title, t.artist, "Sea", null, 0, 900) }
        Overrides.load(phone)
        val start = System.nanoTime()
        repeat(3) {
            Overrides.forSync(songs + files, edits)
            Overrides.fromSync(songs + files, edits)
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("three syncs took $ms ms", ms < 3000)
        assertEquals("Song 7 (Edit)", Overrides.meta.value["srv:7"]?.title)
    }

    @Test fun aDriveSongNeverTakesAnotherDriveSongsEdit() {
        // Two Drive songs (no file names); the second was edited to say what the first one's tags say.
        val a = Track("srv:a", "srv:a", "Tides", "Lumen Trio", "Sea", "Lumen Trio", 0, 200_000, "Music server", null)
        val b = Track("srv:b", "srv:b", "Tides (slowed)", "Lumen Trio", "Sea", "Lumen Trio", 0, 200_000, "Music server", null)
        Overrides.load(pc)
        Overrides.edit(b, "Tides", "Lumen Trio", "Sea", "https://covers.example/b.jpg")
        sync(listOf(a, b), listOf(a, b))
        assertEquals(null, coverOn(phone, a.id))
        assertEquals(null, coverOn(pc, a.id))
        assertEquals("https://covers.example/b.jpg", coverOn(phone, b.id))
    }

    @Test fun aChangeOnThePhonesOldCopyReachesThePcsWrittenFile() {
        val pcOld = song("file:/music/tides demo.mp3", "tides demo", "lumen trio")
        val phoneOld = song("content://phone/tides demo.mp3", "tides demo", "lumen trio")
        Overrides.load(pc)
        Overrides.edit(pcOld, "Tides", "Lumen Trio", "Sea", "https://covers.example/first.jpg")
        sync(listOf(pcOld), listOf(phoneOld))
        val pcWritten = pcOld.copy(title = "Tides", artist = "Lumen Trio")
        sync(listOf(pcWritten), listOf(phoneOld))
        Overrides.load(phone)
        Thread.sleep(2)
        Overrides.edit(phoneOld, "Tides", "Lumen Trio", "Sea", "https://covers.example/phone.jpg")
        sync(listOf(pcWritten), listOf(phoneOld))
        assertEquals("https://covers.example/phone.jpg", coverOn(pc, pcWritten.id))
        assertEquals("https://covers.example/phone.jpg", coverOn(phone, phoneOld.id))
    }
}
