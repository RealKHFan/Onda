package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneOffset

class SmartTest {
    private fun t(id: String, title: String, ms: Long = 0) = Track(id, id, title, "A", "B", "A", 0, ms, "M", null)
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    @Test fun smartListsFollowYourPlays() {
        val a = t("a", "Alpha"); val b = t("b", "Bravo"); val c = t("c", "Charlie")
        val plays = listOf(Discovery.Play("a", "A", "Alpha", now - day), Discovery.Play("a", "A", "Alpha", now - 2 * day),
            Discovery.Play("b", "A", "Bravo", now - 90 * day))
        val by = mapOf("a" to a, "b" to b, "c" to c)
        assertEquals(listOf("a", "b"), Smart.list(Smart.Kind.TOP, listOf(a, b, c), plays, emptyList(), by::get, now).map { it.id })
        assertEquals(listOf("a"), Smart.list(Smart.Kind.REPEAT, listOf(a, b, c), plays, emptyList(), by::get, now).map { it.id })
        assertEquals(listOf("c"), Smart.list(Smart.Kind.NEVER, listOf(a, b, c), plays, emptyList(), by::get, now).map { it.id })
        assertEquals(listOf("c", "b"), Smart.list(Smart.Kind.FORGOTTEN, listOf(a, b, c), plays, listOf("a", "b", "c"), by::get, now).map { it.id })
    }

    @Test fun clockSortAndLength() {
        val (hours, days) = Smart.clock(listOf(Discovery.Play("a", "A", "x", 0)), ZoneOffset.UTC) // 1 Jan 1970, a Thursday, midnight
        assertEquals(1, hours[0]); assertEquals(1, days[3])
        val list = listOf(t("1", "b", 300_000), t("2", "a", 3_600_000))
        assertEquals(listOf("2", "1"), Smart.sorted(list, Smart.Sort.TITLE, emptyMap()).map { it.id })
        assertEquals(listOf("2", "1"), Smart.sorted(list, Smart.Sort.ADDED, emptyMap(), mapOf("1" to 100L, "2" to 200L)).map { it.id })
        assertEquals("1 h 5 min", Smart.length(list))
    }
}

class M3uTest {
    private fun t(id: String, title: String, artist: String, file: String) = Track(id, id, title, artist, "B", artist, 0, 200_000, "M", null, file)

    @Test fun roundTripAndMatchByFileOrName() {
        val a = t("content://a", "Paper Moon", "Velvet Hours", "Paper Moon.mp3")
        val b = t("srv:9", "Tides", "Lumen Trio", "tides.flac")
        val text = M3u.write("Night mix", listOf(a, b)) { if (it.id.startsWith("content:")) "Music/${it.fileName}" else null }
        val (name, entries) = M3u.parse(text, "x")
        assertEquals("Night mix", name)
        assertEquals(listOf(a.id, b.id), M3u.match(entries, listOf(a, b)))
        // A desktop file: absolute paths, matched by file name here.
        val desk = "#EXTM3U\n#EXTINF:200,Someone - Else\n/home/me/Music/Paper Moon.mp3\n"
        assertEquals(listOf(a.id), M3u.match(M3u.parse(desk, "d").second, listOf(a, b)))
    }

    @Test fun wantListIsArtistDashTitlePerLine() {
        val songs = listOf(RemoteTrack(1, "Paper Moon", "Velvet Hours", "A", null, null, 200), RemoteTrack(2, "Tides", "Lumen Trio", "B", null, null, 180))
        assertEquals("Velvet Hours - Paper Moon\nLumen Trio - Tides", M3u.wantList(songs))
        assertEquals("", M3u.wantList(emptyList()))
    }
}

class SuggestTest {
    private val now = 1_800_000_000_000L
    private fun play(artist: String, daysAgo: Int) = Discovery.Play("k$artist$daysAgo", artist, "T", now - daysAgo * 86_400_000L)

