package io.github.realkhfan.onda.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkSyncTest {
    private fun s(title: String, artist: String = "Lumen Trio") = LinkSync.Song(null, title, artist)
    private fun pl(id: String, name: String, vararg songs: LinkSync.Song) = LinkSync.Playlist(id, name, "", songs.toList())

    @Test fun firstSyncKeepsEverything() {
        val a = LinkSync.Snapshot(playlists = listOf(pl("p1", "Road trip", s("Tides"))), liked = listOf(s("Tides")))
        val b = LinkSync.Snapshot(playlists = listOf(pl("p2", "Focus", s("Glass"))), liked = listOf(s("Glass")))
        val m = LinkSync.merge(null, a, b)
        assertEquals(listOf("p1", "p2"), m.playlists.map { it.id })
        assertEquals(listOf("Glass", "Tides"), m.liked.map { it.title }) // the other side's new likes come first
    }

    @Test fun addsAndRemovalsOnEitherSideWin() {
        val base = LinkSync.Snapshot(playlists = listOf(pl("p1", "Road trip", s("A"), s("B"))), liked = listOf(s("A"), s("B")))
        // Phone: removed B from the playlist, renamed it. PC: added C, unliked A.
        val phone = base.copy(playlists = listOf(pl("p1", "Road trip 2", s("A"))))
        val pc = base.copy(playlists = listOf(pl("p1", "Road trip", s("A"), s("B"), s("C"))), liked = listOf(s("B")))
        val m = LinkSync.merge(base, phone, pc)
        assertEquals("Road trip 2", m.playlists.single().name)
        assertEquals(listOf("A", "C"), m.playlists.single().songs.map { it.title })
        assertEquals(listOf("B"), m.liked.map { it.title })
    }

    @Test fun deletedPlaylistStaysDeletedAndOrderFollowsTheSideThatChanged() {
        val base = LinkSync.Snapshot(playlists = listOf(pl("p1", "One", s("A"), s("B"), s("C")), pl("p2", "Two")))
        val phone = base.copy(playlists = listOf(base.playlists[0]))                       // deleted p2
        val pc = base.copy(playlists = listOf(pl("p1", "One", s("C"), s("A"), s("B")), base.playlists[1])) // reordered p1
        val m = LinkSync.merge(base, phone, pc)
        assertEquals(listOf("p1"), m.playlists.map { it.id })
        assertEquals(listOf("C", "A", "B"), m.playlists[0].songs.map { it.title })
    }

    @Test fun playsMergeOnceAndEditsFollowTheChange() {
        val p1 = Discovery.Play("", "Lumen Trio", "Tides", 1_000_000)
        val e0 = LinkSync.Edit("Tides", "Lumen Trio", "Sea", null, 0)
        val e1 = e0.copy(album = "Sea (Deluxe)")
        val base = LinkSync.Snapshot(edits = mapOf("~lumen trio|tides" to e0))
        val m = LinkSync.merge(base, base.copy(plays = listOf(p1)), base.copy(plays = listOf(p1.copy(key = "x")), edits = mapOf("~lumen trio|tides" to e1)))
        assertEquals(1, m.plays.size)
        assertEquals("Sea (Deluxe)", m.edits.values.single().album)
    }

    @Test fun jsonRoundTrip() {
        val snap = LinkSync.Snapshot(
            playlists = listOf(LinkSync.Playlist("p1", "Road trip", "for the drive", listOf(s("Tides"), LinkSync.Song("dz:7", "Paper Moon", "Velvet Hours")))),
            catalog = listOf(RemoteTrack(7, "Paper Moon", "Velvet Hours", "Moons", null, null, 180)),
            followed = listOf(RemoteArtist(3, "Velvet Hours", null)), blocked = listOf("someone"),
            plays = listOf(Discovery.Play("", "A", "B", 5)), edits = mapOf("~a|b" to LinkSync.Edit("B", "A", "C", null, 9)),
        )
        assertEquals(snap, LinkSync.fromJson(org.json.JSONObject(LinkSync.toJson(snap).toString())))
    }

    @Test fun libraryFindsSongsByNameAndKeepsMissingOnes() {
        val file = Track("content://1", "content://1", "Tides", "Lumen Trio", "Sea", "Lumen Trio", 1, 200_000, "M", null, "tides.flac")
        val server = file.copy(id = "srv:1", uri = "http://pi/stream")
        val lib = LinkSync.Library(listOf(server, file), listOf(file), emptyMap())
        assertEquals("content://1", lib.id(LinkSync.Song(null, "TIDES", "lumen trio")))
        val missing = lib.id(LinkSync.Song(null, "Glass", "Other Band"))
        assertEquals(LinkSync.Song(null, "Glass", "Other Band"), lib.song(missing))
        assertTrue(LinkSync.isMissing(missing))
        assertEquals("Glass" to "Other Band", LinkSync.missingTrack(missing)!!.let { it.title to it.artist })
        assertNull(LinkSync.missingTrack("content://1"))
        assertEquals("Tides", lib.song("content://1")?.title)
    }

    @Test fun cryptoRoundTripAndTamper() {
        val key = LinkCrypto.linkKey(LinkCrypto.newToken())
        val sealed = LinkCrypto.seal(key, "hello".toByteArray(), "/v1/x")
        assertArrayEquals("hello".toByteArray(), LinkCrypto.open(key, sealed, "/v1/x"))
        assertNull(LinkCrypto.open(key, sealed, "/v1/y")) // for another request
        assertNull(LinkCrypto.open(LinkCrypto.pairKey("123456"), sealed, "/v1/x"))
        sealed[sealed.size - 1] = (sealed.last() + 1).toByte()
        assertNull(LinkCrypto.open(key, sealed, "/v1/x"))
    }
}

