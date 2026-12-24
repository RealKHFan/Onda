package io.github.realkhfan.onda.data

import android.content.Context
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/** The user's Navidrome / OpenSubsonic server: login, a cached list of every song, and full-length streams. */
object Server {
    /** Server songs' ids start with this, so they never collide with local files or catalog previews. */
    const val PREFIX = "srv:"
    private const val PAGE = 500

    private val _config = MutableStateFlow<Subsonic.Config?>(null)
    val config: StateFlow<Subsonic.Config?> = _config.asStateFlow()

    private val _songs = MutableStateFlow<List<Subsonic.Song>>(emptyList())
    val songs: StateFlow<List<Subsonic.Song>> = _songs.asStateFlow()

    /** The server's own playlists (read-only here). */
    private val _playlists = MutableStateFlow<List<Subsonic.Playlist>>(emptyList())
    val playlists: StateFlow<List<Subsonic.Playlist>> = _playlists.asStateFlow()
    private var playlistCache: File? = null

    /** Max streaming kbps; 0 = original file. */
    private val _kbps = MutableStateFlow(0)
    val kbps: StateFlow<Int> = _kbps.asStateFlow()

    /** The server is Onda Server: set up on its own page, and it streams original files (no quality choice). */
    private val _onda = MutableStateFlow(false)
    val onda: StateFlow<Boolean> = _onda.asStateFlow()
    private var ondaFile: File? = null // kept, so it's known before the first sync (and with the server out of reach)

    /** Onda Server's version ("" unknown: not asked yet, or another server); kept in the same mark file. */
    private val _version = MutableStateFlow("")
    val version: StateFlow<String> = _version.asStateFlow()

    private fun setOnda(on: Boolean, version: String = "") {
        _onda.value = on
        _version.value = if (on) version else ""
        ondaFile?.let { runCatching { if (on) it.writeText(version) else it.delete() } }
    }

    /** From what the server says when it's asked: is it Onda Server, and which version. */
    private fun setOnda(ping: org.json.JSONObject) = setOnda(Subsonic.isOnda(ping), Subsonic.serverVersion(ping))

    /** Onda Server can look through your Drive and rename its files when asked (0.1.3 or newer). */
    fun canScanAndRename(): Boolean = _onda.value && Subsonic.atLeast(_version.value, Subsonic.SCAN_AND_RENAME)
    /** Onda Server can write details into your Drive files (0.1.4 or newer). */
    fun canWriteTags(): Boolean = _onda.value && Subsonic.atLeast(_version.value, Subsonic.WRITE_TAGS)

    /** Onda Server's problems you can see (0.1.13): read with each sync, when its status shows a newer one, and on their page. */
    private val _problems = MutableStateFlow<List<Subsonic.Problem>>(emptyList())
    val problems: StateFlow<List<Subsonic.Problem>> = _problems.asStateFlow()
    /** When you last looked at the Server problems page (ms): newer ones get the badge. */
    private val _problemsSeen = MutableStateFlow(0L)
    val problemsSeen: StateFlow<Long> = _problemsSeen.asStateFlow()
    private var seenFile: File? = null

    fun canShowProblems(): Boolean = _onda.value && Subsonic.atLeast(_version.value, Subsonic.PROBLEMS)

    /** Reads the list again ([clear]: cleared first); false when the server can't be asked. */
    suspend fun loadProblems(clear: Boolean = false): Boolean {
        val cfg = _config.value ?: return false
        if (!canShowProblems()) return false
        return withContext(Dispatchers.IO) { runCatching { Subsonic.problems(cfg, clear) } }.onSuccess { _problems.value = it }.isSuccess
    }

    fun seeProblems(at: Long = System.currentTimeMillis()) {
        _problemsSeen.value = at
        ProblemLog.see(at)
        seenFile?.let { f -> runCatching { f.writeText(at.toString()) } }
    }

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    /** Last sync problem, shown in Settings; null when fine. */
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var cache: File? = null

    fun load(ctx: Context) {
        cache = File(ctx.filesDir, "server_songs.json")
        ondaFile = File(ctx.filesDir, "server_onda")
        _config.value = Prefs.server(ctx)
        _kbps.value = Prefs.streamKbps(ctx)
        _songs.value = if (_config.value != null) readCache() else emptyList()
        _onda.value = _config.value != null && ondaFile?.exists() == true
        _version.value = if (_onda.value) runCatching { ondaFile?.readText()?.trim() }.getOrNull().orEmpty() else ""
        seenFile = File(ctx.filesDir, "server_problems_seen")
        _problemsSeen.value = runCatching { seenFile?.readText()?.trim()?.toLong() }.getOrNull() ?: 0L
        playlistCache = File(ctx.filesDir, "server_playlists.json")
        _playlists.value = if (_config.value != null) readPlaylists() else emptyList()
    }

