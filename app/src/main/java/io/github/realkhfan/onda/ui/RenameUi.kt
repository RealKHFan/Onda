package io.github.realkhfan.onda.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import io.github.realkhfan.onda.data.RenameJob
import io.github.realkhfan.onda.data.WriteJob
import io.github.realkhfan.onda.data.Renamer
import io.github.realkhfan.onda.data.Server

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
internal fun SpotifyDetailsScreen(plan: List<SpotifyImport.Details>, onBack: () -> Unit, onRename: () -> Unit, onWrite: () -> Unit = {}) {
    var selected by remember(plan) { mutableStateOf(plan.map { it.from.id }.toSet()) }
    var undo by remember { mutableStateOf<Map<String, Overrides.Meta?>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        BackTopBar("Details from Spotify", onBack)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Your songs found in your Spotify export, with the title, artist and album they have there. Onda shows them like any " +
                    "edit; the files stay as they are (⋮ → Restore original tags undoes one song).",
                color = TextDim, fontSize = 13.sp,
            )
            message?.let { Text(it, color = TextMain, fontSize = 13.sp) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                val u = undo
                if (u == null && plan.isNotEmpty()) Button(onClick = {
                    val chosen = plan.filter { it.from.id in selected }
                    undo = Overrides.editMany(chosen)
                    message = "Spotify's details are on ${songCount(chosen.size)}."
                }, enabled = selected.isNotEmpty()) { Text("Use for ${songCount(selected.size)}") }
                if (u != null) {
                    OutlinedButton(onClick = { Overrides.putBack(u); undo = null; message = "Put back the details from before." }) { Text("Undo") }
                    Button(onClick = onRename) { Text("Rename files") }
                    OutlinedButton(onClick = onWrite) { Text("Into files") }
                }
            }
            if (plan.isEmpty()) {
                Text("Nothing to change: your songs already have Spotify's details, or none of them is in this export.",
                    color = TextDim, modifier = Modifier.padding(vertical = 16.dp))
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
            items(plan, key = { it.from.id }) { d ->
                DetailsRow(d, d.from.id in selected, undo == null) { selected = if (it) selected + d.from.id else selected - d.from.id }
            }
        }
    }
}

/** One song in a list of changed details: what it was (struck through), what it becomes, ticked to take part. */
@Composable
private fun DetailsRow(d: SpotifyImport.Details, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!on) }.padding(8.dp, 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(on, onChange, enabled = enabled, colors = CheckboxDefaults.colors(checkedColor = Accent))
        Column(Modifier.weight(1f)) {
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
