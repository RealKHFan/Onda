package io.github.realkhfan.onda.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** What a key press does in the window. */
enum class Act { PLAY, NEXT, PREVIOUS, SEEK_ON, SEEK_BACK, LOUDER, QUIETER, LIKE, SEARCH, SETTINGS, QUICK, SIDEBAR, KEYS, BACK, FORWARD, BIGGER, SMALLER, NORMAL }

/** One shortcut: the ways to press it (each a combination of keys) and what it does. */
internal data class Shortcut(val ways: List<List<String>>, val what: String)

internal object Shortcuts {
    /** The window's keys; [groups] lists the same ones (a test keeps them together). */
    fun action(k: Key, ctrl: Boolean, alt: Boolean): Act? = when {
        ctrl && (k == Key.Equals || k == Key.Plus || k == Key.NumPadAdd) -> Act.BIGGER
        ctrl && (k == Key.Minus || k == Key.NumPadSubtract) -> Act.SMALLER
        ctrl && (k == Key.Zero || k == Key.NumPad0) -> Act.NORMAL
        k == Key.Spacebar -> Act.PLAY
        alt && k == Key.DirectionLeft -> Act.BACK // like a browser
        alt && k == Key.DirectionRight -> Act.FORWARD
        ctrl && k == Key.DirectionRight -> Act.NEXT
        ctrl && k == Key.DirectionLeft -> Act.PREVIOUS
        k == Key.DirectionRight -> Act.SEEK_ON
        k == Key.DirectionLeft -> Act.SEEK_BACK
        k == Key.DirectionUp -> Act.LOUDER
        k == Key.DirectionDown -> Act.QUIETER
        ctrl && k == Key.L -> Act.LIKE
        ctrl && k == Key.F -> Act.SEARCH
        ctrl && k == Key.Comma -> Act.SETTINGS
        ctrl && k == Key.K -> Act.QUICK
        ctrl && k == Key.B -> Act.SIDEBAR
        k == Key.F1 || (ctrl && k == Key.Slash) -> Act.KEYS
        k == Key.Escape -> Act.BACK
        else -> null
    }

    private fun one(vararg keys: String) = listOf(keys.toList())

    val groups: List<Pair<String, List<Shortcut>>> = listOf(
        "Playing" to listOf(
            Shortcut(one("Space"), "Play / pause"),
            Shortcut(listOf(listOf("Ctrl", "→"), listOf("Ctrl", "←")), "Next / previous song"),
            Shortcut(listOf(listOf("→"), listOf("←")), "Forward / back 5 seconds"),
            Shortcut(listOf(listOf("↑"), listOf("↓")), "Volume up / down"),
            Shortcut(one("Ctrl", "L"), "Like the song playing"),
        ),
        "Getting around" to listOf(
            Shortcut(one("Ctrl", "K"), "Go to anything in your library"),
            Shortcut(one("Ctrl", "F"), "Search online"),
            Shortcut(one("Ctrl", ","), "Settings"),
            Shortcut(listOf(listOf("Alt", "←"), listOf("Alt", "→")), "Back / forward (the mouse's side buttons too)"),
            Shortcut(one("Esc"), "Back"),
        ),
        "Songs" to listOf(
            Shortcut(listOf(listOf("Ctrl", CLICK), listOf("Shift", CLICK)), "Select several songs"),
        ),
        "Window" to listOf(
            Shortcut(one("Ctrl", "B"), "Smaller / wider sidebar"),
            Shortcut(listOf(listOf("Ctrl", "+"), listOf("Ctrl", "−"), listOf("Ctrl", "0")), "Bigger / smaller / normal size"),
            Shortcut(listOf(listOf("F1"), listOf("Ctrl", "/")), "This list"),
        ),
    )

    /** A mouse click in a shortcut: written as a word, not drawn as a key. */
    const val CLICK = "click"
}

private val KeyTop = Color(0xFF2A2A34)
private val KeySkirt = Color(0xFF17171D)
private val KeyEdge = Color(0xFFCFCFD8)

