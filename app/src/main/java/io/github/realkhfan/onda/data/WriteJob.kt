package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.SpotifyImport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * "Write edits into your Drive files" in the background, like "Rename files": Onda hands the list to Onda Server, which writes the
 * files one after another (each is downloaded, changed and uploaded as a new revision), also when Onda is closed.
 */
object WriteJob {
    /** [sent] of [total] handed to the server; [onServer]: files it still has to write; [finished]: the songs written (they leave the list). */
    data class State(val running: Boolean = false, val sent: Int = 0, val total: Int = 0, val onServer: Int = 0, val message: String? = null,
                     val finished: Set<String> = emptySet())

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Each file takes the server a download and an upload: hundreds can take hours. */
    internal var waitForServerMs = 12 * 3_600_000L
    internal var pollMs = 5_000L

    fun start(plan: List<SpotifyImport.Details>) {
        if (_state.value.running || plan.isEmpty()) return
        _state.value = State(running = true, total = plan.size)
        Overrides.rememberKeys(plan.map { it.from }) // the PC may still have these songs with their present tags
        scope.launch {
            val sent = ArrayList<SpotifyImport.Details>()
            val why = java.util.Collections.synchronizedList(ArrayList<String>())
            Server.loadProblems()
            val noted = Server.problems.value.maxOfOrNull { it.at } ?: 0L
            if (Server.canSendLists()) { // 0.1.7: a few lists (covers first) instead of a request per file
                val notTaken = Server.writeList(plan, { why += it }) { n -> _state.update { it.copy(sent = it.sent + n) } }
                sent += plan.filter { it.from.id !in notTaken }
                _state.update { it.copy(onServer = sent.size) }
            } else for (d in plan) {
                if (Server.writeTags(d.from.id, d.title, d.artist, d.album)) sent += d
                _state.update { it.copy(sent = it.sent + 1, onServer = sent.size) }
            }
            val ids = sent.map { it.from.id }
            val problem = if (sent.isEmpty()) null else wait { st -> _state.update { it.copy(finished = Subsonic.finished(ids, st.writingIds, Server.PREFIX)) } }
            Server.syncAndWait()
            if (Server.loadProblems()) why += Subsonic.writeReasons(Server.problems.value, noted)
            finish(Server.problem.value == null, plan.size, sent, problem, why)
        }
    }

    /** Shows writes Onda Server still works through (Onda was closed meanwhile, or they came from your PC) until they're done. */
    fun watch() {
        if (_state.value.running || !Server.canWriteTags()) return
        scope.launch {
            val n = Server.status()?.writing ?: 0
            if (n == 0 || _state.value.running) return@launch
            _state.value = State(running = true, sent = n, total = n, onServer = n)
            val problem = wait()
            Server.syncAndWait()
            val left = _state.value.onServer
            _state.value = State(message = if (left == 0) "Onda Server has written your edits into your Drive files." else stillWriting(left, problem))
        }
    }

    private suspend fun wait(onScan: (Subsonic.Scan) -> Unit = {}) =
        Server.waitForQueue(pollMs, waitForServerMs, { it.writing }, onScan) { n -> _state.update { it.copy(onServer = n) } }

    private fun finish(listed: Boolean, total: Int, sent: List<SpotifyImport.Details>, problem: String?, why: List<String>) {
        // What the server's list shows now: a file it couldn't write keeps its old details (and shows up again to try once more).
        val written = if (listed) Subsonic.written(Server.songs.value, Server.PREFIX, sent) else emptyList()
        val done = written.size
        val left = _state.value.onServer
        val failed = total - sent.size + if (listed && left == 0) sent.size - done else 0
        // Noted for Settings → Freeze or crash report: which ones, and why the server stopped.
        if (failed > 0) Watchdog.event("Writing your edits: $failed not written" +
            (if (listed && left == 0) ": " + sent.filterNot { it in written }.take(40).joinToString(", ") { "“${it.from.title}”" } else ""))
        // The server's own reasons (0.1.19 gives one for every way a write can go wrong), and what couldn't be sent to it.
        why.take(40).forEach { Watchdog.event("Writing your edits: $it") }
        problem?.let { Watchdog.event("Writing your edits: Onda Server stopped: $it") }
        if (failed > 0) ProblemLog.note("write", "Your edits couldn't be written into $failed ${if (failed == 1) "file" else "files"}",
            ((if (listed && left == 0) sent.filterNot { it in written }.map { "“${it.from.title}”" } else emptyList()) + why).joinToString("\n"))
        problem?.let { ProblemLog.note("write", "Writing your edits stopped on Onda Server: $it", "$left left") }
        _state.value = State(message = buildString {
            if (listed) append("Wrote your edits into $done ${if (done == 1) "file" else "files"}.")
            if (failed > 0) append(" $failed couldn't be written and kept their details; they show here again.")
            if (failed > 0 && why.isNotEmpty()) append(" ").append(why.take(3).joinToString(" "))
            if (left > 0) append(" ").append(stillWriting(left, problem))
            if (!listed) append(" Your server's list couldn't be read again to show what was written: press Sync now.")
        }.trim())
    }

    private fun stillWriting(left: Int, problem: String?) =
        "Onda Server still writes $left ${if (left == 1) "file" else "files"}" + (problem?.let { " once this is solved: $it" } ?: ", also when Onda is closed.")
}
