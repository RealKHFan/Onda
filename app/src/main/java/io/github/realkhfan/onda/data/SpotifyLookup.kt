package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.Match
import io.github.realkhfan.onda.core.MetaMatch
import io.github.realkhfan.onda.core.SpotifyImport
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What Spotify's own export lacks: each song's length (to tell songs apart when a file has no artist) and its album's cover, from
 * Deezer: by ISRC when Exportify gave one, else by artist and title. Remembered in a file, so a second import asks nothing again.
 * Nothing goes to Spotify.
 */
object SpotifyLookup {
    data class Found(val durationMs: Long, val cover: String)

    /** Deezer allows 50 requests in 5 s; Onda stays under that. */
    internal var pauseMs = 110L

    /** [songs] with length and cover filled in where they were missing; [onProgress] (done, total) after each lookup. */
    suspend fun fill(songs: List<SpotifyImport.Song>, cache: File?, onProgress: (Int, Int) -> Unit = { _, _ -> },
                     find: suspend (SpotifyImport.Song) -> Found? = ::lookUp): List<SpotifyImport.Song> {
        val known = read(cache)
        val todo = songs.filter { (it.durationMs == 0L || it.cover.isEmpty()) && key(it) !in known }.distinctBy(::key)
        todo.forEachIndexed { i, s ->
            known[key(s)] = runCatching { find(s) }.getOrNull() ?: Found(0, "") // not found: not asked again
            onProgress(i + 1, todo.size)
            if (i % 25 == 24) write(cache, known)
            if (pauseMs > 0) delay(pauseMs)
        }
        if (todo.isNotEmpty()) write(cache, known)
        return songs.map { s ->
            known[key(s)]?.let { f -> s.copy(durationMs = s.durationMs.takeIf { it > 0 } ?: f.durationMs, cover = s.cover.ifEmpty { f.cover }) } ?: s
        }
    }

    private fun key(s: SpotifyImport.Song) = s.isrc.ifEmpty { "${s.artist}|${s.title}|${s.album}".lowercase() }

    /** Deezer's copy of the song: the very recording by ISRC, else the same title (same version) by the same artist, its album preferred. */
    suspend fun lookUp(s: SpotifyImport.Song): Found? {
        val hit = Deezer.byIsrc(s.isrc) ?: run {
            fun quote(x: String) = "\"" + x.replace("\"", "") + "\""
            val artist = s.artist.substringBefore(", ")
            val results = Deezer.search("artist:${quote(artist)} track:${quote(s.title.substringBefore(" - "))}", 15)
            results.filter { MetaMatch.sameVersion(it.title, s.title) && Match.same(s.title.substringBefore(" - "), artist, it.title, it.artist) }
                .let { fits -> fits.firstOrNull { Match.norm(it.album) == Match.norm(s.album) } ?: fits.firstOrNull() }
        } ?: return null
        return Found(hit.durationSec * 1000L, hit.cover.orEmpty())
    }

    private fun read(f: File?): MutableMap<String, Found> = runCatching {
        val o = JSONObject(f!!.readText())
        o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { Found(it.optLong(0), it.optString(1)) } }.toMutableMap()
    }.getOrDefault(HashMap())

    private fun write(f: File?, known: Map<String, Found>) {
        f ?: return
        runCatching {
            val o = JSONObject()
            known.forEach { (k, v) -> o.put(k, JSONArray().put(v.durationMs).put(v.cover)) }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        }
    }
}

/**
 * "Use Spotify's details for your songs" as a job both apps show: match, look up lengths and covers for the songs that fit (that
 * can take a minute or two the first time), then match again with them.
 */
object SpotifyMatch {
    data class State(val running: Boolean = false, val done: Int = 0, val total: Int = 0, val result: SpotifyImport.Matching? = null)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val jobs = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)

    fun start(songs: List<SpotifyImport.Song>, tracks: List<Track>, cache: File?, scope: CoroutineScope = jobs,
              find: suspend (SpotifyImport.Song) -> SpotifyLookup.Found? = SpotifyLookup::lookUp) {
        if (_state.value.running) return
        _state.value = State(running = true)
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.Default) {
                    val first = SpotifyImport.match(songs, tracks)
                    val filled = SpotifyLookup.fill(first.fitting, cache, { d, t -> _state.value = State(true, d, t) }, find)
                        .associateBy { Triple(it.title, it.artist, it.album) }
                    SpotifyImport.match(songs.map { filled[Triple(it.title, it.artist, it.album)] ?: it }, tracks)
                }
            }.getOrNull()
            _state.value = State(result = result)
        }
    }

    fun clear() { if (!_state.value.running) _state.value = State() }

    /** For screenshots and UI tests: a finished match as if it had just run. */
    internal fun show(result: SpotifyImport.Matching) { _state.value = State(result = result) }
}
