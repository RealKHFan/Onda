package io.github.realkhfan.onda.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.onda.core.LyricLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The lyrics in the side panel (360 dp) and full screen: the sung line is never cut off, and every tool fits. */
@OptIn(ExperimentalTestApi::class)
class LyricsViewTest {
    private val lines = listOf(
        LyricLine(0, "Before"),
        LyricLine(1000, "Глянь, мы в чёртовой сказке, стены страстью пропитаны насквозь, and the words keep going on"),
        LyricLine(2000, "After"),
    )

    /** The rightmost pixel of the sung line (only it is drawn fully white). */
    private fun sungLineRight(width: Int, big: Boolean): Int {
        val scene = androidx.compose.ui.ImageComposeScene(width, 700, Density(1f)) {
            Box(Modifier.size(width.dp, 700.dp).background(Color(0xFF2A2040))) {
                LyricLineList(lines, active = 1, size = if (big) 34.sp else 22.sp, big = big) {}
            }
        }
        try {
            val img = scene.render()
            val px = org.jetbrains.skia.Bitmap.makeFromImage(img)
            var right = -1
            for (y in 0 until px.height) for (x in 0 until px.width) {
                val c = px.getColor(x, y)
                if ((c shr 16 and 0xFF) > 230 && (c shr 8 and 0xFF) > 230 && (c and 0xFF) > 230 && x > right) right = x
            }
            return right
        } finally { scene.close() }
    }

    @Test fun theSungLineIsNotCutOffInThePanelOrFullScreen() {
        for ((width, big, start) in listOf(Triple(360, false, 16), Triple(1040, true, 48))) {
            val wrap = (width - start - 16) / 1.35f // lines are laid out this wide, then the sung one grows 1.35×
            val right = sungLineRight(width, big)
            assertTrue("$width: the grown line reaches past its unscaled width (right edge $right)", right > start + wrap * 1.2f)
            assertTrue("$width: and stays inside the view (right edge $right)", right < width - 4)
        }
    }

    @Test fun everyToolFitsTheSidePanel() = runComposeUiTest {
        var size = 0f
        var shift = 0L
        setContent { Box(Modifier.width(360.dp)) { LyricsToolRow(true, -3000, true, false, { shift += it }, {}, {}, { size += it }) } }
        onNodeWithText("-3.0 s").assertIsDisplayed()
        for (what in listOf("Other lyrics…", "Copy the lyrics", "Smaller lyrics", "Bigger lyrics")) {
            val b = onNodeWithContentDescription(what).assertIsDisplayed().getBoundsInRoot()
            assertTrue("$what fits (right ${b.right})", b.right <= 360.dp)
            assertTrue("$what isn't squeezed (width ${b.right - b.left})", b.right - b.left >= 20.dp)
        }
        onNodeWithContentDescription("Bigger lyrics").performClick()
        onNodeWithText("Earlier").performClick()
        assertEquals(0.1f, size, 0.001f)
        assertEquals(500L, shift)
    }

    @Test fun withoutSyncedLinesThereIsNoTiming() = runComposeUiTest {
        setContent { Box(Modifier.width(360.dp)) { LyricsToolRow(false, 0, false, false, {}, {}, {}, {}) } }
        onNodeWithText("Earlier").assertDoesNotExist()
        onNodeWithContentDescription("Copy the lyrics").assertDoesNotExist()
        onNodeWithContentDescription("Other lyrics…").assertIsDisplayed()
    }
}