    @Test fun topArtistsAreRecentNamedAndOrdered() {
        val plays = listOf(play("Lumen Trio", 1), play("lumen trio", 2), play("Velvet Hours", 3), play("Unknown artist", 1),
            play("Unknown artist", 2), play("Old Band", 200), play("Old Band", 201))
        assertEquals(listOf("lumen trio", "Velvet Hours"), Smart.topArtists(plays, now, 5))
        assertEquals(listOf("Velvet Hours"), Smart.topArtists(plays, now, 5) { it.startsWith("lumen", true) })
    }

    @Test fun interleaveKeepsEverything() {
        assertEquals(listOf(1, 10, 11, 2, 12, 3), Smart.interleave(listOf(1, 2, 3), listOf(10, 11, 12)))
        assertEquals(listOf(10, 11), Smart.interleave(emptyList(), listOf(10, 11)))
    }

    @Test fun duplicatesGroupSameSong() {
        fun t(id: String, title: String, artist: String) = Track(id, id, title, artist, "B", artist, 0, 1, "M", null)
        val g = Smart.duplicates(listOf(t("1", "Tides", "Lumen"), t("2", "tides", "LUMEN"), t("3", "Other", "Lumen")))
        assertEquals(listOf(listOf("1", "2")), g.map { l -> l.map { it.id } })
    }

    /** The user's case: BAIXO, BAIXO (slowed), BAIXO (super slowed) and a second BAIXO file were all one "duplicate". */
    @Test fun versionsAndLengthsAreNotDuplicates() {
        fun t(id: String, title: String, sec: Int) = Track(id, id, title, "Xxanteria", "B", "Xxanteria", 0, sec * 1000L, "M", null)
        val g = Smart.duplicates(listOf(t("super", "BAIXO (super slowed)", 262), t("copy", "BAIXO", 151), t("slowed", "BAIXO (slowed)", 190),
            t("orig", "BAIXO", 152), t("alt", "BAIXO (ALT Version)", 149), t("remaster", "BAIXO [Remastered]", 153)))
        // Same title, version and note, within 3 s: the plain file, its copy and a remaster. "ALT Version" is another take.
        assertEquals(listOf(listOf("copy", "orig", "remaster")), g.map { l -> l.map { it.id } })
        // "super slowed" is another take than "slowed" even at the same length; a credit doesn't make another song.
        assertEquals(0, Smart.duplicates(listOf(t("a", "BAIXO (slowed)", 190), t("b", "BAIXO (super slowed)", 191))).size)
        assertEquals(1, Smart.duplicates(listOf(t("a", "BAIXO (feat. Someone)", 152), t("b", "BAIXO", 151))).size)
        assertEquals(1, Smart.duplicates(listOf(t("a", "BAIXO (2)", 151), t("b", "BAIXO", 151))).size) // a file's second copy
    }

    @Test fun songsInNoPlaylistAreTheOnesNoListHolds() {
        fun t(id: String) = Track(id, id, id, "A", "B", "A", 0, 0, "M", null)
        val lib = listOf(t("d"), t("c"), t("b"), t("a"))
        // a in a playlist, b liked, c only as a Spotify import's catalog entry shown as your file: d is left.
        val got = Smart.inNoPlaylist(lib, listOf(listOf("a", "deezer:7"), listOf("b"))) { if (it == "deezer:7") "c" else null }
        assertEquals(listOf("d"), got.map { it.id })
        assertEquals(listOf("a", "b", "c", "d"), Smart.inNoPlaylist(lib, emptyList()) { null }.map { it.id }) // A–Z
        // Your file is in a list: its Drive copy (the same song) isn't "not in a playlist".
        val file = Track("f", "f", "Somnus", "Yoko Shimomura", "X", "Y", 0, 0, "M", null)
        val drive = Track("srv:s", "http://s", "Somnus", "Yoko Shimomura", "X", "Y", 0, 0, "S", null)
        assertEquals(emptyList<String>(), Smart.inNoPlaylist(listOf(file, drive), listOf(listOf("f"))) { null }.map { it.id })
    }

