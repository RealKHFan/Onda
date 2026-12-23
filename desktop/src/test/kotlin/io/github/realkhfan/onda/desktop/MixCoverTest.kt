package io.github.realkhfan.onda.desktop

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

/** Backlog 14: Daily 10 and Weekly 30 get the phone's cover (a 2×2 of the mix's covers with its name), not a plain colour. */
@OptIn(ExperimentalTestApi::class)
class MixCoverTest {
    @Test fun fourDifferentCoversMakeTheMosaic() {
        assertEquals(listOf("a", "b", "c", "d"), mixMosaic(listOf("a", null, "a", "b", "c", "d", "e")))
        assertEquals(emptyList<String>(), mixMosaic(listOf("a", "b", "c", null, "c"))) // three: the plain fade, like the phone
        assertEquals(emptyList<String>(), mixMosaic(emptyList()))
    }

    @Test fun theTileShowsTheMixsName() = runComposeUiTest {
        setContent { MixCover("Daily 10", listOf("/tmp/onda-none/1.jpg", "/tmp/onda-none/2.jpg", "/tmp/onda-none/3.jpg", "/tmp/onda-none/4.jpg"), 164) }
        onNodeWithText("Daily 10").assertExists()
        onNodeWithTag("mix-cover").assertWidthIsEqualTo(164.dp).assertHeightIsEqualTo(164.dp)
    }
}
