package io.github.realkhfan.onda.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.onda.data.Link
import io.github.realkhfan.onda.data.ProblemLog
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.Subsonic
import kotlinx.coroutines.launch

/**
 * What went wrong on this phone, the linked PC and Onda Server, newest first: failed downloads, writes and syncs, playback errors, freezes
 * and crashes. Opening the page marks them seen; Copy gives one (with its details) for a message or a bug report. [only]: "Server" when
 * opened from the server's settings.
 */
@Composable
internal fun ProblemsScreen(onBack: () -> Unit, onMessage: (String) -> Unit, only: String = "") {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val server by Server.problems.collectAsState()
    val devices by ProblemLog.problems.collectAsState()
    val linked by Link.pc.collectAsState()
    val hasServer = Server.canShowProblems()
    val all = remember(server, devices) { ProblemLog.all(server, devices) }
    var from by remember { mutableStateOf(only) }
    val filters = Subsonic.problemFilters(all)
    val list = if (filters.none { it.first == from }) all else all.filter { from.isEmpty() || Subsonic.problemFrom(it) == from }
    val seenBefore = remember { Server.problemsSeen.value } // new when you came: they stay marked while you're here
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var round by remember { mutableIntStateOf(0) }
    var clearing by remember { mutableStateOf(false) }
    LaunchedEffect(round) {
        loading = true
        if (linked != null) Link.syncLater() // the PC's come with a sync
        failed = hasServer && !Server.loadProblems()
        loading = false
    }
    LaunchedEffect(all, loading) { if (!loading) Server.seeProblems() }
    val now = remember(list, loading) { System.currentTimeMillis() }
    fun copy(text: String, what: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText(what, text))
        onMessage("$what copied")
    }
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Problems", onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Text("What went wrong on this phone" + (if (linked != null && hasServer) ", your PC and Onda Server" else if (linked != null) " and your PC"
                    else if (hasServer) " and Onda Server" else "") + " in the last 2 weeks", color = TextDim, fontSize = 13.sp,
                    modifier = Modifier.padding(16.dp, 0.dp, 16.dp, 4.dp))
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { round++ }, enabled = !loading) { Text("Refresh") }
                    if (list.isNotEmpty()) OutlinedButton(onClick = { copy(list.joinToString("\n\n---\n\n") { Subsonic.problemText(it) }, "Problems") }) { Text("Copy all") }
                    if (all.isNotEmpty()) TextButton(onClick = { clearing = true }) { Text("Clear", color = TextDim) }
                }
                if (filters.isNotEmpty()) Row(Modifier.padding(16.dp, 8.dp, 16.dp, 0.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    filters.forEach { (f, label) -> Chip(label, from == f) { from = f } }
                }
            }
            if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp), color = Accent, trackColor = CardBg) }
            if (failed && !loading) item { Text("Onda Server can't be reached right now. What it noted before is below.", color = TextDim, modifier = Modifier.padding(16.dp)) }
            if (list.isEmpty() && !loading) item {
                Text("No problems. What goes wrong shows here: a download, a write or a sync that failed, a song that couldn't play, a freeze or a crash.", color = TextDim, modifier = Modifier.padding(16.dp))
            }
            items(list, key = { "${it.from}|${it.at}|${it.where}|${it.what}" }) { p -> ProblemCard(p, p.at > seenBefore, now) { copy(Subsonic.problemText(p), "Problem") } }
        }
    }
    if (clearing) AlertDialog(onDismissRequest = { clearing = false }, containerColor = CardBg, title = { Text("Clear the problems?") },
        text = { Text("They're removed on this phone" + (if (linked != null) ", on your PC with the next sync" else "") +
            (if (hasServer) " and on Onda Server (all listeners' if you're its admin)" else "") + ".") },
        confirmButton = {
            TextButton(onClick = {
                clearing = false
                ProblemLog.clear()
                if (hasServer) scope.launch { if (!Server.loadProblems(clear = true)) onMessage("Onda Server can't be reached right now, so its own stay") }
            }) { Text("Clear", color = Accent) }
        },
        dismissButton = { TextButton(onClick = { clearing = false }) { Text("Cancel", color = TextDim) } })
}

@Composable
private fun ProblemCard(p: Subsonic.Problem, new: Boolean, now: Long, onCopy: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(16.dp, 6.dp).clip(RoundedCornerShape(10.dp)).background(CardBg).padding(14.dp, 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (new) Text("New", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(end = 8.dp).clip(RoundedCornerShape(6.dp)).background(ErrorRed).padding(horizontal = 6.dp, vertical = 1.dp))
                    Text(Subsonic.problemLine(p, now), color = TextDim, fontSize = 12.sp)
                }
                SelectionContainer { Text(p.what, color = TextMain, modifier = Modifier.padding(top = 4.dp)) }
            }
            IconButton(onClick = onCopy) { Icon(Icons.Rounded.ContentCopy, "Copy", tint = TextDim) }
        }
        if (p.detail.isNotBlank()) {
            TextButton(onClick = { open = !open }) { Text(if (open) "Hide details" else "Details", color = Accent) }
            if (open) SelectionContainer {
                Text(p.detail.trimEnd(), color = TextDim, fontSize = 11.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.horizontalScroll(rememberScrollState()))
            }
        }
    }
}
