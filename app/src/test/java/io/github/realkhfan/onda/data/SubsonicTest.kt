package io.github.realkhfan.onda.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubsonicTest {

    private val cfg = Subsonic.Config("http://192.168.1.20:4533", "rkf", "c19b2d", "tok")

    @Test fun tokenMatchesTheSpecExample() {
        // Worked example from the OpenSubsonic docs: password "sesame", salt "c19b2d".
        assertEquals("26719a1196d2a940705a59634eb18eab", Subsonic.token("sesame", "c19b2d"))
    }

    @Test fun urlsCarryAuthAndQuality() {
        val orig = Subsonic.streamUrl(cfg, "abc", 0)
        assertTrue(orig.startsWith("http://192.168.1.20:4533/rest/stream?id=abc&u=rkf&t=tok&s=c19b2d"))
        assertFalse(orig.contains("maxBitRate"))
        assertTrue(Subsonic.streamUrl(cfg, "abc", 128).contains("maxBitRate=128&format=mp3"))
        assertTrue(Subsonic.coverUrl(cfg, "mf-1").contains("/rest/getCoverArt?id=mf-1&size=600"))
    }

    @Test fun parsesSongsAndSkipsFolders() {
        val r = Subsonic.unwrap("""
            {"subsonic-response":{"status":"ok","version":"1.16.1","searchResult3":{"song":[
              {"id":"s1","title":"First","artist":"Band","album":"Record","displayAlbumArtist":"Band & Friends",
               "track":3,"duration":201,"coverArt":"mf-1"},
              {"id":"d1","title":"Folder","isDir":true},
              {"id":"s2","title":"Second","displayArtist":"Solo"}
            ]}}}
        """.trimIndent())
        val songs = Subsonic.parseSongs(r)
        assertEquals(listOf("s1", "s2"), songs.map { it.id })
        assertEquals("Band & Friends", songs[0].albumArtist)
        assertEquals(201, songs[0].durationSec)
        assertEquals("Solo", songs[1].artist)
        assertNull(songs[1].coverArt)
    }

    @Test fun emptyLibraryIsEmpty() {
        assertTrue(Subsonic.parseSongs(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","searchResult3":{}}}""")).isEmpty())
    }

    @Test fun wrongLoginIsCode40() {
        val e = runCatching {
            Subsonic.unwrap("""{"subsonic-response":{"status":"failed","error":{"code":40,"message":"Wrong username or password"}}}""")
        }.exceptionOrNull()
        assertEquals(40, (e as Subsonic.ApiError).code)
    }

    @Test fun normalizesPastedAddresses() {
        assertEquals("http://192.168.1.20:4533", Subsonic.normalizeUrl(" 192.168.1.20:4533/ "))
        assertEquals("https://music.example.org", Subsonic.normalizeUrl("https://music.example.org/app/#/album/123"))
        assertEquals("http://nas:4533", Subsonic.normalizeUrl("http://nas:4533/rest"))
    }

    @Test fun privateHostsAreRecognised() {
        listOf("http://192.168.1.20:4533", "http://10.0.0.2", "http://172.20.1.1", "http://100.101.1.2",
            "http://raspberrypi:4533", "http://pi.local:4533", "http://[fd00::5]:4533").forEach { assertTrue(it, Subsonic.isPrivateHost(it)) }
        listOf("http://203.0.113.9:4533", "http://music.example.org", "http://172.40.1.1").forEach { assertFalse(it, Subsonic.isPrivateHost(it)) }
    }

    @Test fun ondaServerIsRecognised() {
        assertTrue(Subsonic.isOnda(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","serverVersion":"0.1.0"}}""")))
        assertFalse(Subsonic.isOnda(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome"}}""")))
        assertFalse(Subsonic.isOnda(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}""")))
    }

    @Test fun ondaServerSaysWhichDriveFileEachSongIs() {
        val r = Subsonic.unwrap("""{"subsonic-response":{"status":"ok","version":"1.16.1","type":"onda","searchResult3":{"song":[
            {"id":"a","title":"Glass","artist":"Dunes","ondaDriveId":"vol~abc"},{"id":"b","title":"Tides","artist":"Lumen Trio"}]}}}""")
        assertEquals(listOf("vol~abc", null), Subsonic.parseSongs(r).map { it.driveId })
    }

    @Test fun ondaServerSongsCarryTheirFileTheirQualityAndWhoseDriveItIs() {
        val r = Subsonic.unwrap("""{"subsonic-response":{"status":"ok","type":"onda","searchResult3":{"song":[
            {"id":"s1","title":"Bad example","artist":"takayan","path":"takayan/Takayan - Bad Example.flac","suffix":"FLAC","bitRate":905,"parent":"tim","ondaDriveId":"v~1"},
            {"id":"s2","title":"Tides","artist":"Lumen Trio","path":"Tides.mp3","suffix":"mp3","bitRate":320,"parent":"anna","ondaDriveId":"v~2"},
            {"id":"s3","title":"Glass","artist":"Dunes"}]}}}""")
        val songs = Subsonic.parseSongs(r)
        assertEquals("FLAC · 905 kbps", songs[0].quality)
        assertEquals("MP3 · 320 kbps", songs[1].quality)
        assertNull(songs[2].quality) // a server that doesn't say
        fun t(id: String, title: String, artist: String) = io.github.realkhfan.onda.core.Track(id, id, title, artist, "", artist, 0, 0, "Music server", null)
        // Rename files: only your own Drive songs, with their file name and a folder per Drive folder.
        val files = Subsonic.driveFiles(listOf(t("srv:s1", "Bad example", "takayan"), t("srv:s2", "Tides", "Lumen Trio"), t("srv:s3", "Glass", "Dunes")), songs, "Tim", "srv:")
        assertEquals(listOf("srv:s1"), files.map { it.id })
        assertEquals("Takayan - Bad Example.flac" to "drive:takayan", files[0].fileName to files[0].folderName)
        assertEquals(listOf("Takayan - Bad Example.flac" to "takayan - Bad example.flac"),
            io.github.realkhfan.onda.core.FileNames.plan(files).map { it.from to it.to })
        assertTrue(Subsonic.renameUrl(cfg, "s1", "a b.flac").contains("/rest/ondaRename?id=s1&name=a+b.flac&u=rkf"))
        assertTrue(Subsonic.renameUrl(cfg, "s1", "a.flac", later = true).contains("ondaRename?id=s1&name=a.flac&queue=1&u=rkf"))
        // Onda's stand-ins for missing details never go into a file.
        assertTrue(Subsonic.writeTagsUrl(cfg, "s1", "Tides", "Unknown artist", "Unknown album").contains("ondaWriteTags?id=s1&title=Tides&artist=&album=&u="))
    }

    @Test fun versions() {
        assertTrue(Subsonic.atLeast("0.1.3", "0.1.3"))
        assertTrue(Subsonic.atLeast("0.1.10", "0.1.4"))
        assertTrue(Subsonic.atLeast("1.0", "0.1.4"))
        assertFalse(Subsonic.atLeast("0.1.2", "0.1.3"))
        assertFalse(Subsonic.atLeast("", "0.1.3"))
        assertFalse(Subsonic.atLeast("0.1.x", "0.1.3"))
        val e = Subsonic.ApiError(0, "startScan isn't supported by Onda Server.")
        assertTrue(Subsonic.refusal(e, "0.1.2", Subsonic.SCAN_AND_RENAME, "do that").startsWith("Your Onda Server (0.1.2) can't do that yet. Update it to 0.1.3"))
        assertEquals("Onda Server: That song isn't in your library.", Subsonic.refusal(Subsonic.ApiError(0, "That song isn't in your library."), "0.1.4", "0.1.3", "x"))
    }

    @Test fun scanStatus() {
        val st = Subsonic.parseScan(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","scanStatus":{"scanning":true,"count":288,"ondaIndexing":true,"ondaWithDetails":200,"ondaProblem":null}}}"""))
        assertEquals(Subsonic.Scan(true, 288, true, 200, null), st)
        assertEquals(Subsonic.Scan(false, 0, false, 0, null), Subsonic.parseScan(Subsonic.unwrap("""{"subsonic-response":{"status":"ok"}}""")))
        assertEquals(Subsonic.Scan(false, 3, false, 0, null, renaming = 870, renameFailed = 2), Subsonic.parseScan(Subsonic.unwrap(
            """{"subsonic-response":{"status":"ok","scanStatus":{"scanning":false,"count":3,"ondaRenaming":870,"ondaRenameFailed":2}}}""")))
    }

    // ---------- Identify by sound ----------

    private fun song(id: String, owner: String = "tim", tagless: Boolean = false, identified: Subsonic.Identified? = null) =
        Subsonic.Song(id, "T$id", "A", "", "A", 0, 200, null, owner = owner, tagless = tagless, identified = identified)

    @Test fun identifyShowsWhatItCanDoAndDid() {
        val found = Subsonic.Identified("Glass", "Dune", "", 0.9)
        val none = Subsonic.Identified("", "", "", 0.0, none = true)
        val songs = listOf(song("1", tagless = true), song("2", tagless = true), song("3"), song("4", identified = found),
            song("5", identified = none), song("6", tagless = true, identified = none), song("x", owner = "ana", tagless = true))
        val v = Subsonic.identifyView(songs, "tim", edited = setOf("srv:2"), prefix = "srv:")
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), v.mine.map { it.id }) // another user's songs aren't yours to send
        assertEquals(listOf("1"), v.nameless.map { it.id }) // 2 you edited yourself, 6 was asked already
        assertEquals(listOf("1", "2", "3"), v.unchecked.map { it.id })
        assertEquals(1, v.known)
        assertEquals(listOf("5", "6"), v.unknown.map { it.id })
    }

    @Test fun identifySaysHowLongAndHowItEnded() {
        assertEquals("about a minute", Subsonic.identifyTime(10))
        assertEquals("about 7 minutes", Subsonic.identifyTime(100))
        assertEquals("about 2 hours", Subsonic.identifyTime(1775))
        assertEquals("about 1.5 hours", Subsonic.identifyTime(1300))
        assertEquals("Done. What AcoustID found is below.", Subsonic.identifyDone(0, null, 0))
        assertEquals("Onda Server still listens to 3 songs. Stopped: AcoustID: invalid API key", Subsonic.identifyDone(3, "AcoustID: invalid API key", 5))
        assertTrue(Subsonic.identifyDone(0, null, 2).startsWith("2 couldn't be fingerprinted"))
        assertEquals("Stopped. What AcoustID found so far is below.", Subsonic.identifyDone(0, null, 0, stopped = true))
    }

    @Test fun theServerSaysWhetherItKeepsAKey() {
        fun scan(extra: String) = Subsonic.parseScan(org.json.JSONObject("""{"scanStatus":{"scanning":false,"count":3$extra}}"""))
        assertNull(scan("").acoustidKey) // a server before 0.1.11 can't say
        assertEquals(true, scan(""","ondaAcoustidKey":true""").acoustidKey)
        assertEquals(false, scan(""","ondaAcoustidKey":false""").acoustidKey)
    }

    @Test fun theServersProblemsReadNewestFirstInPlainWords() {
        val r = Subsonic.unwrap("""{"subsonic-response":{"status":"ok","version":"1.16.1","ondaProblems":{"problem":[
            {"at":1000,"where":"write","what":"Couldn't write into a.mp3","user":"tim","detail":"Traceback: …","times":3},
            {"at":5000,"where":"crash?","what":"Onda Server stopped without shutting down","user":null,"detail":""},
            {"at":3000,"what":"No place said"}]}}}""")
        val list = Subsonic.parseProblems(r)
        assertEquals(listOf(5000L, 3000L, 1000L), list.map { it.at })
        assertEquals(null, list[0].user) // the whole server's
        assertEquals("tim", list[2].user)
        assertEquals(listOf(1, 1, 3), list.map { it.times })
        assertEquals("server", list[1].where)
        assertEquals("Onda Server", Subsonic.problemPlace(list[0].where)) // a place an older app doesn't know
        assertEquals("Writing details into files", Subsonic.problemPlace("write"))
        assertTrue(Subsonic.parseProblems(Subsonic.unwrap("""{"subsonic-response":{"status":"ok"}}""")).isEmpty())
        val st = Subsonic.parseScan(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","scanStatus":{"ondaProblemAt":5000}}}"""))
        assertEquals(5000L, st.problemAt)
        assertEquals(0L, Subsonic.parseScan(Subsonic.unwrap("""{"subsonic-response":{"status":"ok","scanStatus":{}}}""")).problemAt)
    }

    @Test fun aProblemSaysWhenAndCopiesWithItsDetails() {
        val utc = java.time.ZoneOffset.UTC
        val at = java.time.LocalDateTime.of(2026, 12, 16, 20, 53, 7).toInstant(utc).toEpochMilli()
        assertEquals("just now", Subsonic.problemWhen(at, at + 30_000, utc))
        assertEquals("5 min ago", Subsonic.problemWhen(at, at + 5 * 60_000, utc))
        assertEquals("3 h ago", Subsonic.problemWhen(at, at + 3 * 3_600_000 + 60_000, utc))
        assertEquals("16 Dec, 20:53", Subsonic.problemWhen(at, at + 2 * 86_400_000, utc))
        val p = Subsonic.Problem(at, "rename", "Couldn't rename b.mp3: taken", "tim", 2, "Traceback (most recent call last):\n  boom\n")
        assertEquals("2026-12-16 20:53:07 · Renaming files · tim · 2 times\nCouldn't rename b.mp3: taken\n\nTraceback (most recent call last):\n  boom",
            Subsonic.problemText(p, utc))
        assertEquals("2026-12-16 20:53:07 · Onda Server\nIt crashed", Subsonic.problemText(Subsonic.Problem(at, "server", "It crashed", null), utc))
    }

    @Test fun theProblemsPageNeedsOndaServer0113() {
        assertFalse(Subsonic.atLeast("0.1.12", Subsonic.PROBLEMS))
        assertTrue(Subsonic.atLeast("0.1.13", Subsonic.PROBLEMS))
        assertTrue(Subsonic.problemsUrl(cfg, clear = true).contains("/rest/ondaProblems?clear=1&u=rkf"))
    }
}