    @Test fun heldSongsAreTheOnesAListHolds() {
        fun t(id: String, title: String) = Track(id, id, title, "A", "B", "A", 0, 0, "M", null)
        val lib = listOf(t("f", "Somnus"), t("srv:s", "Somnus"), t("g", "Other"), t("h", "Third"))
        // "f" in a list (so its Drive copy too), "h" only as a catalog entry shown as it.
        assertEquals(setOf("f", "srv:s", "h", "deezer:1"), Smart.held(lib, listOf(listOf("f"), listOf("deezer:1"))) { if (it == "deezer:1") "h" else null })
    }

    @Test fun possibleDuplicatesAreTheOnesWrittenAnotherWay() {
        fun t(id: String, title: String, sec: Int, artist: String = "DJ Samir") = Track(id, id, title, artist, "B", artist, 0, sec * 1000L, "M", null)
        fun ids(g: List<List<Track>>) = g.map { l -> l.map { it.id }.sorted() }
        // The version written another way, another note in brackets or braces, or a few seconds longer: maybe the same.
        assertEquals(listOf(listOf("bracket", "dash")), ids(Smart.possibleDuplicates(listOf(t("dash", "CALA BONITA - Slowed", 150), t("bracket", "CALA BONITA (Slowed)", 151)))))
        assertEquals(listOf(listOf("fc", "plain")), ids(Smart.possibleDuplicates(listOf(
            t("fc", "Lullaby (uet Remix) [SHE WILL] 1st +HD FC 99.91% {#1 725pp FC}", 200, "Hisatomi"), t("plain", "Lullaby (uet Remix)", 201, "Hisatomi")))))
        assertEquals(listOf(listOf("a", "b")), ids(Smart.possibleDuplicates(listOf(t("a", "TUDU!", 120), t("b", "TUDU!", 127)))))
        // Not: another version, much longer, another artist, or already a sure duplicate (shown above them).
        assertEquals(0, Smart.possibleDuplicates(listOf(t("a", "BAIXO (slowed)", 190), t("b", "BAIXO (super slowed)", 191))).size)
        assertEquals(0, Smart.possibleDuplicates(listOf(t("a", "TUDU!", 120), t("b", "TUDU!", 135))).size)
        assertEquals(0, Smart.possibleDuplicates(listOf(t("a", "TUDU!", 120), t("b", "TUDU!", 120, "Lekodj"))).size)
        assertEquals(0, Smart.possibleDuplicates(listOf(t("a", "TUDU!", 120), t("b", "TUDU! (2)", 121))).size)
        // A sure pair plus a third maybe: one group with all three.
        assertEquals(listOf(listOf("a", "b", "c")), ids(Smart.possibleDuplicates(listOf(t("a", "TUDU!", 120), t("b", "TUDU!", 121), t("c", "TUDU! [Official Video]", 126)))))
        // "Not the same" hides the group; a new copy makes a new group, shown again.
        val pair = listOf(t("x", "MTG AFRICANO - Slowed", 150), t("y", "MTG AFRICANO (Slowed)", 150))
        val key = Smart.groupKey(pair)
        assertEquals(key, Smart.groupKey(pair.reversed()))
        assertEquals(0, Smart.possibleDuplicates(pair, setOf(key)).size)
        assertEquals(1, Smart.possibleDuplicates(pair + t("z", "MTG AFRICANO [Slowed]", 152), setOf(key)).size)
    }

    @Test fun aSongOfUnknownLengthJoinsOnlyWhenItCantBeWrong() {
        fun t(id: String, sec: Int) = Track(id, id, "BAMBAM", "Ängie", "B", "Ängie", 0, sec * 1000L, "M", null)
        assertEquals(listOf(listOf("a", "b", "x")), Smart.duplicates(listOf(t("a", 180), t("x", 0), t("b", 181))).map { l -> l.map { it.id } })
        // Two lengths (a remix twice and its slowed take, say): the unknown one can't be placed, so it's left alone.
        assertEquals(listOf(listOf("a", "b")), Smart.duplicates(listOf(t("a", 180), t("x", 0), t("b", 181), t("slow", 240))).map { l -> l.map { it.id } })
    }
}
