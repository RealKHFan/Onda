package io.github.realkhfan.onda.player

import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "This PC" while this phone plays: it pauses here, once, and hands over what the PC didn't get from the report. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PcTakeoverTest {
    private val exo = ExoPlayer.Builder(ApplicationProvider.getApplicationContext()).build()
    private fun song(n: Int) = MediaItem.Builder().setMediaId("s$n").setUri("file:///nowhere/$n.mp3").build()

    @After fun done() = exo.release()

    @Test fun pausesOnceAndHandsOverTheRestOfALongQueue() {
        exo.setMediaItems((0 until 60).map(::song), 3, 0)
        exo.prepare()
        exo.play()
        // The PC got s3 and the next 50 (s4..s53) from the report: s54..s59 are left for it.
        val rest = PcTakeover.take(1001, exo)!!
        assertEquals((54 until 60).map { "s$it" }, rest.map { it.mediaId })
        assertFalse(exo.playWhenReady)
        // The same takeover again (it came by the inbox and in the answer to a report): nothing more.
        exo.play()
        assertNull(PcTakeover.take(1001, exo))
        // A later takeover is a new one: handled again.
        assertEquals((54 until 60).map { "s$it" }, PcTakeover.take(1002, exo)!!.map { it.mediaId })
    }

    @Test fun aShortQueueLeavesNothingToHandOver() {
        exo.setMediaItems((0 until 5).map(::song), 0, 0)
        assertEquals(emptyList<String>(), PcTakeover.take(2001, exo)!!.map { it.mediaId })
        assertEquals((1 until 5).toList(), PcTakeover.upcoming(exo))
    }
}