    /** Logs in with a fresh salt; on success keeps only the token and lists the library. Returns an error message, or null. */
    suspend fun connect(ctx: Context, url: String, user: String, password: String): String? {
        val salt = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val cfg = Subsonic.Config(Subsonic.normalizeUrl(url), user.trim(), salt, Subsonic.token(password, salt))
        return try {
            withContext(Dispatchers.IO) { setOnda(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "ping")))) }
            Prefs.saveServer(ctx, cfg)
            _config.value = cfg
            sync()
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Subsonic.ApiError) {
            when (e.code) {
                40 -> "Wrong username or password."
                41 -> "This server doesn't accept token login (LDAP or proxy login setups aren't supported yet)."
                else -> e.message
            }
        } catch (_: Exception) {
            "Can't reach ${cfg.url}. Check the address and port, that you're on your home Wi-Fi or WireGuard, " +
                "and Onda's Network permission."
        }
    }

    fun disconnect(ctx: Context) {
        Prefs.clearServer(ctx)
        forget()
    }

    /** The login (or streaming quality) came from your PC: list that server's songs, or forget them when it was removed. */
    fun reload(ctx: Context) {
        _kbps.value = Prefs.streamKbps(ctx)
        val cfg = Prefs.server(ctx)
        if (cfg == _config.value) return
        if (cfg == null) return forget()
        job?.cancel()
        _config.value = cfg
        sync()
    }

    private fun forget() {
        job?.cancel()
        _config.value = null
        setOnda(false)
        _songs.value = emptyList()
        _playlists.value = emptyList()
        _problem.value = null
        _problems.value = emptyList()
        cache?.delete()
        playlistCache?.delete()
    }

    fun setKbps(ctx: Context, kbps: Int) {
        Prefs.setStreamKbps(ctx, kbps)
        _kbps.value = kbps
    }

    /** Lists every song on the server, [PAGE] per request (Navidrome's empty-query search). */
    fun sync() {
        val cfg = _config.value ?: return
        if (job?.isActive == true) return
        job = scope.launch {
            _syncing.value = true
            _problem.value = null
            try {
                withContext(Dispatchers.IO) { setOnda(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "ping"), readTimeoutMs = 30_000))) }
                val all = LinkedHashMap<String, Subsonic.Song>()
                var offset = 0
                while (true) {
                    val page = withContext(Dispatchers.IO) {
                        val q = "query=%22%22&songCount=$PAGE&songOffset=$offset&artistCount=0&albumCount=0"
                        Subsonic.parseSongs(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "search3", q), readTimeoutMs = 30_000)))
                    }
                    // A server that ignores the offset would repeat page one forever; stop on repeats.
                    if (page.isEmpty() || page.all { it.id in all }) break
                    page.forEach { all[it.id] = it }
                    if (page.size < PAGE) break
                    offset += PAGE
                }
                _songs.value = all.values.toList()
                withContext(Dispatchers.IO) { writeCache(_songs.value) }
                // Playlists: one request for the list, one per playlist (capped so a huge server can't stall the sync).
                val lists = withContext(Dispatchers.IO) {
                    Subsonic.parsePlaylistList(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getPlaylists"), readTimeoutMs = 30_000)))
                        .take(200).map { (id, name) ->
                            Subsonic.Playlist(id, name, Subsonic.parsePlaylistSongs(
                                Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getPlaylist", "id=${Http.enc(id)}"), readTimeoutMs = 30_000)),
                            ))
                        }
                }
                _playlists.value = lists
                withContext(Dispatchers.IO) { writePlaylists(lists) }
                loadProblems()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _problem.value = "Couldn't sync: your server isn't reachable right now. Showing the last list."
                // Not answering at all is normal away from home; an answer that says no isn't.
                if (e is Subsonic.ApiError || e.message.orEmpty().startsWith("HTTP "))
                    ProblemLog.note("connection", "Your music server refused to give its song list: ${e.message}")
            } finally {
                _syncing.value = false
            }
        }
    }

    /** Reads the list again and waits for it (after a sync that was already running, which may have started too early). */
    suspend fun syncAndWait() {
        job?.join()
        sync()
        job?.join()
    }

    private val _scanning = MutableStateFlow(false)
    /** Onda Server is looking through your Drive folders because you asked ([scanNow]). */
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    /**
     * Onda Server looks through your Drive folders now (instead of at its next round), then this list is read again: new songs
     * show by name at once, their details as the server reads them.
     */
    fun scanNow() {
        val cfg = _config.value ?: return
        if (_scanning.value) return
        _scanning.value = true
        scope.launch {
            try {
                var st = withContext(Dispatchers.IO) { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "startScan"), readTimeoutMs = 30_000))) }
                var waited = 0
                while (st.scanning && waited < 900) {
                    kotlinx.coroutines.delay(2_000); waited += 2
                    st = withContext(Dispatchers.IO) { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getScanStatus"), readTimeoutMs = 30_000))) }
                }
                job?.join() // a sync already running listed the old songs
                sync()
                st.problem?.let { _problem.value = "Onda Server: $it" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Subsonic.ApiError) {
                // It answered, but said no: an older Onda Server doesn't know this yet (not "out of reach").
                _problem.value = Subsonic.refusal(e, _version.value, Subsonic.SCAN_AND_RENAME, "look through your Drive on request")
            } catch (_: Exception) {
                _problem.value = "Couldn't ask Onda Server to look through your Drive: it isn't reachable right now."
            } finally {
                _scanning.value = false
            }
        }
    }

    /**
     * Renames a song's file in your Drive through Onda Server; false when it couldn't (the song keeps its old name). [later]: only queued
     * (the server renames it in the background, see [status]).
     */
    suspend fun rename(id: String, name: String, later: Boolean = false): Boolean {
        val cfg = _config.value ?: return false
        return withContext(Dispatchers.IO) {
            runCatching { Subsonic.unwrap(Http.get(Subsonic.renameUrl(cfg, id.removePrefix(PREFIX), name, later), readTimeoutMs = if (later) 30_000 else 120_000)) }.isSuccess
        }
    }

    /** The lyrics a Drive song brings itself (an .lrc next to it, or in the file), when the server says it has some; else null. */
    suspend fun ownLyrics(id: String): Lrclib.Lyrics? {
        val cfg = _config.value ?: return null
        val sid = id.removePrefix(PREFIX)
        if (_songs.value.none { it.id == sid && it.lyrics }) return null
        return withContext(Dispatchers.IO) { runCatching { OwnLyrics.fromServer(Subsonic.unwrap(Http.get(Subsonic.lyricsUrl(cfg, sid), readTimeoutMs = 30_000))) }.getOrNull() }
    }

    /** Onda Server takes whole lists of renames and writes in one request, writes covers, tells songs by their sound (0.1.7). */
    fun canSendLists(): Boolean = _onda.value && Subsonic.atLeast(_version.value, Subsonic.LISTS)

    /** Hands [details] to Onda Server as lists (their covers first); the ids it didn't take. [onSent] counts what went. */
    suspend fun writeList(details: List<io.github.realkhfan.onda.core.SpotifyImport.Details>, why: (String) -> Unit = {}, onSent: (Int) -> Unit = {}): Set<String> {
        val cfg = _config.value ?: return details.map { it.from.id }.toSet()
        return withContext(Dispatchers.IO) {
            DriveLists.send(cfg, "ondaWriteTags", DriveLists.writeItems(cfg, details, PREFIX, why), why = why, onSent = onSent).map { PREFIX + it }.toSet()
        }
    }

    /** Hands [renames] to Onda Server as lists, renamed by it in the background; the ids it didn't take. */
    suspend fun renameList(renames: List<io.github.realkhfan.onda.core.FileNames.Rename>, onSent: (Int) -> Unit = {}): Set<String> {
        val cfg = _config.value ?: return renames.map { it.id }.toSet()
        return withContext(Dispatchers.IO) {
            DriveLists.send(cfg, "ondaRename", renames.map { org.json.JSONObject().put("id", it.id.removePrefix(PREFIX)).put("name", it.to) }, onSent = onSent)
                .map { PREFIX + it }.toSet()
        }
    }

    /** Asks Onda Server to tell [ids] by their sound with your AcoustID [key] (kept there); [forget] drops answers instead. */
    suspend fun identify(ids: List<String>, key: String?, forget: Boolean = false, stop: Boolean = false): String? {
        val cfg = _config.value ?: return "Not connected to Onda Server."
        return withContext(Dispatchers.IO) { DriveLists.identify(cfg, ids.map { it.removePrefix(PREFIX) }, key, forget, stop) }
    }

    /** Onda Server takes a list of renames at once and works through it by itself (0.1.5 or newer). */
    fun canRenameLater(): Boolean = _onda.value && Subsonic.atLeast(_version.value, Subsonic.RENAME_LATER)

    /**
     * Asks Onda Server every [pollMs] how many of a queue are left ([left]) until none are, telling [onLeft] each count; gives up after
     * [maxMs]. Returns the server's problem when the queue stood still for a minute with one (Proton signed out: it carries on once
     * connected again).
     */
    suspend fun waitForQueue(pollMs: Long, maxMs: Long, left: (Subsonic.Scan) -> Int, onScan: (Subsonic.Scan) -> Unit = {}, onLeft: (Int) -> Unit): String? {
        var waited = 0L
        var before = -1
        var still = 0L
        while (waited < maxMs) {
            kotlinx.coroutines.delay(pollMs); waited += pollMs
            val st = status() ?: continue // out of reach for a moment: it carries on there
            val n = left(st)
            onScan(st)
            onLeft(n)
            if (n == 0) return null
            still = if (st.problem != null && n == before) still + pollMs else 0
            if (still >= maxOf(60_000L, pollMs * 3)) return st.problem
            before = n
        }
        return null
    }

    /** What Onda Server is doing for you (looking through Drive, renames left); null when it can't be asked. */
    suspend fun status(): Subsonic.Scan? {
        val cfg = _config.value ?: return null
        val st = withContext(Dispatchers.IO) { runCatching { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getScanStatus"), readTimeoutMs = 30_000))) }.getOrNull() }
        if (st != null && st.problemAt > (_problems.value.firstOrNull()?.at ?: 0L)) loadProblems() // a new one came meanwhile
        return st
    }

    /** Onda Server writes these details into the song's file in your Drive, in the background; false if it said no or couldn't be reached. */
    suspend fun writeTags(id: String, title: String, artist: String, album: String): Boolean {
        val cfg = _config.value ?: return false
        return withContext(Dispatchers.IO) {
            runCatching { Subsonic.unwrap(Http.get(Subsonic.writeTagsUrl(cfg, id.removePrefix(PREFIX), title, artist, album), readTimeoutMs = 30_000)) }.isSuccess
        }
    }

    /**
     * Server songs as library tracks; stream and cover URLs carry the login token, so they're built in memory only. Songs of a
     * playlist kept offline play from their file here.
     */
    fun toTracks(songs: List<Subsonic.Song>, cfg: Subsonic.Config?, kbps: Int): List<Track> {
        if (cfg == null) return emptyList()
        return songs.map { s ->
            Track(
                id = PREFIX + s.id,
                uri = Offline.uriFor(s.id) ?: Subsonic.streamUrl(cfg, s.id, kbps, s.rev), // kept on the phone: plays from there, also offline
                title = s.title,
                artist = s.artist.ifBlank { "Unknown artist" },
                album = s.album.ifBlank { "Unknown album" },
                albumArtist = s.albumArtist.ifBlank { s.artist.ifBlank { "Unknown artist" } },
                trackNo = s.track,
                durationMs = s.durationSec * 1000L,
                folderName = "Music server",
                artUri = s.coverArt?.let { Subsonic.coverUrl(cfg, it) },
            )
        }
    }

    private fun readCache(): List<Subsonic.Song> = try {
        val arr = JSONArray(cache?.takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map { i -> Subsonic.songFrom(arr.getJSONObject(i)) }
    } catch (_: Exception) {
        emptyList() // only a cache: the next sync rebuilds it
    }

    private fun readPlaylists(): List<Subsonic.Playlist> = try {
        val arr = JSONArray(playlistCache?.takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val ids = o.getJSONArray("songs")
            Subsonic.Playlist(o.getString("id"), o.getString("name"), (0 until ids.length()).map { ids.getString(it) })
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun writePlaylists(lists: List<Subsonic.Playlist>) {
        val f = playlistCache ?: return
        val arr = JSONArray(lists.map { JSONObject().put("id", it.id).put("name", it.name).put("songs", JSONArray(it.songIds)) })
        File(f.path + ".tmp").apply { writeText(arr.toString()) }.renameTo(f)
    }

    private fun writeCache(songs: List<Subsonic.Song>) {
        val f = cache ?: return
        val arr = JSONArray()
        songs.forEach { s -> arr.put(Subsonic.songJson(s)) }
        val tmp = File(f.path + ".tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(f)
    }
}
