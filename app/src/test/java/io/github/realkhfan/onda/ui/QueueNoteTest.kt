package io.github.realkhfan.onda.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** User report: adding a playlist to the queue showed "Added to queue" once for every song. */
class QueueNoteTest {
    @Test fun aWholeListGivesOneMessage() {
        val note = QueueNote()
        assertTrue(note.add()) // the first starts a run: the message is shown once it's over
        repeat(36) { assertFalse(note.add()) }
        assertEquals("Added 37 songs to the queue", note.take())
        assertTrue(note.add())
        assertEquals("Added to queue", note.take())
    }
}
