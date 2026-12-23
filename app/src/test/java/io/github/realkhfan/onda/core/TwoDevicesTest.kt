package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * User (23 Dec): "DREAM" and "New Galaxy" couldn't stay in a playlist on the PC, "the sync just did whatever". Two devices with their own
 * files and one server sync one list several times, with the steps both apps take: no song leaves it or turns into another version, and a
 * song in it never counts as in no playlist.
 */
class TwoDevicesTest {
    private fun file(id: String, title: String, artist: String, ms: Long = 100_000) =
        Track(id, id, title, artist, "A", artist, 1, ms, "Music", null, "$artist - $title.mp3")
    private fun srv(n: Int, title: String, artist: String, ms: Long = 100_000) =
        "srv:" .plus("%020x".format(n)).let { Track(it, "http://s/$it", title, artist, "A", artist, 1, ms, "Music server", null) }

    /** [shown]: details edited on this device only (not synced yet). */
    private class Device(val local: List<Track>, val server: List<Track>, var list: List<String>, val shown: Map<String, Pair<String, String>> = emptyMap()) {
        val known = HashMap<String, LinkSync.Song>()
        val raw = server + local
        val own = Match.copies(local, server)
        val every = raw.map { t -> shown[t.id]?.let { (title, artist) -> t.copy(title = title, artist = artist) } ?: t }
        val library = Match.mergeLibrary(local, server)
        fun send() = LinkSync.Library(every, raw, emptyMap(), known, own).let { l -> list.mapNotNull(l::song).also { known += l.learned } }
        fun take(s: List<LinkSync.Song>) { val l = LinkSync.Library(every, raw, emptyMap(), own = own); list = s.map(l::id).distinct(); known += l.learned }
        fun loose() = Smart.inNoPlaylist(library, listOf(list)) { null }.map { it.id }
        fun titles() = list.map { id -> raw.firstOrNull { it.id == id }?.title ?: "missing: $id" }.sorted()
    }

    private fun snap(songs: List<LinkSync.Song>) = LinkSync.Snapshot(playlists = listOf(LinkSync.Playlist("p", "P", "", songs)))
    private var base: LinkSync.Snapshot? = null
    private fun sync(phone: Device, pc: Device) {
        // Over the link everything travels as JSON.
        fun trip(s: LinkSync.Snapshot) = LinkSync.fromJson(org.json.JSONObject(LinkSync.toJson(s).toString()))
        val m = trip(LinkSync.merge(base, snap(phone.send()), trip(snap(pc.send()))))
        phone.take(m.playlists.single().songs); pc.take(m.playlists.single().songs)
        base = m
    }

    private fun holds(phone: Device, pc: Device, titles: List<String>, start: LinkSync.Snapshot?) {
        base = start
        repeat(4) { i ->
            sync(phone, pc)
            assertEquals("PC after sync ${i + 1}", titles.sorted(), pc.titles())
            assertEquals("phone after sync ${i + 1}", titles.sorted(), phone.titles())
            assertEquals("PC, in no playlist", emptyList<String>(), pc.loose())
            assertEquals("phone, in no playlist", emptyList<String>(), phone.loose())
            assertTrue("the PC lists its own files: ${pc.list}", pc.list.none { it in pc.own })
        }
    }

    private val dream = file("file:/d.mp3", "DREAM", "PR1SVX")
    private val galaxy = file("file:/g.mp3", "New Galaxy", "JVLA")

    @Test fun thePcHasFilesThePhoneOnlyTheServer() {
        val s = listOf(srv(1, "DREAM", "PR1SVX"), srv(2, "New Galaxy", "JVLA"))
        for (start in listOf(null, snap(emptyList())))
            holds(Device(emptyList(), s, s.map { it.id }), Device(listOf(dream, galaxy), s, listOf(dream.id, galaxy.id)), listOf("DREAM", "New Galaxy"), start)
    }

    @Test fun theServerWritesTheArtistTwice() {
        val s = listOf(srv(1, "DREAM", "PR1SVX, PR1SVX"), srv(2, "New Galaxy", "JVLA"))
        val phone = Device(emptyList(), s, s.map { it.id }); val pc = Device(listOf(dream, galaxy), s, listOf(dream.id, galaxy.id))
        holds(phone, pc, listOf("DREAM", "New Galaxy"), snap(pc.send()))
    }

    @Test fun versionsStayApartWhereverTheirFilesAre() {
        val s = listOf(srv(1, "DREAM", "PR1SVX", 143_000), srv(2, "DREAM (Slowed)", "PR1SVX", 170_000), srv(3, "DREAM (Sped Up)", "PR1SVX", 120_000))
        val phone = Device(listOf(file("content:1", "DREAM (Slowed)", "PR1SVX", 170_000)), s, listOf("content:1", s[0].id, s[2].id))
        val pc = Device(listOf(file("file:/d.mp3", "DREAM", "PR1SVX", 143_000)), s, listOf("file:/d.mp3", s[1].id, s[2].id))
        holds(phone, pc, listOf("DREAM", "DREAM (Slowed)", "DREAM (Sped Up)"), snap(pc.send()))
    }

    @Test fun aSongEditedOnOneSideStaysTheSameSong() {
        val s = listOf(srv(1, "you.wont.do.shit", "Convolk"), srv(2, "New Galaxy", "JVLA"))
        val phone = Device(emptyList(), s, s.map { it.id })
        val pc = Device(emptyList(), s, s.map { it.id }, shown = mapOf(s[0].id to ("you won't do shit" to "Convolk & Friends")))
        holds(phone, pc, listOf("you.wont.do.shit", "New Galaxy"), snap(phone.send()))
    }

