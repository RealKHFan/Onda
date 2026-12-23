package io.github.realkhfan.onda.desktop

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors

/** Backlog 19 and 28: the shortcuts popup with drawn keys, opened by a button; Licenses in the same kind of popup. */
@OptIn(ExperimentalTestApi::class)
class ShortcutsTest {
    private val keys = mapOf(
        "Space" to Key.Spacebar, "→" to Key.DirectionRight, "←" to Key.DirectionLeft, "↑" to Key.DirectionUp, "↓" to Key.DirectionDown,
        "L" to Key.L, "K" to Key.K, "F" to Key.F, "," to Key.Comma, "Esc" to Key.Escape, "B" to Key.B, "+" to Key.Plus, "−" to Key.Minus,
        "0" to Key.Zero, "F1" to Key.F1, "/" to Key.Slash,
    )

    /** What the popup lists is what the keys do, and every key action is listed. */
    @Test fun theListMatchesTheKeys() {
        val acts = HashSet<Act>()
        for ((_, list) in Shortcuts.groups) for (s in list) for (way in s.ways) {
            if (Shortcuts.CLICK in way) continue
            val main = way.last { it !in setOf("Ctrl", "Alt", "Shift") }
            val key = keys[main] ?: error("No key for “$main” in “${s.what}”")
            val act = Shortcuts.action(key, ctrl = "Ctrl" in way, alt = "Alt" in way)
            assertTrue("${way.joinToString("+")} (${s.what}) does nothing", act != null)
            acts += act!!
        }
        assertEquals(Act.entries.toSet(), acts)
    }

    @Test fun theMouseSideButtonsAndAltArrowsGoBackAndForth() {
        assertEquals(Act.BACK, Shortcuts.action(Key.DirectionLeft, ctrl = false, alt = true))
        assertEquals(Act.FORWARD, Shortcuts.action(Key.DirectionRight, ctrl = false, alt = true))
        assertEquals(Act.SEEK_BACK, Shortcuts.action(Key.DirectionLeft, ctrl = false, alt = false))
        assertEquals(null, Shortcuts.action(Key.A, ctrl = false, alt = false))
    }

    @Test fun thePopupDrawsTheKeys() = runComposeUiTest {
        setContent { ShortcutsDialog {} }
        assertTrue(onAllNodesWithTag("keycap").fetchSemanticsNodes().size > 20)
        onAllNodesWithText("Ctrl").fetchSemanticsNodes().isNotEmpty().let(::assertTrue)
        onNodeWithText("Play / pause").assertExists()
        onNodeWithContentDescription("Space").assertExists()
    }

    private fun state() = AppState(CoroutineScope(Executors.newSingleThreadExecutor().asCoroutineDispatcher()))

    @Test fun settingsHasAButtonForTheShortcutsAndOneForLicenses() = runComposeUiTest {
        val s = state()
        setContent { OndaDesktop(s, null) }
        waitForIdle()
        s.navRequest = "settings"; waitForIdle()
        onNodeWithTag("settings-list").performScrollToNode(hasText("Keyboard shortcuts", substring = true))
        onNodeWithText("Keyboard shortcuts", substring = true).performClick(); waitForIdle()
        onNodeWithText("Play / pause").assertExists() // the popup
        onNodeWithText("Close").performClick(); waitForIdle()
        onNodeWithTag("settings-list").performScrollToNode(hasText("Open-source licenses"))
        onNodeWithText("Open-source licenses").performClick(); waitForIdle()
        onNodeWithText("Licenses").assertExists()
        assertTrue(onAllNodesWithText("GPL-3.0").fetchSemanticsNodes().isNotEmpty())
    }

    /** A library added to the PC app without its license here fails this. */
    @Test fun everyLibraryHasItsLicenseListed() {
        val gradle = File("build.gradle.kts").readText()
        val deps = Regex("""^\s*implementation\("([^:"]+):""", RegexOption.MULTILINE).findAll(gradle).map { it.groupValues[1] }.toList()
        assertTrue(deps.size >= 8)
        for (g in deps) assertTrue("$g has no license in Licenses", Licenses.all.any { l -> l.groups.any { g.startsWith(it) } })
    }
}
