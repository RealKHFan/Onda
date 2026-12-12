package io.github.realkhfan.onda.player

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemotePlayerTest {
    @Test fun showsWhatThePcPlays() {
        val p = RemotePlayer(Looper.getMainLooper(), CoroutineScope(Dispatchers.Unconfined))
        p.show(JSONObject().put("has", true).put("playing", true).put("key", "file:///a.flac").put("title", "Tides").put("artist", "Lumen Trio")
            .put("pos", 61_000).put("dur", 200_000).put("volume", 0.5)
            .put("next", JSONArray().put(JSONObject().put("key", "dz:7").put("title", "Paper Moon").put("artist", "Velvet Hours"))))
        assertEquals("Tides", p.mediaMetadata.title.toString())
        assertTrue(p.isPlaying)
        assertEquals(2, p.mediaItemCount)
        assertTrue(p.currentPosition >= 61_000)
        assertEquals(200_000L, p.duration)
        assertEquals(0.5f, p.volume, 0.001f)
        assertTrue(p.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        assertTrue(p.isCommandAvailable(Player.COMMAND_SEEK_TO_MEDIA_ITEM)) // a song further down the PC's queue
        p.removeMediaItem(0) // never the song playing
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Tides", p.mediaMetadata.title.toString())
        p.show(JSONObject().put("has", false))
        assertEquals(Player.STATE_IDLE, p.playbackState)
    }

    /**
     * The PC plays a song this phone has too: it shows as yours (your id, so the list marks it as playing; your cover, as the PC
     * sends only web covers). Before, the mini player showed no cover and Liked Songs didn't mark the song.
     */
    @Test fun aSongYouHaveShowsAsYours() {
        val p = RemotePlayer(Looper.getMainLooper(), CoroutineScope(Dispatchers.Unconfined))
        fun t(id: String, uri: String, art: String?) = io.github.realkhfan.onda.core.Track(id, uri, "Cold", "Jvla", "Deluxe", "Jvla", 0, 180_000, "", art)
        val drive = t("srv:9", "http://pi:4747/rest/stream?id=9", "http://pi:4747/rest/getCoverArt?id=9")
        val file = t("content://music/7", "content://music/7", "content://io.github.realkhfan.onda.art/art/abc")
        p.show(JSONObject().put("has", true).put("playing", true).put("key", "/home/tim/Music/Cold.flac").put("title", "Cold").put("artist", "JVLA")
            .put("next", JSONArray().put(JSONObject().put("key", "dz:7").put("title", "Paper Moon").put("artist", "Velvet Hours"))
                .put(JSONObject().put("key", "/home/tim/Music/x.mp3").put("title", "Only There").put("artist", "Someone"))))
        assertEquals("/home/tim/Music/Cold.flac", p.currentMediaItem?.mediaId) // nothing known yet
        p.own = RemotePlayer.ownIndex(library = listOf(drive), every = listOf(drive, file))
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("content://music/7", p.currentMediaItem?.mediaId) // a file here before the same song on the server, like synced lists
        assertEquals("content://io.github.realkhfan.onda.art/art/abc", p.mediaMetadata.artworkUri.toString())
        assertEquals("Jvla", p.mediaMetadata.artist.toString()) // as this phone shows it
        assertEquals("dz:7", p.getMediaItemAt(1).mediaId) // catalog songs keep their key
        assertEquals("/home/tim/Music/x.mp3", p.getMediaItemAt(2).mediaId) // only on the PC
    }

    @Test fun showsAndSwitchesThePcsShuffleAndRepeat() {
        val p = RemotePlayer(Looper.getMainLooper(), CoroutineScope(Dispatchers.Unconfined))
        p.show(JSONObject().put("has", true).put("playing", true).put("title", "Tides").put("shuffle", true).put("repeat", 2))
        assertTrue(p.shuffleModeEnabled)
        assertEquals(Player.REPEAT_MODE_ONE, p.repeatMode)
        // Shown at once (the PC isn't reachable in this test; its next answer would confirm it).
        p.shuffleModeEnabled = false
        p.repeatMode = Player.REPEAT_MODE_ALL
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(false, p.shuffleModeEnabled)
        assertEquals(Player.REPEAT_MODE_ALL, p.repeatMode)
        assertEquals(listOf(0, 1, 2), listOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE).map(RemotePlayer::pcRepeat))
        assertEquals(Player.REPEAT_MODE_ONE, RemotePlayer.exoRepeat(2))
    }

    @Test fun playerItemsBecomeSongsThePcCanFind() {
        val mine = MediaItem.Builder().setMediaId("content://9").setMediaMetadata(MediaMetadata.Builder().setTitle("Glass").setArtist("Other Band").build()).build()
        val preview = MediaItem.Builder().setMediaId("dz:7").setMediaMetadata(MediaMetadata.Builder().setTitle("Paper Moon").setArtist("Velvet Hours").build()).build()
        val q = RemotePlayer.queueOf(listOf(mine, preview), 5000)
        assertEquals(listOf(null, "dz:7"), q.songs.map { it.key })
        assertEquals("Glass", q.songs[0].title)
        assertEquals(listOf("dz:7"), q.catalog.map { it.key })
        assertEquals(5000L, q.positionMs)
    }
}
