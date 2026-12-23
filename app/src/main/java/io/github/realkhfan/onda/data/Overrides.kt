package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.RemoteTrack
import io.github.realkhfan.onda.core.Source
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Metadata accepted from Deezer, shown instead of a file's own tags. Lives only in Onda's storage:
 * the audio files are never modified, and "Restore original tags" removes an override.
 */
object Overrides {

    /** [at]: when it was made (0: before Onda kept dates); the newer edit wins a sync. */
    data class Meta(val title: String, val artist: String, val album: String, val cover: String?, val deezerId: Long, val at: Long = 0)

    private val _meta = MutableStateFlow<Map<String, Meta>>(emptyMap())
    val meta: StateFlow<Map<String, Meta>> = _meta.asStateFlow()

    /** Track ids already looked at, so "Match new songs" skips them. */
    private val _reviewed = MutableStateFlow<Set<String>>(emptySet())
    val reviewed: StateFlow<Set<String>> = _reviewed.asStateFlow()

    /** artistKey -> Deezer picture URL; "" means looked up, none found. */
    private val _artistPics = MutableStateFlow<Map<String, String>>(emptyMap())
    val artistPics: StateFlow<Map<String, String>> = _artistPics.asStateFlow()

    /** Songs whose original tags you restored since the last sync (and when): only these lose their edit on the other device too. */
    private val _restored = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** The newest rename this device knows of per song ([LinkSync.nameKey]): its own and those taken over from the other device. */
    private val _names = MutableStateFlow<Map<String, LinkSync.Name>>(emptyMap())
    val names: StateFlow<Map<String, LinkSync.Name>> = _names.asStateFlow()

    /**
     * Other keys a song's edit travels by ([LinkSync.fileKey] from earlier tags): writing your edits into a file changes its
     * artist and title, so its key, while the other device's copy keeps the old tags until the new file reaches it.
     */
    private var _keys: Map<String, List<String>> = emptyMap()

    /** Counts pictures of yours that arrived here: what's shown takes one that came after its edit (it showed the file's meanwhile). */
    private val _coversHere = MutableStateFlow(0)
    val coversHere: StateFlow<Int> = _coversHere.asStateFlow()

    /**
     * Server copies of files you have here → your file ([io.github.realkhfan.onda.core.Match.copies]). They're one song to you: an edit of one
     * is an edit of both, and after a sync both have the newest. Set by the app when its library changes.
     */
    @Volatile var twins: Map<String, String> = emptyMap()

    /** A song and its other copies here. */
    private fun withTwins(id: String): Set<String> {
        val own = twins[id] ?: id
        return twins.entries.filter { it.value == own }.mapTo(hashSetOf(id, own)) { it.key }
    }

    private fun twinsIn(raw: List<Track>): Map<String, String> = raw.partition { it.id.startsWith("srv:") }.let { (server, rest) ->
        io.github.realkhfan.onda.core.Match.copies(rest.filterNot { it.id.startsWith("proton:") }, server)
    }

    private var file: File? = null

    /** [dir]: the app's own storage (the phone's files folder, the desktop's data folder). */
    fun load(dir: File) {
        file = File(dir, "overrides.json")
        coverDir = File(dir, "song-covers")
        read()
        tidyCovers()
    }

    fun apply(raw: List<Track>, meta: Map<String, Meta>): List<Track> =
        if (meta.isEmpty()) raw
        else raw.map { t ->
            meta[t.id]?.let { m ->
                t.copy(title = m.title, artist = m.artist, album = m.album, albumArtist = m.artist, artUri = coverUri(m.cover) ?: t.artUri)
            } ?: t
        }

