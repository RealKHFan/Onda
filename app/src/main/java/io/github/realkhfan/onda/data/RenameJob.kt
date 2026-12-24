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
        /** The files renamed so far: they leave the list as they're done. */
        val finished: Set<String> = emptySet(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** How long Onda waits for the server's queue (880 files at ~4 s are an hour). */
    internal var waitForServerMs = 4 * 3_600_000L
    internal var pollMs = 5_000L

    /** Shows renames Onda Server still works through (Onda was closed meanwhile, or they came from your PC) until they're done. */
    fun watch() {
        if (_state.value.running || !Server.canRenameLater()) return
        scope.launch {
            val n = Server.status()?.renaming ?: 0
            if (n == 0 || _state.value.running) return@launch
            _state.value = State(running = true, done = n, total = n, onServer = n)
            val problem = Server.waitForQueue(pollMs, waitForServerMs, { it.renaming }) { left -> _state.update { it.copy(onServer = left) } }
            Server.syncAndWait()
            val left = _state.value.onServer
            _state.value = State(message = if (left == 0) "Onda Server has renamed your Drive files." else
                "Onda Server still renames $left in your Drive" + (problem?.let { " once this is solved: $it" } ?: "."))
        }
    }

    fun start(context: Context, changes: List<FileNames.Rename>, undoing: Boolean) {
        if (_state.value.running || changes.isEmpty()) return
        val app = context.applicationContext
        _state.value = State(running = true, total = changes.size)
        scope.launch {
            val (drive, files) = changes.partition { it.id.startsWith(Server.PREFIX) }
            val here = Renamer.apply(app, files)
            if (here.renamed > 0) MusicLibrary.rescanSoon(app)
            _state.update { it.copy(done = files.size, finished = files.filter { it.from !in here.failed }.mapTo(HashSet()) { it.id }) }
            val later = Server.canRenameLater()
            val sent = ArrayList<FileNames.Rename>()
            if (later && Server.canSendLists()) { // 0.1.7: a few lists instead of a request per file
                val notTaken = Server.renameList(drive) { n -> _state.update { it.copy(done = it.done + n) } }
                sent += drive.filter { it.id !in notTaken }
                _state.update { it.copy(onServer = sent.size) }
            } else for (c in drive) {
                if (Server.rename(c.id, c.to, later)) sent += c
                _state.update { it.copy(done = it.done + 1, onServer = if (later) sent.size else 0) }
            }
            val ids = sent.map { it.id }
            val problem = if (later && sent.isNotEmpty())
                Server.waitForQueue(pollMs, waitForServerMs, { it.renaming }, { st ->
                    _state.update { it.copy(finished = it.finished + Subsonic.finished(ids, st.renamingIds, Server.PREFIX)) }
                }) { n -> _state.update { it.copy(onServer = n) } } else null
            if (drive.isNotEmpty()) Server.syncAndWait()
            val listed = Server.problem.value == null
            // Which Drive files have their new name, as the server's list shows them now.
            val inDrive = if (listed) Subsonic.renamed(Server.songs.value, Server.PREFIX, sent) else emptyList()
            val left = _state.value.onServer
            val renamed = here.renamed + inDrive.size
            // Those still queued there aren't failures.
            val failed = here.failed.size + drive.size - sent.size + if (listed && left == 0) sent.size - inDrive.size else 0
            // Noted for Settings → Freeze or crash report: which ones, and why the server stopped.
            if (failed > 0) Watchdog.event("Renaming files: $failed not renamed: " + (here.failed +
                (if (listed && left == 0) sent.filterNot { it in inDrive }.map { it.from } else emptyList())).take(40).joinToString(", ") { "“$it”" })
            problem?.let { Watchdog.event("Renaming files: Onda Server stopped: $it") }
            if (failed > 0) ProblemLog.note("rename", "$failed ${if (failed == 1) "file" else "files"} couldn't be renamed", (here.failed +
                (if (listed && left == 0) sent.filterNot { it in inDrive }.map { it.from } else emptyList())).joinToString("\n"))
            problem?.let { ProblemLog.note("rename", "Renaming stopped on Onda Server: $it", "$left left") }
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
