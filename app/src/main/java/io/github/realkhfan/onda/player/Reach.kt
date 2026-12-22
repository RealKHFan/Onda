package io.github.realkhfan.onda.player

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Server
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What can play right now. Songs only on the PC (greyed placeholders) never; Drive songs only while Onda Server answers, or
 * when they're on the phone (kept offline, or whole in the playback cache). Away from home without a VPN every Drive song used
 * to be tried, waiting for a timeout each time.
 */
object Reach {
    private val _away = MutableStateFlow(false)
    /** Onda Server didn't answer at all; a check every minute (and a new network) says when it's back. */
    val away: StateFlow<Boolean> = _away.asStateFlow()

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** One message for the screen ("can't be reached: playing what's on this phone"), not one per song. */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    /** The whole song is in the playback cache (set by the playback service; nothing known before it starts). */
    @Volatile var whole: (String) -> Boolean = { false }

    const val AWAY_NOTE = "Onda Server can't be reached: playing what's on this phone"

    fun lost() {
        if (!_away.value) { _away.value = true; _notices.tryEmit(AWAY_NOTE) }
    }

    fun back() { _away.value = false }

    fun say(text: String) { _notices.tryEmit(text) }

    fun playable(t: Track): Boolean = playable(t.id, t.uri)

    fun playable(id: String, uri: String): Boolean {
        if (LinkSync.isMissing(id) || uri.isBlank()) return false
        if (!id.startsWith(Server.PREFIX) || !uri.startsWith("http")) return true
        return !_away.value || whole(uri)
    }

    fun <T> pick(items: List<T>, start: Int, ok: (T) -> Boolean): Pair<List<T>, Int>? = io.github.realkhfan.onda.core.Queues.pick(items, start, ok)

    /** The first index after [from] whose song can play, or -1. */
    fun nextPlayable(count: Int, from: Int, ok: (Int) -> Boolean): Int = ((from + 1) until count).firstOrNull(ok) ?: -1
}