    /**
     * Songs whose details you edited and whose file says something else ([raw]: as the files say), to write into the files. A cover
     * you gave a song (a link or your own picture) counts until the file holds it: [coverIn] says which cover a file holds (Onda
     * Server's list for Drive songs; for your files, what this device wrote).
     */
    fun toWrite(raw: List<Track>, meta: Map<String, Meta> = _meta.value, coverIn: (Track) -> String? = { _writtenCovers[it.id] }):
        List<io.github.realkhfan.onda.core.SpotifyImport.Details> = raw.mapNotNull { t ->
        val m = meta[t.id] ?: return@mapNotNull null
        val cover = m.cover?.takeIf { (it.startsWith(OWN_COVER) || it.startsWith("https://")) && it != coverIn(t) }
        if (cover == null && !(differs(m.title, t.title) || differs(m.artist, t.artist) || differs(m.album, t.album))) null
        else io.github.realkhfan.onda.core.SpotifyImport.Details(t, m.title, m.artist, m.album, cover)
    }

    /** Covers written into your own files on this device (song id -> the edit's cover), so they aren't offered again. */
    private var _writtenCovers: Map<String, String> = emptyMap()

    fun writtenCover(id: String): String? = _writtenCovers[id]

    fun coverWritten(id: String, cover: String) {
        _writtenCovers = _writtenCovers + (id to cover)
        write()
    }

    /** "Unknown album" in your edit is never written into a file, so it doesn't count as something to write. */
    private fun differs(edit: String, file: String) = !Subsonic.sameText(edit, file) && !Subsonic.placeholder(edit)

    /* ---------- your own pictures as covers ---------- */

    /** A picture of yours as a song's cover is kept as this plus its hash; it travels between your devices by that hash. */
    const val OWN_COVER = "onda-cover:"
    /** How a file is named for the image loader here: "file://" on the phone, a plain path on the PC. */
    var filePrefix = ""
    private var coverDir: File? = null

    /** What to show for an edit's cover: a link as it is, your own picture as its file here (null until it has arrived). */
    fun coverUri(cover: String?): String? = when {
        cover == null -> null
        !cover.startsWith(OWN_COVER) -> cover
        else -> coverFile(cover.removePrefix(OWN_COVER))?.let { filePrefix + it.path }
    }

    fun coverFile(hash: String): File? = coverDir?.takeIf { hash.matches(HASH) }?.let { File(it, hash) }?.takeIf { it.isFile }

    /** Keeps a picture (JPEG, PNG, WebP or GIF, up to 20 MB) as a cover; returns its name for the edit, or null if it isn't one. */
    fun saveOwnCover(bytes: ByteArray): String? {
        if (bytes.size > 20 * 1024 * 1024 || !isPicture(bytes)) return null
        val hash = LinkSync.hashOf(bytes)
        return if (putCover(hash, bytes)) OWN_COVER + hash else null
    }

    /** A cover from your other device, kept only if it's the picture that was asked for. */
    fun putCover(hash: String, bytes: ByteArray): Boolean {
        val dir = coverDir ?: return false
        if (!hash.matches(HASH) || LinkSync.hashOf(bytes) != hash || !isPicture(bytes)) return false
        dir.mkdirs()
        val f = File(dir, hash)
        if (!f.isFile && File(dir, "$hash.part").apply { writeBytes(bytes) }.renameTo(f)) _coversHere.value++
        return f.isFile
    }

    /** The hashes of your own pictures that edits use (this device's and the other's, once synced). */
    fun ownCovers(meta: Collection<String?> = _meta.value.values.map { it.cover }): Set<String> =
        meta.mapNotNull { it?.takeIf { c -> c.startsWith(OWN_COVER) }?.removePrefix(OWN_COVER) }.filter { it.matches(HASH) }.toSet()

    /** Pictures no edit uses any more go (an edit restored, or another cover picked). */
    fun tidyCovers() {
        val used = ownCovers()
        coverDir?.listFiles()?.filter { it.name !in used }?.forEach { it.delete() }
    }

    private val HASH = Regex("[0-9a-f]{16,128}")

