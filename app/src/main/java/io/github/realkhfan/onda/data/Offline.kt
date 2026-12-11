package io.github.realkhfan.onda.data

import android.content.Context
import android.net.Uri
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Playlists kept on this phone, like Spotify's download switch: their Proton Drive songs are downloaded into Onda's own storage
 * (no other app sees them) and play from there, also without a connection. Songs added later follow; turned off, the files go.
 */
object Offline {
    /** Liked Songs' id among the playlists kept offline. */
    const val LIKED = "liked"

    private var dir: File? = null
    private val _lists = MutableStateFlow<Set<String>>(emptySet())
    /** Playlist ids (and [LIKED]) kept on this phone. */
    val lists: StateFlow<Set<String>> = _lists.asStateFlow()
    private val _files = MutableStateFlow<Map<String, File>>(emptyMap())
    /** Server song id (without "srv:") -> its file here. */
    val files: StateFlow<Map<String, File>> = _files.asStateFlow()

    fun load(context: Context) {
        val d = File(context.filesDir, "offline").apply { mkdirs() }
        dir = d
        d.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() } // a download that stopped midway
        _files.value = d.listFiles()?.filter { it.isFile }?.associateBy { it.name.substringBeforeLast('.') }.orEmpty()
        _lists.value = Prefs.offlineLists(context)
    }

    fun set(context: Context, id: String, on: Boolean) {
        _lists.value = if (on) _lists.value + id else _lists.value - id
        Prefs.setOfflineLists(context, _lists.value)
    }

    /** The file to play for a Drive song kept here, or null. */
    fun uriFor(serverId: String): String? = _files.value[serverId]?.let { Uri.fromFile(it).toString() }

    /** Where a download for [serverId] goes ([ext] as the server named it). */
    internal fun target(serverId: String, ext: String): File? = dir?.let { File(it, "$serverId.${ext.ifBlank { "audio" }}") }

    internal fun added(serverId: String, f: File) { _files.value = _files.value + (serverId to f) }

    /**
     * Keeps exactly [ids] (the Drive songs of the playlists kept here, "srv:" ids): files nothing wants any more go; of [wanted]
     * (those songs as the server lists them) the missing ones start downloading. Null, or why not (such as waiting for Wi-Fi).
     */
    fun sync(context: Context, ids: Set<String>, wanted: List<Track>, cfg: Subsonic.Config?, suffixOf: (String) -> String): String? {
        val keep = ids.map { it.removePrefix(Server.PREFIX) }.toSet()
        _files.value.filterKeys { it !in keep }.forEach { (id, f) -> f.delete(); _files.value = _files.value - id }
        if (cfg == null) return null
        val missing = wanted.filter { it.id.removePrefix(Server.PREFIX) !in _files.value }
        if (missing.isEmpty()) return null
        return Downloads.start(context, missing.map { t ->
            val id = t.id.removePrefix(Server.PREFIX)
            Downloads.Item(t.title, t.artist, Subsonic.downloadUrl(cfg, id), suffixOf(id).ifBlank { null }, offline = id)
        })
    }

    /** How much the songs kept here take. */
    fun bytes(): Long = _files.value.values.sumOf { it.length() }

    fun clear(context: Context) {
        _files.value.values.forEach { it.delete() }
        _files.value = emptyMap()
        _lists.value = emptySet()
        Prefs.setOfflineLists(context, emptySet())
    }
}
