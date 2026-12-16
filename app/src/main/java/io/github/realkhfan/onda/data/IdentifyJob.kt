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
 * "Identify songs by their sound": Onda Server fingerprints your Drive songs (those whose tags don't name them, the ones not checked
 * yet, or all of them) and asks AcoustID which recording each is (a few seconds each, also when Onda is closed). The answers come
 * with the server's song list.
 */
object IdentifyJob {
    /** [left]: songs the server still has to tell; [message] when done or refused. */
    data class State(val running: Boolean = false, val total: Int = 0, val left: Int = 0, val message: String? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Onda Server keeps an AcoustID key; null: not known yet, or a server before 0.1.11 (which can't stop a round either). */
    private val _keyKept = MutableStateFlow<Boolean?>(null)
    val keyKept: StateFlow<Boolean?> = _keyKept.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal var pollMs = 5_000L
    /** How often the song list is read again while the server listens, so answers show as they come. */
    internal var refreshMs = 120_000L

    /** [key]: your AcoustID application key, kept by the server (blank: the one it has). */
    fun start(ids: List<String>, key: String) {
        if (_state.value.running || ids.isEmpty()) return
        _state.value = State(running = true, total = ids.size, left = ids.size)
        scope.launch {
            val refused = Server.identify(ids, key.trim().ifEmpty { null })
            if (refused != null) { _state.value = State(message = refused); return@launch }
            if (_keyKept.value != null) _keyKept.value = true // taken, so the server has one now
            follow()
        }
    }

    /** Ends the round on the server (0.1.11): songs not told yet stay as they are. */
    fun stop() {
        stopped = true
        scope.launch { Server.identify(emptyList(), null, stop = true) }
    }
    private var stopped = false

    /** Asks the server whether it keeps a key, and shows a round it's still working through (after Onda was closed, or started on your PC). */
    fun watch() {
        if (!Server.canSendLists()) return
        scope.launch {
            val st = Server.status() ?: return@launch
            _keyKept.value = st.acoustidKey
            val n = st.identifying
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
        var listed = System.currentTimeMillis()
        val problem = Server.waitForQueue(pollMs, 12 * 3_600_000L, { it.identifying }) { n ->
            _state.update { it.copy(left = n) }
            if (System.currentTimeMillis() - listed >= refreshMs) { listed = System.currentTimeMillis(); Server.sync() }
        }
        val st = Server.status()
        Server.syncAndWait()
        _state.value = State(message = Subsonic.identifyDone(_state.value.left, st?.identifyProblem ?: problem, st?.identifyFailed ?: 0, stopped))
        stopped = false
    }

}
