package io.github.realkhfan.onda.player

import android.net.Uri
import androidx.media3.common.MediaItem
import io.github.realkhfan.onda.core.Match
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.PlaylistStore
import io.github.realkhfan.onda.data.Subsonic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 0.41.0: a written file never joins an old kept start, a boost that stopped doesn't keep everything quiet, Next past the end reshuffles. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackFixesTest {
    private val cfg = Subsonic.Config("http://10.0.0.2:4747", "tim", "s4lt", "tok")

    @Test fun aFilesVersionIsInItsAddressSoACacheNeverJoinsTwoVersions() {
        val a = Subsonic.streamUrl(cfg, "s1", 0, "1a2b3c4d")
        val b = Subsonic.streamUrl(cfg, "s1", 0, "9f8e7d6c")
        assertTrue(a != b) // a new key in the players' caches
        assertEquals("1a2b3c4d", Subsonic.revOf(a))
        assertNull(Subsonic.revOf(Subsonic.streamUrl(cfg, "s1", 0)))
        assertEquals("1a2b3c4d", Subsonic.revOf(Subsonic.downloadUrl(cfg, "s1", "1a2b3c4d")))
        assertTrue(Subsonic.streamUrl(cfg, "s1", 128, "1a2b3c4d").contains("id=s1&r=1a2b3c4d&maxBitRate=128&format=mp3"))
        // From the server (0.1.14), or from the cover link's ending (0.1.9–0.1.13); never a guess.
        val r = Subsonic.unwrap("""{"subsonic-response":{"status":"ok","searchResult3":{"song":[
            {"id":"s1","title":"A","coverArt":"s1-0badc0de","ondaRev":"1a2b3c4d"},
            {"id":"s2","title":"B","coverArt":"s2-0badc0de"},
            {"id":"s3","title":"C","coverArt":"al-77"},
            {"id":"s4","title":"D"}]}}}""")
        assertEquals(listOf("1a2b3c4d", "0badc0de", null, null), Subsonic.parseSongs(r).map { it.rev })
        // Kept between starts; a list saved by an older Onda takes it from the cover.
        val song = Subsonic.parseSongs(r)[0]
        assertEquals("1a2b3c4d", Subsonic.songFrom(Subsonic.songJson(song)).rev)
        assertEquals("0badc0de", Subsonic.songFrom(Subsonic.songJson(song).apply { remove("rev"); put("cover", "s1-0badc0de") }).rev)
    }

    @Test fun songsStillToComeFollowTheirFilesNewAddressTheOnePlayingKeepsItsOwn() {
        fun t(n: Int, rev: String) = Track("srv:$n", Subsonic.streamUrl(cfg, "$n", 0, rev), "Song $n", "Lumen Trio", "Sea", "Lumen Trio", 0, 200_000, "Music server", null)
        val queued = (1..3).map { t(it, "aaaaaaaa").toMediaItem() } + MediaItem.Builder().setMediaId("/music/x.mp3").setUri("file:///music/x.mp3").build()
        val now = (1..3).associate { "srv:$it" to t(it, "bbbbbbbb") } + ("/music/x.mp3" to Track("/music/x.mp3", "file:///music/y.mp3", "X", "Y", "Z", "Y", 0, 0, "", null))
        val changed = refreshedItems(queued, now, current = 1)
        assertEquals(listOf(0, 2, 3), changed.map { it.first }) // the one playing changes nothing it doesn't have to
        assertTrue(changed.take(2).all { (_, item) -> Subsonic.revOf(item.localConfiguration!!.uri.toString()) == "bbbbbbbb" })
        assertEquals(Uri.parse(t(1, "bbbbbbbb").uri), changed[0].second.localConfiguration!!.uri)
        assertEquals(Uri.parse("file:///music/x.mp3"), changed[2].second.localConfiguration!!.uri) // your own file keeps its place
    }

    @Test fun nextOnTheLastSongIsANewRoundLikeTheLoopItself() {
        assertTrue(looped(prev = 9, now = 0, count = 10, auto = true)) // ended by itself
        assertTrue(looped(prev = 9, now = 0, count = 10, auto = false)) // Next on the last song (repeat all)
        assertFalse(looped(prev = 0, now = 9, count = 10, auto = false)) // Previous on the first: not a new round
        assertFalse(looped(prev = 4, now = 0, count = 10, auto = false)) // a jump back in the queue
        assertFalse(looped(prev = 4, now = 5, count = 10, auto = true))
    }

    @Test fun aBoostThatIsntWorkingIsntTakenBackDown() {
        // Even loudness on, a song at −3 dB: with the 8 dB boost working the volume takes it back down (−11 dB)...
        assertEquals(Math.pow(10.0, -11.0 / 20).toFloat(), Effects.volume(true, -3.0, 8, 1f, 1f), 1e-4f)
        // ...without it, only the song's own level: before, the −11 dB stayed and everything was quieter until Onda restarted.
        assertEquals(Math.pow(10.0, -3.0 / 20).toFloat(), Effects.volume(true, -3.0, 0, 1f, 1f), 1e-4f)
        assertEquals(0.5f, Effects.volume(false, -3.0, 8, 0.5f, 1f), 1e-4f)
    }

    @Test fun aPlaylistHoldsASongAlsoAsTheSpotifyEntryShownAsIt() {
        val ownOf = mapOf("dz:777" to "srv:s1")::get
        assertTrue(PlaylistStore.holds(listOf("srv:s1"), "srv:s1", ownOf))
        assertTrue(PlaylistStore.holds(listOf("dz:1", "dz:777"), "srv:s1", ownOf)) // ticked in Add to playlist, so no second copy
        assertFalse(PlaylistStore.holds(listOf("dz:1"), "srv:s1", ownOf))
    }

    @Test fun namesAreWorkedOutOnceAndAListFromYourPcIsQuick() {
        // Remembered, and the same as before.
        assertEquals("dopa", Match.norm("Dopa (feat. X) [Remastered]"))
        assertEquals("dopa", Match.norm("Dopa (feat. X) [Remastered]"))
        assertEquals("七つの海", Match.norm("七つの海"))
        // A big library and big lists: what held the screen for seconds at every sync (the report's stalls).
        val songs = (1..5000).map { Track("/m/$it.mp3", "file:///m/$it.mp3", "Song number $it (Remix)", "Artist ${it % 300} feat. Guest", "A", "A", 0, 0, "", null) }
        val started = System.nanoTime()
        repeat(3) {
            val lib = LinkSync.Library(songs, songs, emptyMap())
            (1..5000).forEach { n -> lib.id(LinkSync.Song(null, "Song number $n (Remix)", "Artist ${n % 300} feat. Guest")) }
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("three syncs' worth took $ms ms", ms < 6_000)
        val titles = Match.Titles(songs)
        assertEquals("/m/4321.mp3", titles.find("Song Number 4321", "Artist 121")?.id)
    }
}