class LinkSyncLibraryTest {
    @Test fun aSongMissingForAMomentIsStillSent() {
        val file = Track("content://1", "content://1", "Tides", "Lumen Trio", "Sea", "Lumen Trio", 1, 200_000, "M", null, "tides.flac")
        val first = LinkSync.Library(listOf(file), listOf(file), emptyMap())
        first.song("content://1")
        // Next time the scan isn't done yet: the song comes from what was learned.
        val later = LinkSync.Library(emptyList(), emptyList(), emptyMap(), known = first.learned)
        assertEquals("Tides", later.song("content://1")?.title)
        val json = LinkSync.songsToJson(first.learned)
        assertEquals(first.learned, LinkSync.songsFromJson(org.json.JSONObject(json.toString())))
    }
}

class LinkSyncFoldersTest {
    @Test fun foldersAndCoversMergeLikeNames() {
        val base = LinkSync.Snapshot(
            playlists = listOf(LinkSync.Playlist("p1", "One", "", emptyList(), cover = "aaa", folder = "f1"), LinkSync.Playlist("p2", "Two", "", emptyList(), folder = "f2")),
            folders = listOf(LinkSync.Folder("f1", "Chill"), LinkSync.Folder("f2", "Old")),
        )
        // Phone: new cover on p1, folder renamed. PC: moved p1 out of its folder, deleted folder f2.
        val phone = base.copy(playlists = listOf(base.playlists[0].copy(cover = "bbb"), base.playlists[1]), folders = listOf(LinkSync.Folder("f1", "Calm"), base.folders[1]))
        val pc = base.copy(playlists = listOf(base.playlists[0].copy(folder = null), base.playlists[1]), folders = listOf(base.folders[0]))
        val m = LinkSync.merge(base, phone, pc)
        assertEquals(listOf(LinkSync.Folder("f1", "Calm")), m.folders)
        assertEquals("bbb" to null, m.playlists[0].let { it.cover to it.folder })
        assertEquals(null, m.playlists[1].folder) // its folder is gone
        assertEquals(m, LinkSync.fromJson(org.json.JSONObject(LinkSync.toJson(m).toString())))
    }
}

class LinkSyncHealTest {
    @Test fun placeholdersBecomeTheSongOnceItIsHere() {
        val file = Track("content://9", "content://9", "Glass", "Other Band", "B", "Other Band", 1, 200_000, "M", null, "glass.mp3")
        val id = "~song:Other Band\u001FGlass"
        assertEquals(mapOf(id to "content://9"), LinkSync.heal(listOf(id, "~song:Nobody\u001FNothing"), listOf(file)))
    }
}

class LinkSyncQueueTest {
    @Test fun aQueueCarriesItsStartShuffleAndRepeat() {
        val q = LinkSync.Queue(listOf(LinkSync.Song(null, "Tides", "Lumen Trio"), LinkSync.Song("dz:5", "Paper Moon", "Velvet Hours")), emptyList(), 61_000,
            start = 1, shuffle = true, repeat = 2)
        assertEquals(q, LinkSync.queueFromJson(LinkSync.queueToJson(q)))
        // From an older Onda (without them): the first song, shuffle and repeat off.
        val old = LinkSync.queueFromJson(LinkSync.queueToJson(q).apply { remove("start"); remove("shuffle"); remove("repeat") })
        assertEquals(Triple(0, false, 0), Triple(old.start, old.shuffle, old.repeat))
    }
}

