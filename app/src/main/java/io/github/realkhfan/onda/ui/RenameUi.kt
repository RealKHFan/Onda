package io.github.realkhfan.onda.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.realkhfan.onda.core.FileNames
import io.github.realkhfan.onda.core.SpotifyImport
import io.github.realkhfan.onda.data.Overrides
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.IdentifyJob
import io.github.realkhfan.onda.data.RenameJob
import io.github.realkhfan.onda.data.WriteJob
import io.github.realkhfan.onda.data.Renamer
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.SpotifyMatch

/**
 * "Rename files": shows every change (old -> new) before anything happens. Uses the tags as shown in Onda,
 * so accepted Deezer matches count. Only the names change; Undo puts them back.
 */
@Composable
internal fun RenameScreen(
    localTracks: List<Track>,
    folders: List<String>,
    onBack: () -> Unit,
    onReAddFolder: () -> Unit,
    /** Onda Server songs in your own Proton Drive, renamed there through the server. */
    driveTracks: List<Track> = emptyList(),
) {
    val ctx = LocalContext.current
    val job by RenameJob.state.collectAsState()
    val busy = job.running
    LaunchedEffect(Unit) { RenameJob.watch() }
    val readOnly = remember(folders) { folders.filterNot { Renamer.canWrite(ctx, it) } }
    val writable = remember(localTracks, readOnly) { localTracks.filter { t -> readOnly.none { t.id.startsWith(it) } } }
    val plan = remember(writable, driveTracks) { FileNames.plan(writable + driveTracks) }
    var selected by remember(plan) { mutableStateOf(plan.map { it.id }.toSet()) }

    fun run(changes: List<FileNames.Rename>, undoing: Boolean) = RenameJob.start(ctx, changes, undoing)

    Column(Modifier.fillMaxSize()) {
        BackTopBar("Rename files", onBack)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Names your files “Artist - Title” from their tags, including matches you accepted. Only the file " +
                    "names change: the music and its tags stay as they are. Your playlists and likes follow along.",
                color = TextDim, fontSize = 13.sp,
            )
            if (readOnly.isNotEmpty()) {
                Text(
                    "Onda may only read ${if (readOnly.size == 1) "one of your folders" else "${readOnly.size} of your folders"} " +
                        "(added before this version). Re-add it once with the same folder to allow renaming.",
                    color = ErrorRed, fontSize = 13.sp,
                )
                OutlinedButton(onClick = onReAddFolder) { Text("Re-add folder") }
            }
            if (busy) {
                Text(renameProgress(job), color = TextMain, fontSize = 13.sp)
                LinearProgressIndicator(
                    progress = { if (job.total == 0) 0f else (job.done - job.onServer).coerceAtLeast(0).toFloat() / job.total },
                    Modifier.fillMaxWidth(), color = Accent,
                )
            }
            job.message?.let { Text(it, color = TextMain, fontSize = 13.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (plan.isNotEmpty()) {
                    Button(onClick = { run(plan.filter { it.id in selected }, undoing = false) }, enabled = !busy && selected.isNotEmpty()) {
                        Text(if (busy) "Renaming…" else "Rename ${songCount(selected.size).replace("song", "file")}")
                    }
                }
                if (job.undo.isNotEmpty()) {
                    OutlinedButton(onClick = { run(job.undo, undoing = true) }, enabled = !busy) { Text("Undo") }
                }
            }
            if (plan.isEmpty() && !busy) {
                Text("All file names already match their tags.", color = TextDim, modifier = Modifier.padding(vertical = 16.dp))
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            items(plan, key = { it.id }) { r ->
                val on = r.id in selected
                Row(
                    Modifier.fillMaxWidth().clickable { selected = if (on) selected - r.id else selected + r.id }.padding(8.dp, 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(on, { selected = if (on) selected - r.id else selected + r.id }, colors = CheckboxDefaults.colors(checkedColor = Accent))
                    Column(Modifier.weight(1f)) {
                        if (r.id.startsWith(Server.PREFIX)) Text("Proton Drive", color = Accent, fontSize = 11.sp)
                        Text(r.from, color = TextDim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            textDecoration = TextDecoration.LineThrough)
                        Text(r.to, color = TextMain, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/**
 * "Use Spotify's details for your songs": each of your songs that's in your Spotify export, with Spotify's title, artist and
 * album. They become edits like any other (the files stay as they are), all at once; Undo puts back what was there.
 */
@Composable
internal fun SpotifyDetailsScreen(onBack: () -> Unit, onRename: () -> Unit, onWrite: () -> Unit, onExport: (String, String) -> Unit) {
    val st by SpotifyMatch.state.collectAsState()
    val m = st.result
    var selected by remember(m) { mutableStateOf(m?.details.orEmpty().map { it.from.id }.toSet()) }
    var picks by remember(m) { mutableStateOf<Map<String, SpotifyImport.Details>>(emptyMap()) }
    var undo by remember { mutableStateOf<Map<String, Overrides.Meta?>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val chosen = m?.details.orEmpty().filter { it.from.id in selected } + picks.values
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Details from Spotify", onBack)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Your songs found in your Spotify export (by title words, artist, length and album), with the title, artist, album and " +
                    "cover they have there. Onda shows them like any edit; the files stay as they are until you write them.",
                color = TextDim, fontSize = 13.sp,
            )
            if (st.running) {
                Text(if (st.total == 0) "Matching your songs…" else "Looking up lengths and covers on Deezer: ${st.done} of ${st.total}… " +
                    "You can leave this screen.", color = TextMain, fontSize = 13.sp)
                LinearProgressIndicator(progress = { if (st.total == 0) 0f else st.done.toFloat() / st.total }, Modifier.fillMaxWidth(), color = Accent)
            }
            m?.let {
                Text(listOfNotNull("${it.details.size} to change", "${it.same} already the same".takeIf { _ -> it.same > 0 },
                    "${it.unsure.size} to pick".takeIf { _ -> it.unsure.isNotEmpty() }, "${it.unmatched.size} not found".takeIf { _ -> it.unmatched.isNotEmpty() })
                    .joinToString(" · "), color = TextMain, fontSize = 13.sp)
            }
            message?.let { Text(it, color = TextMain, fontSize = 13.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val u = undo
                if (u == null && m != null && (m.details.isNotEmpty() || m.unsure.isNotEmpty())) Button(onClick = {
                    undo = Overrides.editMany(chosen)
                    message = "Spotify's details are on ${songCount(chosen.size)}."
                }, enabled = chosen.isNotEmpty()) { Text("Use for ${songCount(chosen.size)}") }
                if (u != null) {
                    OutlinedButton(onClick = { Overrides.putBack(u); undo = null; message = "Put back the details from before." }) { Text("Undo") }
                    Button(onClick = onRename) { Text("Rename files") }
                    OutlinedButton(onClick = onWrite) { Text("Into files") }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            if (m == null) return@LazyColumn
            items(m.details, key = { it.from.id }) { d ->
                DetailsRow(d, d.from.id in selected, undo == null) { selected = if (it) selected + d.from.id else selected - d.from.id }
            }
            if (m.unsure.isNotEmpty()) {
                item { SectionTitle("Pick the right one (${m.unsure.size})", "Each of these fits more than one Spotify song, or only loosely.") }
                items(m.unsure, key = { "u:" + it.from.id }) { u ->
                    UnsureRow(u, picks[u.from.id], undo == null) { d -> picks = if (d == null) picks - u.from.id else picks + (u.from.id to d) }
                }
            }
            if (m.unmatched.isNotEmpty()) {
                item {
                    SectionTitle("Not found in this export (${m.unmatched.size})", "No Spotify song fits these files.") {
                        onExport("Not found in Spotify.txt", m.unmatched.joinToString("\n") { it.fileName.ifEmpty { "${it.artist} - ${it.title}" } })
                    }
                }
                items(m.unmatched, key = { "n:" + it.id }) { t ->
                    Text(t.fileName.ifEmpty { "${t.artist} - ${t.title}" }, color = TextDim, fontSize = 13.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(16.dp, 4.dp))
                }
            }
            if (m.missing.isNotEmpty()) {
                item {
                    SectionTitle("In Spotify, not in your files (${m.missing.size})", "Songs of the export none of your files is.") {
                        onExport("Spotify songs you don't have.txt", m.missing.joinToString("\n") { "${it.artist} - ${it.title}" })
                    }
                }
                items(m.missing, key = { "m:" + it.artist + "|" + it.title + "|" + it.album }) { s ->
                    Text("${s.artist} - ${s.title}", color = TextDim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(16.dp, 4.dp))
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String, note: String, onExport: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(16.dp, 16.dp, 8.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = TextMain, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, fontSize = 15.sp)
            Text(note, color = TextDim, fontSize = 12.sp)
        }
        onExport?.let { TextButton(onClick = it) { Text("Export .txt", color = Accent) } }
    }
}

/** A file Onda isn't sure about: its details now, and Spotify's candidates to pick from (or none). */
@Composable
private fun UnsureRow(u: SpotifyImport.Unsure, picked: SpotifyImport.Details?, enabled: Boolean, onPick: (SpotifyImport.Details?) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp, 6.dp)) {
        Text(u.from.fileName.ifEmpty { "${u.from.artist} - ${u.from.title}" }, color = TextMain, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        (u.options.map { it as SpotifyImport.Details? } + null).forEach { d ->
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onPick(d) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = picked == d, onClick = { onPick(d) }, enabled = enabled, colors = RadioButtonDefaults.colors(selectedColor = Accent))
                if (d != null) Art(d.cover, 36.dp)
                Text(d?.let { "${it.artist} - ${it.title} · ${it.album}" } ?: "None of these", color = if (d == null) TextDim else TextMain,
                    fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** One song in a list of changed details: what it was (struck through), what it becomes (with its new cover), ticked to take part. */
@Composable
private fun DetailsRow(d: SpotifyImport.Details, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!on) }.padding(8.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(on, onChange, enabled = enabled, colors = CheckboxDefaults.colors(checkedColor = Accent))
        if (d.cover != null) Art(d.cover, 40.dp)
        Column(Modifier.weight(1f).padding(start = if (d.cover != null) 10.dp else 0.dp)) {
            if (d.from.id.startsWith(Server.PREFIX)) Text("Proton Drive", color = Accent, fontSize = 11.sp)
            Text("${d.from.artist} - ${d.from.title} · ${d.from.album}", color = TextDim, fontSize = 12.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textDecoration = TextDecoration.LineThrough)
            Text("${d.artist} - ${d.title} · ${d.album}", color = TextMain, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * "Write your edits into the files" on the phone: your Proton Drive songs, written by Onda Server (in the background, as new
 * revisions Drive keeps the old ones of). The phone's own files can't be changed by Onda; your PC writes yours (and its copy folder).
 */
@Composable
internal fun WriteTagsScreen(plan: List<SpotifyImport.Details>, canWrite: Boolean, onBack: () -> Unit) {
    val job by WriteJob.state.collectAsState()
    val busy = job.running
    LaunchedEffect(Unit) { WriteJob.watch() }
    var selected by remember(plan) { mutableStateOf(plan.map { it.from.id }.toSet()) }
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Write edits into files", onBack)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Your Proton Drive songs whose details you edited, written into their files by Onda Server so every app sees them (the audio " +
                    "stays as it is). Files on this phone can't be changed here; Onda on your PC writes your own files.",
                color = TextDim, fontSize = 13.sp,
            )
            if (!canWrite) Text("Update Onda Server to ${io.github.realkhfan.onda.data.Subsonic.WRITE_TAGS} or newer for this: in CasaOS, pull " +
                "ghcr.io/realkhfan/onda-server:latest and recreate the app.", color = ErrorRed, fontSize = 13.sp)
            if (busy) {
                Text(writeProgress(job), color = TextMain, fontSize = 13.sp)
                LinearProgressIndicator(
                    progress = { if (job.total == 0) 0f else (job.sent - job.onServer).coerceAtLeast(0).toFloat() / job.total },
                    Modifier.fillMaxWidth(), color = Accent,
                )
            }
            job.message?.let { Text(it, color = TextMain, fontSize = 13.sp) }
            if (canWrite && plan.isNotEmpty()) Button(onClick = { WriteJob.start(plan.filter { it.from.id in selected }) }, enabled = !busy && selected.isNotEmpty()) {
                Text(if (busy) "Writing…" else "Write into ${songCount(selected.size).replace("song", "file")}")
            }
            if (plan.isEmpty() && !busy) Text("Your Proton Drive files already say what Onda shows.", color = TextDim, modifier = Modifier.padding(vertical = 16.dp))
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            items(plan, key = { it.from.id }) { d ->
                DetailsRow(d, d.from.id in selected, canWrite && !busy) { selected = if (it) selected + d.from.id else selected - d.from.id }
            }
        }
    }
}

/**
 * "Identify songs by their sound": Onda Server listens to your Drive songs whose tags don't name them and asks AcoustID which
 * recording each one is. The answers are offered like Spotify's details: ticked, then used as your edits.
 */
@Composable
internal fun IdentifyScreen(candidates: List<Track>, found: List<SpotifyImport.Details>, notKnown: Int, can: Boolean, onBack: () -> Unit) {
    val job by IdentifyJob.state.collectAsState()
    LaunchedEffect(Unit) { IdentifyJob.watch() }
    var key by remember { mutableStateOf("") }
    var selected by remember(found) { mutableStateOf(found.map { it.from.id }.toSet()) }
    var undo by remember { mutableStateOf<Map<String, Overrides.Meta?>?>(null) }
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Identify by sound", onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Onda Server listens to your Proton Drive songs whose tags don't name them and asks AcoustID, a free music " +
                        "database, which recording each one is. Only a fingerprint of the sound and its length are sent: no names, no files.",
                        color = TextDim, fontSize = 13.sp)
                    if (!can) Text("Update Onda Server to ${io.github.realkhfan.onda.data.Subsonic.LISTS} or newer for this: in CasaOS, pull " +
                        "ghcr.io/realkhfan/onda-server:latest and recreate the app.", color = ErrorRed, fontSize = 13.sp)
                    if (can && candidates.isNotEmpty() && !job.running) {
                        androidx.compose.material3.OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("AcoustID key") },
                            supportingText = { Text("Only needed once: Onda Server keeps it. Get one free at acoustid.org (sign in, then “Register a new application”).") })
                        Button(onClick = { IdentifyJob.start(candidates.map { it.id }, key) }) { Text("Identify ${songCount(candidates.size)}") }
                    }
                    if (can && candidates.isEmpty() && found.isEmpty() && !job.running) Text("Every Drive song of yours has tags that name it, or was asked about already.",
                        color = TextDim, fontSize = 13.sp)
                    if (job.running) {
                        Text("Onda Server listens: ${job.left} of ${job.total} left (a few seconds each). It carries on when you leave or close Onda.",
                            color = TextMain, fontSize = 13.sp)
                        LinearProgressIndicator(progress = { if (job.total == 0) 0f else (job.total - job.left).toFloat() / job.total }, Modifier.fillMaxWidth(), color = Accent)
                    }
                    job.message?.let { Text(it, color = TextMain, fontSize = 13.sp) }
                    if (notKnown > 0) Text("$notKnown ${if (notKnown == 1) "song isn't" else "songs aren't"} known to AcoustID.", color = TextDim, fontSize = 13.sp)
                    if (found.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val u = undo
                        if (u == null) Button(onClick = { undo = Overrides.editMany(found.filter { it.from.id in selected }) }, enabled = selected.isNotEmpty()) {
                            Text("Use for ${songCount(selected.size)}")
                        } else OutlinedButton(onClick = { Overrides.putBack(u); undo = null }) { Text("Undo") }
                    }
                }
            }
            items(found, key = { it.from.id }) { d ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { DetailsRow(d, d.from.id in selected, undo == null) { selected = if (it) selected + d.from.id else selected - d.from.id } }
                    TextButton(onClick = { IdentifyJob.forget(listOf(d.from.id)) }, enabled = undo == null) { Text("Not right", color = TextDim) }
                }
            }
        }
    }
}

/** What "Write edits into your Drive files" is doing right now. */
internal fun writeProgress(s: WriteJob.State): String = when {
    s.sent < s.total -> "Handing ${s.sent} of ${s.total} to Onda Server… You can leave this screen: it carries on."
    s.onServer > 0 -> "Onda Server writes ${s.onServer} more ${if (s.onServer == 1) "file" else "files"} (each is downloaded and uploaded again, so " +
        "hundreds take hours). It carries on when you leave or close Onda."
    else -> "Finishing…"
}

/** What "Rename files" is doing right now, for the screen and Settings. */
internal fun renameProgress(s: RenameJob.State): String = when {
    s.done < s.total -> "Renaming ${s.done} of ${s.total}… You can leave this screen: it carries on."
    s.onServer > 0 -> "Onda Server renames ${s.onServer} more in your Drive (a few seconds each). It carries on when you leave or close Onda."
    else -> "Finishing…"
}
