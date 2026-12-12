package io.github.realkhfan.onda.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import io.github.realkhfan.onda.core.Track
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** User report: a cover set on the PC reached the phone's lists, but the song already queued kept its old cover in the player. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueDetailsTest {
    private val exo = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
    private fun song(n: Int, cover: String?) =
        Track("srv:$n", "file:///nowhere/$n.mp3", "Song $n", "Lumen Trio", "Sea", "Lumen Trio", 0, 200_000, "Music server", cover)

    @After fun done() = exo.release()

    @Test fun queuedSongsTakeTheirNewCoverAndDetailsWithoutStopping() {
        val queued = (1..3).map { song(it, "https://server/cover/$it") }
        exo.setMediaItems(queued.map { it.toMediaItem() }, 1, 0)
        exo.prepare()
        var transitions = 0
        exo.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { transitions++ }
        })
        val now = queued.associateBy { it.id } + ("srv:2" to song(2, "file:///data/song-covers/abc").copy(title = "Song 2 (Edit)"))
        val items = (0 until exo.mediaItemCount).map(exo::getMediaItemAt)
        val changed = refreshedItems(items, now)
        assertEquals("only the song that changed", listOf(1), changed.map { it.first })
        changed.forEach { (i, item) -> exo.replaceMediaItem(i, item) }
        val current = exo.currentMediaItem!!
        assertEquals(Uri.parse("file:///data/song-covers/abc"), current.mediaMetadata.artworkUri)
        assertEquals("Song 2 (Edit)", current.mediaMetadata.title.toString())
        assertEquals(1, exo.currentMediaItemIndex)
        assertEquals("the same song goes on: no jump to another", 0, transitions)
        assertEquals(Uri.parse("file:///nowhere/2.mp3"), current.localConfiguration!!.uri)
        // Nothing new: nothing to change.
        assertTrue(refreshedItems((0 until exo.mediaItemCount).map(exo::getMediaItemAt), now).isEmpty())
        // Songs it doesn't know (previews) are left as they are.
        assertTrue(refreshedItems(listOf(MediaItem.Builder().setMediaId("dz:9").setUri("dzpreview:9").build()), now).isEmpty())
    }
}
