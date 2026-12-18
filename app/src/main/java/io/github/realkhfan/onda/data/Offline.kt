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
    private var revsFile: File? = null
    /** Server song id -> the file version kept here (unknown for copies from before 0.41.0: taken as current). */
    private val revs = HashMap<String, String>()
    private val _files = MutableStateFlow<Map<String, File>>(emptyMap())
    /** Server song id (without "srv:") -> its file here. */
    val files: StateFlow<Map<String, File>> = _files.asStateFlow()

    fun load(context: Context) {
        val d = File(context.filesDir, "offline").apply { mkdirs() }
        dir = d
        d.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() } // a download that stopped midway
        _files.value = d.listFiles()?.filter { it.isFile }?.associateBy { it.name.substringBeforeLast('.') }.orEmpty()
        _lists.value = Prefs.offlineLists(context)
        revsFile = File(context.filesDir, "offline-revs.json")
        synchronized(revs) {
            revs.clear()
            runCatching { org.json.JSONObject(revsFile!!.readText()).let { o -> o.keys().forEach { k -> revs[k] = o.getString(k) } } }
        }
    }

    fun set(context: Context, id: String, on: Boolean) {
        _lists.value = if (on) _lists.value + id else _lists.value - id
        Prefs.setOfflineLists(context, _lists.value)
    }

    /** The file to play for a Drive song kept here, or null. */
    fun uriFor(serverId: String): String? = _files.value[serverId]?.let { Uri.fromFile(it).toString() }

    /** Where a download for [serverId] goes ([ext] as the server named it). */
    internal fun target(serverId: String, ext: String): File? = dir?.let { File(it, "$serverId.${ext.ifBlank { "audio" }}") }

    internal fun added(serverId: String, f: File, rev: String? = null) {
        rev?.let { remember(mapOf(serverId to it)) }
        _files.value = _files.value + (serverId to f)
    }

    private fun remember(more: Map<String, String>) = synchronized(revs) {
        revs += more
        revsFile?.let { f -> runCatching { File(f.path + ".tmp").apply { writeText(org.json.JSONObject(revs as Map<*, *>).toString()) }.renameTo(f) } }
    }

    /**
     * Keeps exactly [ids] (the Drive songs of the playlists kept here, "srv:" ids): files nothing wants any more go; of [wanted]
     * (those songs as the server lists them) the missing ones start downloading. Null, or why not (such as waiting for Wi-Fi).
     */
    fun sync(context: Context, ids: Set<String>, wanted: List<Track>, cfg: Subsonic.Config?, revOf: (String) -> String? = { null }, suffixOf: (String) -> String): String? {
        val keep = ids.map { it.removePrefix(Server.PREFIX) }.toSet()
        _files.value.filterKeys { it !in keep }.forEach { (id, f) -> f.delete(); _files.value = _files.value - id }
        if (cfg == null) return null
        // A copy from before versions were kept is taken as the current one (no download again just for that).
        remember(_files.value.keys.filter { synchronized(revs) { it !in revs } }.mapNotNull { id -> revOf(id)?.let { id to it } }.toMap())
        // Missing here, or the file was written since (new details, a cover): downloaded (again), the old copy plays meanwhile.
        val missing = wanted.filter { t -> t.id.removePrefix(Server.PREFIX).let { id -> id !in _files.value || stale(id, revOf(id)) } }
        if (missing.isEmpty()) return null
        return Downloads.start(context, missing.map { t ->
            val id = t.id.removePrefix(Server.PREFIX)
            Downloads.Item(t.title, t.artist, Subsonic.downloadUrl(cfg, id, revOf(id)), suffixOf(id).ifBlank { null }, offline = id)
        })
    }

    /** The copy here is of another version of the file than the server has now. */
    internal fun stale(serverId: String, rev: String?): Boolean = rev != null && synchronized(revs) { revs[serverId]?.let { it != rev } ?: false }

    /** How much the songs kept here take. */
    fun bytes(): Long = _files.value.values.sumOf { it.length() }

    fun clear(context: Context) {
        _files.value.values.forEach { it.delete() }
        _files.value = emptyMap()
        synchronized(revs) { revs.clear() }
        revsFile?.delete()
        _lists.value = emptySet()
        Prefs.setOfflineLists(context, emptySet())
    }
}