    private fun isPicture(b: ByteArray): Boolean = b.size > 12 && (
        (b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) || // JPEG
            (b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte()) || // PNG
            (String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP") ||
            String(b, 0, 4, Charsets.ISO_8859_1) == "GIF8")

    fun replace(local: Track, r: RemoteTrack) = replaceMany(listOf(local to r))

    /** Matches taken for many songs with one save (one save per song froze the screen with hundreds of songs). */
    fun replaceMany(picks: List<Pair<Track, RemoteTrack>>) {
        if (picks.isEmpty()) return
        val at = now()
        // Only a Deezer id is kept: it makes the song's link; an Apple id there would point to another song.
        _meta.value = _meta.value + picks.flatMap { (local, r) ->
            val m = Meta(r.title, r.artist, r.album.ifBlank { local.album }, r.cover, if (r.source == Source.DEEZER) r.id else 0, at)
            withTwins(local.id).map { it to m }
        }
        val ids = picks.flatMap { withTwins(it.first.id) }
        _reviewed.value = _reviewed.value + ids
        _restored.value = _restored.value - ids.toSet()
        val pics = _artistPics.value.toMutableMap()
        for ((_, r) in picks) {
            val key = r.artist.lowercase()
            if (r.artistPicture != null && pics[key].isNullOrBlank()) pics[key] = r.artistPicture
        }
        if (pics != _artistPics.value) _artistPics.value = pics
        write()
    }

    /** Details typed in by hand; a cover ([cover], or one from an earlier match) and Deezer link stay. Blank fields keep what was shown. */
    fun edit(t: Track, title: String, artist: String, album: String, cover: String? = null) {
        val old = _meta.value[t.id]
        val m = Meta(title.trim().ifEmpty { t.title }, artist.trim().ifEmpty { t.artist },
            album.trim().ifEmpty { t.album }, cover ?: old?.cover, old?.deezerId ?: 0, now())
        val ids = withTwins(t.id)
        _meta.value = _meta.value + ids.associateWith { m }
        _reviewed.value = _reviewed.value + ids
        _restored.value = _restored.value - ids
        write()
    }

    /**
     * Many songs' title, artist and album at once (one save), e.g. from your Spotify export, with its cover where the song has no
     * cover of yours yet; Deezer links stay.
     * Returns each song's edit before, for [putBack] (null: it had none).
     */
    fun editMany(changes: List<io.github.realkhfan.onda.core.SpotifyImport.Details>): Map<String, Meta?> {
        if (changes.isEmpty()) return emptyMap()
        val ids = changes.flatMapTo(HashSet()) { withTwins(it.from.id) }
        val before = ids.associateWith { _meta.value[it] }
        val at = now()
        _meta.value = _meta.value + changes.flatMap { c ->
            val old = _meta.value[c.from.id]
            val m = Meta(c.title, c.artist, c.album, old?.cover ?: c.cover, old?.deezerId ?: 0, at) // a cover you chose stays
            withTwins(c.from.id).map { it to m }
        }
        _reviewed.value = _reviewed.value + ids
        _restored.value = _restored.value - ids
        write()
        return before
    }

    /** Undoes [editMany]: each song's edit as it was (dated now, so the other device takes it back too), or its own tags. */
    fun putBack(before: Map<String, Meta?>) {
        if (before.isEmpty()) return
        val at = now()
        _meta.value = _meta.value - before.filterValues { it == null }.keys + before.mapNotNull { (id, m) -> m?.let { id to it.copy(at = at) } }
        _restored.value = _restored.value + before.filterValues { it == null }.keys.associateWith { at }
        write()
    }

    fun keep(trackIds: Collection<String>) {
        if (trackIds.isEmpty()) return
        _reviewed.value = _reviewed.value + trackIds
        write()
    }

    /** After files are renamed (their ids change), accepted matches follow them. */
    fun migrateIds(map: Map<String, String>) {
        if (map.isEmpty()) return
        _meta.value = _meta.value.mapKeys { (k, _) -> map[k] ?: k }
        _reviewed.value = _reviewed.value.map { map[it] ?: it }.toSet()
        _restored.value = _restored.value.mapKeys { (k, _) -> map[k] ?: k }
        _writtenCovers = _writtenCovers.mapKeys { (k, _) -> map[k] ?: k }
        _keys = _keys.mapKeys { (k, _) -> map[k] ?: k }
        write()
    }

    /**
     * Edits whose song file moved (a new path is a new id) follow it by file name: only when exactly one song here has
     * that name and no edit of its own. Call after a full scan. Returns how many moved.
     */
    fun relink(raw: List<Track>): Int {
        val ids = raw.mapTo(HashSet()) { it.id }
        val lost = _meta.value.keys.filter { it !in ids }.mapNotNull { id -> fileNameOf(id)?.let { id to it.lowercase() } }
        if (lost.isEmpty()) return 0
        val free = raw.filter { it.id !in _meta.value && it.fileName.isNotBlank() }.groupBy { it.fileName.lowercase() }
        val moves = lost.mapNotNull { (id, name) -> free[name]?.singleOrNull()?.let { id to it.id } }
            .groupBy({ it.second }, { it.first }).filter { it.value.size == 1 }.map { (to, from) -> from.single() to to }.toMap()
        migrateIds(moves)
        return moves.size
    }

    /** The file name in a file or document id ("file:/…/Tides.mp3", "content://…/document/primary%3AMusic%2FTides.mp3"). */
    private fun fileNameOf(id: String): String? =
        if (!id.startsWith("file:") && !id.startsWith("content:")) null
        else runCatching { java.net.URI(id).path?.substringAfterLast('/')?.takeIf { '.' in it } }.getOrNull()

    fun restore(trackId: String) {
        val ids = withTwins(trackId)
        _meta.value = _meta.value - ids
        _restored.value = _restored.value + now().let { at -> ids.associateWith { at } }
        write()
    }

    private fun now() = System.currentTimeMillis()

    /**
     * The edits to sync: those agreed last time ([agreed]) and yours here, minus the songs you restored. A song merely
     * missing an edit here (not loaded yet, renamed, scanned again) keeps it; only "Restore original tags" removes it.
     */
    fun forSync(raw: List<Track>, agreed: Map<String, LinkSync.Edit>): Map<String, LinkSync.Edit> {
        learnKeys(raw, agreed)
        val restored = restoresForSync(raw).keys
        // An edit here older than the agreed one is one this device missed (its songs weren't loaded yet), not news.
        // Agreed edits under the old loose keys ("~") are left behind: each device sends its own under the exact key.
        return agreed.filterKeys { it !in restored && !it.startsWith("~") } + forSync(raw).filter { (k, e) -> agreed[k]?.let { it.at > e.at } != true }
    }

    /** Your restores of original tags, by song key, with when: a restore newer than an edit removes it on both devices. */
    fun restoresForSync(raw: List<Track>): Map<String, Long> =
        raw.flatMap { t -> _restored.value[t.id]?.let { at -> keysOf(t).map { it to at } }.orEmpty() }
            .groupBy({ it.first }, { it.second }).mapValues { (_, at) -> at.max() }

    /** After a sync took in your restores (those made up to [upTo]), they're news no more. */
    fun synced(upTo: Long = Long.MAX_VALUE) {
        val left = _restored.value.filterValues { it > upTo }
        if (left == _restored.value) return
        _restored.value = left
        write()
    }

    /** For library sync: your edits by each song's own tags (artist and title), so the other device finds the same song. */
    fun forSync(raw: List<Track>): Map<String, io.github.realkhfan.onda.core.LinkSync.Edit> {
        val byId = raw.associateBy { it.id }
        return _meta.value.flatMap { (id, m) ->
            val t = byId[id] ?: return@flatMap emptyList()
            val e = LinkSync.Edit(m.title, m.artist, m.album, m.cover, m.deezerId, m.at)
            keysOf(t).map { it to e }
        }
            // The same file twice (two folders): the newest edit of them, not whichever happens to come last.
            .groupBy({ it.first }, { it.second }).mapValues { (_, edits) -> edits.maxBy { it.at } }
    }

    /** The synced edits on the songs found here (an edit undone on the other side is undone here); returns those for songs not here. */
    fun fromSync(raw: List<Track>, edits: Map<String, io.github.realkhfan.onda.core.LinkSync.Edit>): Map<String, io.github.realkhfan.onda.core.LinkSync.Edit> {
        learnKeys(raw, edits)
        val exact = edits.filterKeys { !it.startsWith("~") } // old loose keys fit every version of a song: not used
        // Named differently here (renamed, not synced yet): the one edit for exactly this artist and title, if only one.
        val bySong = exact.entries.groupBy { LinkSync.songPart(it.key) }
        val known = raw.map { it.id }.toSet()
        val used = HashSet<String>()
        val next = _meta.value.filterKeys { it !in known }.toMutableMap() // songs this device can't see right now keep theirs
        for (t in raw) {
            val k = LinkSync.fileKey(t)
            // Under its key now or one it had before an edit was written into it: the newest of them.
            val mine = keysOf(t).mapNotNull { key -> exact[key]?.let { key to it } }
            val (key, e) = mine.maxByOrNull { it.second.at } ?: bySong[LinkSync.songPart(k)]?.singleOrNull()?.toPair() ?: continue
            used += key
            used += mine.map { it.first }
            next[t.id] = Meta(e.title, e.artist, e.album, e.cover, e.deezerId, e.at)
        }
        // A file and its server copies: the newest edit of them for all (the copy kept an older one, and lists and the phone showed that).
        for ((own, copies) in twinsIn(raw).entries.groupBy({ it.value }, { it.key })) {
            val all = copies + own
            all.mapNotNull { next[it] }.maxByOrNull { it.at }?.let { m -> all.forEach { next[it] = m } }
        }
        if (next != _meta.value) { _meta.value = next; _reviewed.value = _reviewed.value + next.keys; write() }
        return exact.filterKeys { it !in used }
    }

    private fun keysOf(t: Track): List<String> = (listOf(LinkSync.fileKey(t)) + _keys[t.id].orEmpty()).distinct()

    /**
     * Call before writing your edits into these files ([raw]: as they are now): their present keys stay theirs. Only songs with
     * a file name: Onda Server's songs have none (both devices read their tags from the server, so they agree once both have
     * the new list).
     */
    fun rememberKeys(raw: List<Track>) {
        val keys = HashMap(_keys)
        for (t in raw) if (t.fileName.isNotBlank()) addKey(keys, t.id, LinkSync.fileKey(t))
        if (keys != _keys) { _keys = keys; write() }
    }

    private fun addKey(keys: MutableMap<String, List<String>>, id: String, key: String) {
        val had = keys[id].orEmpty()
        if (key !in had) keys[id] = (had + key).takeLast(8)
    }

    /**
     * Keys a song here had before an edit was written into its file, found from [edits]: an edit under another key with the
     * same file name, whose artist and title this file now holds. For files written before Onda remembered their keys, and on
     * the device that didn't write them (its copy got the new tags from the other one). Runs at every sync, on the screen's
     * thread: one pass over each list through an index (0.38.2 compared every song with every edit of the same file name, and
     * Onda Server's songs all have none: millions of comparisons each sync, the app froze).
     */
    private fun learnKeys(raw: List<Track>, edits: Map<String, LinkSync.Edit>) {
        if (edits.isEmpty()) return
        // file name + the artist and title an edit sets -> its keys
        val index = HashMap<String, MutableList<String>>()
        for ((key, e) in edits) {
            val stem = LinkSync.stemPart(key)
            if (stem.isEmpty() || key.startsWith("~")) continue
            index.getOrPut(LinkSync.writtenKey(stem, e.artist, e.title)) { ArrayList(1) } += key
        }
        if (index.isEmpty()) return
        var keys: HashMap<String, List<String>>? = null
        for (t in raw) {
            if (t.fileName.isBlank()) continue
            val k = LinkSync.fileKey(t)
            val found = index[LinkSync.writtenKey(LinkSync.stemPart(k), t.artist, t.title)] ?: continue
            for (key in found) {
                if (key == k || LinkSync.songPart(key) == LinkSync.songPart(k) || key in _keys[t.id].orEmpty()) continue
                addKey(keys ?: HashMap(_keys).also { keys = it }, t.id, key)
            }
        }
        keys?.let { _keys = it; write() }
    }

    /** Files renamed here ([LinkSync.nameOf]): by you, or to match the other device (with its date), so each is done once. */
    fun knowNames(names: Map<String, LinkSync.Name>) {
        val newer = names.filter { (k, n) -> n.at > (_names.value[k]?.at ?: 0L) }
        if (newer.isEmpty()) return
        _names.value = _names.value + newer
        write()
    }

    fun setArtistPics(pics: Map<String, String>) {
        if (pics.isEmpty()) return
        _artistPics.value = _artistPics.value + pics
        write()
    }

    private fun read() {
        val f = file ?: return
        if (!f.exists()) return
        try {
            val root = JSONObject(f.readText())
            val m = root.optJSONObject("meta") ?: JSONObject()
            _meta.value = m.keys().asSequence().associateWith { id ->
                val o = m.getJSONObject(id)
                Meta(o.getString("title"), o.getString("artist"), o.optString("album"),
                    o.optString("cover").ifBlank { null }, o.optLong("dz"), o.optLong("at"))
            }
            val rv = root.optJSONArray("reviewed") ?: JSONArray()
            _reviewed.value = (0 until rv.length()).map { rv.getString(it) }.toSet()
            // Before 0.29.0 a list of ids without dates.
            _restored.value = root.optJSONObject("restored")?.let { o -> o.keys().asSequence().associateWith { o.optLong(it) } }
                ?: root.optJSONArray("restored")?.let { a -> (0 until a.length()).associate { a.getString(it) to 0L } }.orEmpty()
            _names.value = root.optJSONObject("names")?.let { o ->
                o.keys().asSequence().associateWith { k -> o.getJSONObject(k).let { LinkSync.Name(it.optString("n"), it.optString("al"), it.optLong("at")) } }
            }.orEmpty()
            val ap = root.optJSONObject("artistPics") ?: JSONObject()
            _artistPics.value = ap.keys().asSequence().associateWith { ap.getString(it) }
            _writtenCovers = root.optJSONObject("writtenCovers")?.let { o -> o.keys().asSequence().associateWith { o.getString(it) } }.orEmpty()
            // Keys without a file name (Onda Server's songs) could be another song's (0.38.2): dropped.
            _keys = root.optJSONObject("keys")?.let { o ->
                o.keys().asSequence().associateWith { id -> o.getJSONArray(id).let { a -> (0 until a.length()).map { a.getString(it) } } }
                    .mapValues { (_, k) -> k.filter { LinkSync.stemPart(it).isNotEmpty() } }.filterValues { it.isNotEmpty() }
            }.orEmpty()
        } catch (_: Throwable) {
            // Keep the unreadable file aside so the next save can't silently wipe the user's matches.
            runCatching { f.copyTo(File(f.path + ".bad"), overwrite = true) }
        }
    }

    private fun write() {
        val f = file ?: return
        try {
            val m = JSONObject()
            _meta.value.forEach { (id, v) ->
                m.put(id, JSONObject().put("title", v.title).put("artist", v.artist).put("album", v.album)
                    .put("cover", v.cover).put("dz", v.deezerId).put("at", v.at))
            }
            val ap = JSONObject()
            _artistPics.value.forEach { (k, v) -> ap.put(k, v) }
            val root = JSONObject()
                .put("meta", m)
                .put("reviewed", JSONArray(_reviewed.value.toList()))
                .put("restored", JSONObject(_restored.value as Map<*, *>))
                .put("names", JSONObject().apply { _names.value.forEach { (k, n) -> put(k, JSONObject().put("n", n.stem).put("al", n.album).put("at", n.at)) } })
                .put("artistPics", ap)
                .put("writtenCovers", JSONObject(_writtenCovers as Map<*, *>))
                .put("keys", JSONObject().apply { _keys.forEach { (id, k) -> put(id, JSONArray(k)) } })
            // Temp file + rename, so a crash mid-write never leaves a half-written file.
            val tmp = File(f.path + ".tmp")
            tmp.writeText(root.toString())
            tmp.renameTo(f)
        } catch (_: Throwable) {
        }
    }
}
