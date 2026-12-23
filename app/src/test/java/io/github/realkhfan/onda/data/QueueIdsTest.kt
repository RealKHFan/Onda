package io.github.realkhfan.onda.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Backlog 27: which songs Onda Server still has to write or rename (0.1.17), and which of yours it's done with. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueIdsTest {
    @Test fun theQueuedSongsAreRead() {
        val st = Subsonic.parseScan(JSONObject("""{"scanStatus":{"ondaWriting":2,"ondaWritingIds":["a","b"],"ondaRenamingIds":[]}}"""))
        assertEquals(setOf("a", "b"), st.writingIds)
        assertEquals(emptySet<String>(), st.renamingIds)
        val old = Subsonic.parseScan(JSONObject("""{"scanStatus":{"ondaWriting":2}}""")) // before 0.1.17: only counts
        assertNull(old.writingIds)
    }

    @Test fun doneIsWhatsNoLongerQueued() {
        assertEquals(setOf("srv:a"), Subsonic.finished(listOf("srv:a", "srv:b"), setOf("b"), "srv:"))
        assertEquals(emptySet<String>(), Subsonic.finished(listOf("srv:a"), null, "srv:")) // an older server can't tell
    }
}
