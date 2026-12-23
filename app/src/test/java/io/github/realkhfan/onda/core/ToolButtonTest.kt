package io.github.realkhfan.onda.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Backlog 17: tool buttons with nothing to do are greyed out and say why; with work they say how much. */
class ToolButtonTest {
    @Test fun nothingToDoIsGreyedOutWithWhy() =
        assertEquals(ToolButton("Match new songs", false, "No new songs."), ToolButton.of("Match new songs", 0, "No new songs."))

    @Test fun workShowsHowMuch() =
        assertEquals(ToolButton("Rename files from tags (12)", true, null), ToolButton.of("Rename files from tags", 12, "None."))

    @Test fun whileItRunsItStaysOpen() =
        assertEquals(ToolButton("Renaming… view progress", true, null), ToolButton.of("Rename files from tags", 0, "None.", busy = "Renaming… view progress"))
}