    /** What 0.45.0 left behind: hidden server copies in the PC's list, some next to the file added again. */
    @Test fun listsAlreadySwappedAreRepaired() {
        val s = listOf(srv(1, "DREAM", "PR1SVX, PR1SVX"), srv(2, "New Galaxy", "JVLA"))
        val phone = Device(emptyList(), s, listOf(s[0].id, s[1].id, "~song:PR1SVX\u001FDREAM"))
        val pc = Device(listOf(dream, galaxy), s, listOf(s[0].id, s[1].id, dream.id))
        base = snap(phone.send()); sync(phone, pc); sync(phone, pc)
        assertEquals(listOf(dream.id, galaxy.id).sorted(), pc.list.sorted())
        assertEquals(s.map { it.id }.sorted(), phone.list.sorted())
    }

    @Test fun removingAndAddingStillWork() {
        val s = listOf(srv(1, "DREAM", "PR1SVX"), srv(2, "New Galaxy", "JVLA"))
        val phone = Device(emptyList(), s, s.map { it.id }); val pc = Device(listOf(dream, galaxy), s, listOf(dream.id, galaxy.id))
        base = null; sync(phone, pc)
        pc.list = listOf(galaxy.id); sync(phone, pc) // taken out on the PC
        assertEquals(listOf(s[1].id), phone.list)
        phone.list = phone.list + s[0].id; sync(phone, pc) // added again on the phone
        assertEquals(listOf(galaxy.id, dream.id), pc.list)
        phone.list = emptyList(); sync(phone, pc)
        assertEquals(emptyList<String>(), pc.list)
    }

    @Test fun aNameTakenOverByAnotherSongDoesntMergeThem() {
        val s = listOf(srv(1, "Low", "A"), srv(2, "High", "A"))
        val phone = Device(emptyList(), s, s.map { it.id })
        val pc = Device(emptyList(), s, s.map { it.id }, shown = mapOf(s[0].id to ("High" to "A"), s[1].id to ("Low" to "A"))) // names swapped
        base = snap(phone.send())
        repeat(3) { sync(phone, pc); assertEquals(2, pc.list.size); assertEquals(2, phone.list.size) }
    }

    @Test fun olderOndasSongsStillMerge() {
        val s = listOf(srv(1, "DREAM", "PR1SVX"))
        val phone = Device(emptyList(), s, s.map { it.id })
        val old = listOf(LinkSync.Song(null, "DREAM", "PR1SVX", ref = "#pr1svx - dream")) // an older PC: no server id
        val m = LinkSync.merge(snap(old), snap(phone.send()), snap(old))
        assertEquals(1, m.playlists.single().songs.size)
    }

    @Test fun aCopyIsTheSameVersionAndLength() {
        val mine = listOf(file("1", "DREAM", "PR1SVX", 143_000))
        assertEquals(setOf("srv:" + "%020x".format(1)), Match.copies(mine, listOf(srv(1, "Dream", "PR1SVX", 145_000), srv(2, "DREAM (Slowed)", "PR1SVX", 143_000),
            srv(3, "DREAM", "PR1SVX", 200_000))).keys)
        assertEquals(3, Match.mergeLibrary(mine, listOf(srv(1, "Dream", "PR1SVX", 145_000), srv(2, "DREAM (Slowed)", "PR1SVX"), srv(3, "DREAM", "PR1SVX", 200_000))).size)
    }

    @Test fun namesWrittenVeryDifferentlyAreFound() {
        assertEquals(Smart.bareKey("PR1SVX", "DREAM (Slowed)"), Smart.bareKey("PR1SVX, PR1SVX", "Dream (slowed)"))
        assertEquals(Smart.bareKey("Convolk", "you won't do shit"), Smart.bareKey("Convolk", "you.wont.do.shit"))
        assertTrue(Smart.bareKey("PR1SVX", "DREAM") != Smart.bareKey("PR1SVX", "DREAM (Slowed)"))
        assertEquals(mapOf("~song:PR1SVX, PR1SVX\u001FDREAM (Slowed)" to "1"),
            LinkSync.heal(listOf("~song:PR1SVX, PR1SVX\u001FDREAM (Slowed)"), listOf(file("1", "DREAM (Slowed)", "PR1SVX"), file("2", "DREAM", "PR1SVX"))))
    }

    @Test fun loudnessMeasuredOnOneDeviceIsKnownOnTheOther() {
        val m = mapOf(LinkSync.loudKey(file("1", "DREAM", "PR1SVX", 143_900))!! to LinkSync.Loud(-3.0, 0.9))
        val m2 = LinkSync.fromJson(org.json.JSONObject(LinkSync.toJson(LinkSync.Snapshot(loud = m)).toString())).loud!!
        assertEquals(LinkSync.Loud(-3.0, 0.9), LinkSync.loudOf(m2, file("x", "Dream", "pr1svx", 144_100)))
        assertEquals(null, LinkSync.loudOf(m2, file("x", "DREAM", "PR1SVX", 170_000))) // another recording
        assertEquals(null, LinkSync.loudOf(m2, file("x", "DREAM (Slowed)", "PR1SVX", 143_900)))
        val both = LinkSync.merge(null, LinkSync.Snapshot(loud = m), LinkSync.Snapshot(loud = mapOf("k|1" to LinkSync.Loud(1.0, 1.0)))).loud!!
        assertEquals(2, both.size)
    }
}