class LinkSyncPictureTest {
    @Test fun theProfilePictureFollowsTheSideThatChangedIt() {
        val base = LinkSync.Snapshot(picture = "aaa")
        // Changed on the phone: the phone's; changed on the PC: the PC's; removed on one side: removed.
        assertEquals("bbb", LinkSync.merge(base, LinkSync.Snapshot(picture = "bbb"), LinkSync.Snapshot(picture = "aaa")).picture)
        assertEquals("ccc", LinkSync.merge(base, LinkSync.Snapshot(picture = "aaa"), LinkSync.Snapshot(picture = "ccc")).picture)
        assertEquals("", LinkSync.merge(base, LinkSync.Snapshot(picture = "aaa"), LinkSync.Snapshot(picture = "")).picture)
        // An older Onda (no picture field) doesn't remove it.
        assertEquals("aaa", LinkSync.merge(base, LinkSync.Snapshot(picture = "aaa"), LinkSync.Snapshot(picture = null)).picture)
        assertEquals("aaa", LinkSync.fromJson(LinkSync.toJson(LinkSync.Snapshot(picture = "aaa"))).picture)
        assertNull(LinkSync.fromJson(LinkSync.toJson(LinkSync.Snapshot())).picture)
        assertEquals("gif", LinkSync.pictureType("GIF89a....".toByteArray()))
        assertEquals("png", LinkSync.pictureType(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals("jpg", LinkSync.pictureType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertNull(LinkSync.pictureType("not a picture".toByteArray()))
    }

    /** A song arriving by name lands on your file, else the server's copy; the PC's own Drive copy only when nothing else has it. */
    @Test fun aNameLandsOnTheServersCopyBeforeThePcsOwnDriveCopy() {
        val own = Track("proton:v~3", "proton:v~3", "Glass", "Dunes", "", "Dunes", 0, 0, "Proton Drive", null, "Dunes - Glass.mp3")
        val server = Track("srv:s3", "http://pi:4747/rest/stream?id=s3", "Glass", "Dunes", "A", "Dunes", 1, 200_000, "S", null, "")
        val file = Track("content://3", "content://3", "Glass", "Dunes", "A", "Dunes", 1, 200_000, "M", null, "glass.flac")
        val glass = LinkSync.Song(null, "Glass", "Dunes")
        assertEquals("srv:s3", LinkSync.Library(listOf(own, server), listOf(own, server), emptyMap()).id(glass))
        assertEquals("content://3", LinkSync.Library(listOf(own, server, file), listOf(own, server, file), emptyMap()).id(glass))
        assertEquals("proton:v~3", LinkSync.Library(listOf(own), listOf(own), emptyMap()).id(glass))
    }

    private fun own(id: String, title: String, artist: String, file: String = "", uri: String = id) =
        Track(id, uri, title, artist, "A", artist, 1, 200_000, "M", null, file)

    /** Versions of a title are different songs in lists: by the loose name the merge kept one and the others dropped out. */
    @Test fun versionsOfATitleAllStayInAList() {
        fun s(t: String, a: String = "Limp Bizkit") = LinkSync.Song(null, t, a)
        val pc = listOf(s("Rollin' (Air Raid Vehicle)"), s("Rollin' (Urban Assault Vehicle)"), s("THE AUTOTREM 1.0 (Sped Up)", "DJ RICK 013"))
        val phone = listOf(s("Rollin' (Air Raid Vehicle)"), s("THE AUTOTREM 1.0 (Slowed + Reverb)", "DJ RICK 013"))
        val base = listOf(s("Rollin' (Air Raid Vehicle)"))
        fun snap(songs: List<LinkSync.Song>) = LinkSync.Snapshot(listOf(LinkSync.Playlist("p", "P", "", songs)), emptyList(), songs, emptyList(), emptyList())
        val merged = LinkSync.merge(snap(base), snap(phone), snap(pc))
        val titles = setOf("Rollin' (Air Raid Vehicle)", "Rollin' (Urban Assault Vehicle)", "THE AUTOTREM 1.0 (Sped Up)", "THE AUTOTREM 1.0 (Slowed + Reverb)")
        assertEquals(titles, merged.playlists.single().songs.map { it.title }.toSet())
        assertEquals(titles, merged.liked.map { it.title }.toSet())
        // Case and spaces don't make another song.
        assertEquals(LinkSync.exactOf("Limp Bizkit", "Rollin'  (Air Raid Vehicle) "), LinkSync.exactOf("limp bizkit", "rollin' (air raid vehicle)"))
    }

    /** A name lands on that very version; written another way (credits) it still finds the song, never another version. */
    @Test fun aSongFindsItsOwnVersion() {
        val slowed = own("f1", "• Princess Mushroom • (Slowed)", "VDYCD")
        val ultra = own("f2", "• Princess Mushroom • (Ultra Slowed)", "VDYCD")
        val feat = own("f3", "Glass", "Dunes")
        val lib = LinkSync.Library(listOf(slowed, ultra, feat), listOf(slowed, ultra, feat), emptyMap())
        assertEquals("f2", lib.id(LinkSync.Song(null, "• Princess Mushroom • (Ultra Slowed)", "VDYCD")))
        assertEquals("f1", lib.id(LinkSync.Song(null, "• princess mushroom • (slowed)", "vdycd")))
        assertEquals("f3", lib.id(LinkSync.Song(null, "Glass (feat. Somebody)", "Dunes")))
        val only = LinkSync.Library(listOf(slowed), listOf(slowed), emptyMap())
        assertTrue(LinkSync.isMissing(only.id(LinkSync.Song(null, "• Princess Mushroom • (Ultra Slowed)", "VDYCD")))) // not the slowed one
        assertEquals(mapOf("~song:VDYCD\u001F• Princess Mushroom • (Slowed)" to "f1"),
            LinkSync.heal(listOf("~song:VDYCD\u001F• Princess Mushroom • (Slowed)", "~song:VDYCD\u001F• Princess Mushroom • (Ultra Slowed)"), listOf(slowed)))
    }

    /**
     * User (23 Dec): "DREAM (Slowed)" by "PR1SVX, PR1SVX" stayed greyed on the phone (and "Not in a playlist" there), and Get from
     * PC failed: the PC named the server's song with its artist written another way. Its server id is the same song.
     */
    @Test fun theServersIdFindsTheSongWhenItsArtistIsWrittenAnotherWay() {
        val server = own("srv:d1", "DREAM (Slowed)", "PR1SVX")
        val lib = LinkSync.Library(listOf(server), listOf(server), emptyMap())
        assertEquals("srv:d1", lib.id(LinkSync.Song(null, "DREAM (Slowed)", "PR1SVX, PR1SVX", ref = "srv:d1")))
        // Not when the id now is another song (another server, or the file changed).
        assertTrue(LinkSync.isMissing(lib.id(LinkSync.Song(null, "Other Song", "PR1SVX", ref = "srv:d1"))))
    }

    /** Two copies of one song (a file and its Drive copy): the copy the other device named comes back, by server id or file name. */
    @Test fun theCopyNamedComesBack() {
        val file = own("content://9", "Run It", "TTS Rav", file = "TTS Rav - Run It.mp3")
        val drive = own("srv:s9", "Run It", "TTS Rav", uri = "http://pi:4747/rest/stream?id=s9")
        val other = own("content://8", "Run It", "TTS Rav", file = "Run It (copy).mp3")
        val lib = LinkSync.Library(listOf(other, file, drive), listOf(other, file, drive), emptyMap())
        assertEquals("srv:s9", lib.id(lib.song("srv:s9")!!))
        assertEquals("content://9", lib.id(LinkSync.Song(null, "Run It", "TTS Rav", ref = "#tts rav - run it")))
        assertEquals("srv:s9", lib.song("srv:s9")!!.ref)
        assertEquals("#tts rav - run it", lib.song("content://9")!!.ref)
        // A server id naming another song isn't trusted: the name decides.
        assertEquals("content://8", lib.id(LinkSync.Song(null, "Run It", "TTS Rav", ref = "srv:nope")))
        // The hint travels.
        val snap = LinkSync.Snapshot(emptyList(), emptyList(), listOf(LinkSync.Song(null, "Run It", "TTS Rav", ref = "srv:s9")), emptyList(), emptyList())
        assertEquals("srv:s9", LinkSync.fromJson(LinkSync.toJson(snap)).liked.single().ref)
    }
}
