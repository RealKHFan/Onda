package io.github.realkhfan.onda.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * "Identify songs by their sound": Onda Server fingerprints your Drive songs whose tags don't name them and asks AcoustID which
 * recording each is (a few seconds each, also when Onda is closed). The answers come with the server's song list.
 */
object IdentifyJob {
    /** [left]: songs the server still has to tell; [message] when done or refused. */
    data class State(val running: Boolean = false, val total: Int = 0, val left: Int = 0, val message: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal var pollMs = 5_000L

    /** [key]: your AcoustID application key, kept by the server (blank: the one it has). */
    fun start(ids: List<String>, key: String) {
        if (_state.value.running || ids.isEmpty()) return
        _state.value = State(running = true, total = ids.size, left = ids.size)
        scope.launch {
            val refused = Server.identify(ids, key.trim().ifEmpty { null })
            if (refused != null) { _state.value = State(message = refused); return@launch }
            follow()
        }
    }

    /** Shows a round the server is still working through (after Onda was closed, or started on your PC). */
    fun watch() {
        if (_state.value.running || !Server.canSendLists()) return
        scope.launch {
            val n = Server.status()?.identifying ?: 0
            if (n == 0 || _state.value.running) return@launch
            _state.value = State(running = true, total = n, left = n)
            follow()
        }
    }

    /** Drops AcoustID's answers for [ids] ("Not right"), so they aren't offered again. */
    fun forget(ids: List<String>) {
        scope.launch { Server.identify(ids, null, forget = true); Server.syncAndWait() }
    }

    private suspend fun follow() {
        val problem = Server.waitForQueue(pollMs, 12 * 3_600_000L, { it.identifying }) { n -> _state.update { it.copy(left = n) } }
        val st = Server.status()
        Server.syncAndWait()
        val left = _state.value.left
        _state.value = State(message = listOfNotNull(
            "Onda Server still listens to $left ${if (left == 1) "song" else "songs"}.".takeIf { left > 0 },
            (st?.identifyProblem ?: problem)?.let { "Stopped: $it" },
            "${st?.identifyFailed} couldn't be fingerprinted or looked up.".takeIf { (st?.identifyFailed ?: 0) > 0 && st?.identifyProblem == null },
        ).joinToString(" ").ifEmpty { "Done: the songs AcoustID knows are listed below." })
    }
}
