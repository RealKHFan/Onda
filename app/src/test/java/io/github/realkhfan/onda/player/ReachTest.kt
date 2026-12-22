package io.github.realkhfan.onda.player

import io.github.realkhfan.onda.core.Track
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** User report: away from home without the VPN, greyed songs and every Drive song were still tried, one timeout each. */
class ReachTest {
    private fun t(id: String, uri: String) = Track(id, uri, id, "A", "B", "A", 0, 0, "", null)
    private val file = t("content://1", "content://1")
    private val drive = t("srv:s1", "http://10.0.0.2:4747/rest/stream?id=s1")
    private val kept = t("srv:s2", "file:///data/offline/s2.mp3") // kept offline: a file
    private val cachedDrive = t("srv:s3", "http://10.0.0.2:4747/rest/stream?id=s3")
    private val pcOnly = t("~song:A\u001FOnly on the PC", "")
    private val preview = t("deezer:5", "http://cdn/preview.mp3")

    @After fun tearDown() { Reach.back(); Reach.whole = { false } }

    @Test fun whatCanPlayWithTheServerThereAndAway() {
        Reach.whole = { it.endsWith("id=s3") }
        assertEquals(listOf(true, true, true, true, false, true), listOf(file, drive, kept, cachedDrive, pcOnly, preview).map(Reach::playable))
        Reach.lost()
        assertTrue(Reach.away.value)
        assertEquals(listOf(true, false, true, true, false, true), listOf(file, drive, kept, cachedDrive, pcOnly, preview).map(Reach::playable))
        Reach.back()
        assertTrue(Reach.playable(drive))
    }

    @Test fun aListStartsAtTheSongYouPickedOrTheNextOneThatCanPlay() {
        val list = listOf("a", "x", "b", "x", "c")
        val ok = { s: String -> s != "x" }
        assertEquals(listOf("a", "b", "c") to 1, Reach.pick(list, 2, ok)) // "b"
        assertEquals(listOf("a", "b", "c") to 1, Reach.pick(list, 1, ok)) // a greyed one picked: the next that can play
        assertEquals(listOf("a", "b", "c") to 0, Reach.pick(list, 9, ok)) // past the end: from the top
        assertNull(Reach.pick(listOf("x", "x"), 0, ok))
    }

    @Test fun afterNoAnswerItGoesOnToTheNextSongOnThePhone() {
        val queue = listOf(drive, drive, kept, file)
        Reach.lost()
        assertEquals(2, Reach.nextPlayable(queue.size, 0) { Reach.playable(queue[it]) })
        assertEquals(-1, Reach.nextPlayable(2, 0) { Reach.playable(queue[it]) })
        assertFalse(Reach.playable(queue[1]))
    }
}