/** A key drawn like a real one: a dark top on a deeper skirt, light outline and label; Ctrl, Shift, Esc and the like are wider. */
@Composable
internal fun Keycap(label: String) {
    val wide = label.length > 1 && label != Shortcuts.CLICK
    Box(Modifier.semantics { contentDescription = label }.testTag("keycap").height(32.dp).widthIn(min = if (wide) 54.dp else 32.dp)
        .background(KeySkirt, RoundedCornerShape(7.dp)).border(1.dp, KeyEdge, RoundedCornerShape(7.dp))
        .padding(start = 3.dp, end = 3.dp, top = 2.dp, bottom = 6.dp)) {
        Box(Modifier.matchParentSize().background(KeyTop, RoundedCornerShape(5.dp)).border(1.dp, KeyEdge.copy(alpha = 0.55f), RoundedCornerShape(5.dp)))
        Text(label, color = TextMain, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 6.dp))
    }
}

@Composable
private fun Combo(keys: List<String>) = Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
    keys.forEachIndexed { i, k ->
        if (i > 0) Text("+", color = TextDim, fontSize = 13.sp)
        if (k == Shortcuts.CLICK) Text("click", color = TextMain, fontSize = 13.sp) else Keycap(k)
    }
}

/** Every shortcut with its keys drawn, from Settings → Keyboard, F1 or Ctrl+/. */
@Composable
internal fun ShortcutsDialog(close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Keyboard shortcuts") },
        text = {
            LazyColumn(Modifier.width(560.dp).heightIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Shortcuts.groups.forEach { (group, list) ->
                    item { Text(group, color = TextMain, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)) }
                    list.forEach { s ->
                        item {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                FlowRow(Modifier.width(260.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    s.ways.forEachIndexed { i, way ->
                                        if (i > 0) Text("or", color = TextDim, fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterVertically))
                                        Combo(way)
                                    }
                                }
                                Text(s.what, color = TextDim, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(start = 12.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = Accent) } })
}

/** One part of Onda for Linux and its license; [groups] are the Gradle groups it covers (a test checks every library has one). */
internal data class License(val name: String, val license: String, val groups: List<String> = emptyList())

internal object Licenses {
    val all = listOf(
        License("Onda", "GPL-3.0"),
        License("Kotlin and kotlinx.coroutines", "Apache-2.0", listOf("org.jetbrains.kotlin", "org.jetbrains.kotlinx")),
        License("Compose Multiplatform, Material 3 and its icons, Skiko", "Apache-2.0", listOf("org.jetbrains.compose")),
        License("JSON-java", "Public domain", listOf("org.json")),
        License("gst1-java-core (playback through GStreamer)", "LGPL-3.0", listOf("org.freedesktop.gstreamer")),
        License("JNA, which gst1-java-core uses", "Apache-2.0 or LGPL-2.1"),
        License("GStreamer (from your system, not shipped with Onda)", "LGPL-2.1"),
        License("jaudiotagger (tags and covers in your files)", "LGPL-2.1", listOf("net.jthink")),
        License("dbus-java (media keys, the desktop's media controls)", "MIT", listOf("com.github.hypfvieh")),
        License("SLF4J", "MIT", listOf("org.slf4j")),
        License("Coil, OkHttp and Okio (pictures)", "Apache-2.0", listOf("io.coil-kt.coil3")),
        License("AI artist list: CennoxX/spotify-ai-blocker", "MIT"),
    )
}

/** The open-source licenses, in the same kind of popup as the keyboard shortcuts (Settings → About). */
@Composable
internal fun LicensesDialog(close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Licenses") },
        text = {
            Column(Modifier.width(560.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Licenses.all.forEach { l ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(l.name, color = TextMain, fontSize = 13.sp, modifier = Modifier.weight(1f))
                        Text(l.license, color = Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp))
                    }
                }
                Text("The full license texts come with each library.", color = TextDim, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Close", color = Accent) } })
}
