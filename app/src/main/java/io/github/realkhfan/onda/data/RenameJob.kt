package io.github.realkhfan.onda.data

import android.content.Context
import io.github.realkhfan.onda.core.FileNames
import io.github.realkhfan.onda.scan.MusicLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * "Rename files" in the background, like "Match new songs": it goes on when you leave the screen. Files on this phone are renamed
 * here; Proton Drive files are handed to Onda Server (0.1.5 and newer take them all at once and rename them by themselves, a few
 * seconds each, also when Onda is closed; older ones one by one from here).
 */
object RenameJob {
    /** [done] of [total] handled here; [onServer]: Drive files Onda Server still has to rename. */
    data class State(
        val running: Boolean = false, val done: Int = 0, val total: Int = 0, val onServer: Int = 0,
        val message: String? = null, val undo: List<FileNames.Rename> = emptyList(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** How long Onda waits for the server's queue (880 files at ~4 s are an hour). */
    internal var waitForServerMs = 4 * 3_600_000L
    internal var pollMs = 5_000L

    fun start(context: Context, changes: List<FileNames.Rename>, undoing: Boolean) {
        if (_state.value.running || changes.isEmpty()) return
        val app = context.applicationContext
        _state.value = State(running = true, total = changes.size)
        scope.launch {
            val (drive, files) = changes.partition { it.id.startsWith(Server.PREFIX) }
            val here = Renamer.apply(app, files)
            if (here.renamed > 0) MusicLibrary.rescanSoon(app)
            _state.update { it.copy(done = files.size) }
            val later = Server.canRenameLater()
            val sent = ArrayList<FileNames.Rename>()
            for (c in drive) {
                if (Server.rename(c.id, c.to, later)) sent += c
                _state.update { it.copy(done = it.done + 1, onServer = if (later) sent.size else 0) }
            }
            var problem: String? = null
            if (later && sent.isNotEmpty()) {
                var waited = 0L
                while (waited < waitForServerMs) {
                    delay(pollMs); waited += pollMs
                    val st = Server.status() ?: continue // out of reach for a moment: it carries on there
                    val before = _state.value.onServer
                    _state.update { it.copy(onServer = st.renaming) }
                    if (st.renaming == 0) break
                    // Stuck because Proton is signed out: the server keeps the rest and goes on once it's connected again.
                    if (st.problem != null && st.renaming == before) { problem = st.problem; break }
                }
            }
            if (drive.isNotEmpty()) Server.syncAndWait()
            val listed = Server.problem.value == null
            // Which Drive files have their new name, as the server's list shows them now.
            val inDrive = if (listed) Subsonic.renamed(Server.songs.value, Server.PREFIX, sent) else emptyList()
            val left = _state.value.onServer
            val renamed = here.renamed + inDrive.size
            // Those still queued there aren't failures.
            val failed = here.failed.size + drive.size - sent.size + if (listed && left == 0) sent.size - inDrive.size else 0
            _state.value = State(
                message = buildString {
                    append(if (undoing) "Put back $renamed old ${if (renamed == 1) "name" else "names"}." else "Renamed $renamed ${if (renamed == 1) "file" else "files"}.")
                    if (failed > 0) append(" $failed couldn't be renamed and kept their names.")
                    if (left > 0) append(" Onda Server still renames $left in your Drive" + (problem?.let { " once this is solved: $it" } ?: "."))
                    if (!listed) append(" Your server's list couldn't be read again to show the Drive renames: press Sync now.")
                },
                undo = if (undoing) emptyList() else here.undo + inDrive.map { FileNames.Rename(it.id, it.to, it.from) },
            )
        }
    }
}
