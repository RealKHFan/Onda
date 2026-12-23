package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Match
import io.github.realkhfan.onda.core.Track
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

/** User (23 Dec): "it even edited the metadata to the version before". Your file and its server copy are one song: the newest edit counts for both. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedEditsTest {
    private val file = Track("file:/d.mp3", "file:/d.mp3", "dream", "pr1svx", "A", "pr1svx", 1, 100_000, "Music", null, "d.mp3")
    private val copy = Track("srv:d", "http://s/d", "dream", "pr1svx", "A", "pr1svx", 1, 100_000, "Music server", null)
    private val slowed = copy.copy(id = "srv:s", title = "dream (slowed)", durationMs = 130_000)
    private val raw = listOf(file, copy, slowed)
    private fun shown(id: String) = Overrides.apply(raw, Overrides.meta.value).first { it.id == id }.title

    @Before fun start() { Overrides.load(Files.createTempDirectory("edits").toFile()); raw.forEach { Overrides.restore(it.id) }; Overrides.synced(); Overrides.twins = Match.copies(listOf(file), listOf(copy, slowed)) }
    @After fun end() { Overrides.twins = emptyMap() }

    @Test fun aSyncGivesBothCopiesTheNewestEdit() {
        val old = LinkSync.Edit("DREAM old", "PR1SVX, PR1SVX", "A", null, 0, 1000)
        val new = LinkSync.Edit("DREAM", "PR1SVX", "Dream", null, 0, 2000)
        Overrides.fromSync(raw, mapOf(LinkSync.fileKey(copy) to old, LinkSync.fileKey(file) to new))
        assertEquals("DREAM", shown(file.id)); assertEquals("DREAM", shown(copy.id))
        assertEquals("dream (slowed)", shown(slowed.id)) // another version keeps its own
        // What the phone, which only has the server's copy, gets now.
        assertEquals("DREAM", Overrides.forSync(raw, emptyMap())[LinkSync.fileKey(copy)]?.title)
        Overrides.fromSync(raw, mapOf(LinkSync.fileKey(copy) to new.copy(title = "DREAM!", at = 3000), LinkSync.fileKey(file) to new))
        assertEquals("DREAM!", shown(file.id)) // and the other way round
    }

    @Test fun editingOneEditsBothAndRestoringRestoresBoth() {
        Overrides.edit(file, "DREAM", "PR1SVX", "Dream")
        assertEquals("DREAM", shown(copy.id)); assertEquals("dream (slowed)", shown(slowed.id))
        Overrides.restore(copy.id)
        assertNull(Overrides.meta.value[file.id]); assertEquals("dream", shown(file.id))
        assertTrue(Overrides.restoresForSync(raw).keys.containsAll(listOf(LinkSync.fileKey(file), LinkSync.fileKey(copy))))
    }

    @Test fun originalTagsPutBackOnThePhoneStayPutBack() {
        val e = LinkSync.Edit("DREAM", "PR1SVX", "Dream", null, 0, 1000)
        val pc = LinkSync.Snapshot(edits = mapOf(LinkSync.fileKey(file) to e, LinkSync.fileKey(copy) to e))
        val phone = LinkSync.Snapshot(restores = mapOf(LinkSync.fileKey(copy) to 2000L)) // it only has the server's copy
        assertEquals(emptyMap<String, LinkSync.Edit>(), LinkSync.merge(pc, phone, pc).edits)
    }

    @Test fun theListsBeforeASyncAreKeptAndComeBack() {
        val h = ListHistory(Files.createTempDirectory("lists").toFile())
        fun s(vararg t: String) = LinkSync.Snapshot(playlists = listOf(LinkSync.Playlist("p", "P", "", t.map { LinkSync.Song(null, it, "A") })))
        h.keep(s("a", "b"), s("a", "b")) // nothing changed: nothing kept
        assertEquals(0, h.entries().size)
        h.keep(s("a", "b", "c"), s("a"), at = 5000)
        val e = h.entries().single()
        assertEquals(2, e.left); assertEquals(3, e.songs)
        assertEquals(listOf("a", "b", "c"), h.read(e)!!.playlists.single().songs.map { it.title })
        assertTrue(ListHistory.label(e).endsWith("1 playlist, 3 songs · that sync took 2 out"))
        repeat(15) { h.keep(s("a", "b"), s("a"), at = 6000L + it) }
        assertEquals(ListHistory.KEEP, h.entries().size)
    }
}
