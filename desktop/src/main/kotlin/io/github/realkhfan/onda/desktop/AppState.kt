package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.core.Grouping
import io.github.realkhfan.onda.core.HeartTo
import io.github.realkhfan.onda.core.FileNames
import io.github.realkhfan.onda.core.LinkSync

import io.github.realkhfan.onda.core.SpotifyImport
import io.github.realkhfan.onda.core.RemoteArtist
import io.github.realkhfan.onda.core.RemoteAlbum
import io.github.realkhfan.onda.core.NewReleases
import io.github.realkhfan.onda.core.Discovery
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.realkhfan.onda.core.Match
import io.github.realkhfan.onda.core.RemoteTrack
import io.github.realkhfan.onda.core.Source
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Deezer
import io.github.realkhfan.onda.data.FreeCatalogs
import io.github.realkhfan.onda.data.FullCopies
import io.github.realkhfan.onda.data.Http
import io.github.realkhfan.onda.data.ListenBrainz
import io.github.realkhfan.onda.data.Lrclib
import io.github.realkhfan.onda.data.DriveLists
import io.github.realkhfan.onda.data.Overrides
import io.github.realkhfan.onda.data.ProblemLog
import io.github.realkhfan.onda.data.Subsonic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/** Everything the window shows: settings, your files, your server, your collection. */
class AppState(private val scope: CoroutineScope) {
    var settings by mutableStateOf(Store.settings()); private set
    private var localCache by mutableStateOf(Store.localCache())
    private var firstSeen by mutableStateOf(Store.firstSeen())
    /** When each file was added (its modification time, or earlier where your phone saw it first), for "Recently added". */
    val addedAt by derivedStateOf {
        // Your files: when they came; Drive songs: when the server first had them (it says since Onda Server 0.1.18).
        serverSongs.filter { it.created > 0 }.associate { Navidrome.PREFIX + it.id to it.created } +
            localCache.values.associate { (mtime, t) -> t.id to minOf(mtime, firstSeen[t.id] ?: mtime) }
    }
    var local by mutableStateOf(localCache.values.map { it.second }); internal set
    var serverSongs by mutableStateOf(if (settings.server != null) Store.serverSongs() else emptyList()); internal set
    var serverPlaylists by mutableStateOf(if (settings.server != null) Store.serverPlaylists() else emptyList()); private set
    var collection by mutableStateOf(Store.collection()); private set
    var scanning by mutableStateOf(false); private set
    var syncing by mutableStateOf(false); private set
    var serverNote by mutableStateOf<String?>(null)
    /** The server is Onda Server (your Proton Drive music): set up on its own page, streams original files. Kept, so it's known before the first sync. */
    private val ondaMark = java.io.File(Store.data, "server-onda")
    var serverIsOnda by mutableStateOf(settings.server != null && ondaMark.isFile); internal set
    /** Onda Server's version ("" unknown: not asked yet, or another server), kept in the same mark file. */
    var serverVersion by mutableStateOf(if (serverIsOnda) runCatching { ondaMark.readText().trim() }.getOrDefault("") else ""); private set
    private fun markOnda(on: Boolean, version: String = "") {
        serverIsOnda = on
        serverVersion = if (on) version else ""
        runCatching { if (on) { Store.data.mkdirs(); ondaMark.writeText(version) } else ondaMark.delete() }
    }
    /** Onda Server can look through your Drive and rename its files when asked (0.1.3 or newer). */
    val canScanAndRename get() = serverIsOnda && Subsonic.atLeast(serverVersion, Subsonic.SCAN_AND_RENAME)
    /** Onda Server can write details into your Drive files (0.1.4 or newer). */
    val canWriteTags get() = serverIsOnda && Subsonic.atLeast(serverVersion, Subsonic.WRITE_TAGS)
    /** Onda Server takes a whole list of renames at once and works through it by itself (0.1.5 or newer). */
    val canRenameLater get() = serverIsOnda && Subsonic.atLeast(serverVersion, Subsonic.RENAME_LATER)
    /** Whole lists in one request, covers into files, telling songs by their sound (0.1.7). */
    val canSendLists get() = serverIsOnda && Subsonic.atLeast(serverVersion, Subsonic.LISTS)
    /** Onda Server keeps what went wrong there, for the Server problems page (0.1.13). */
    val canShowProblems get() = serverIsOnda && Subsonic.atLeast(serverVersion, Subsonic.PROBLEMS)
    /** Its problems you can see, newest first: read with each sync, when its status shows a newer one, and on their page. */
    var serverProblems by mutableStateOf<List<Subsonic.Problem>>(emptyList()); private set
    private val problemsSeenFile = java.io.File(Store.data, "server-problems-seen")
    /** When you last looked at the Server problems page (ms): newer ones get the badge. */
    var problemsSeen by mutableStateOf(runCatching { problemsSeenFile.readText().trim().toLong() }.getOrDefault(0L)); private set

    private val notSameFile = java.io.File(Store.data, "not-duplicates.json")
    /** Possible duplicates you said aren't the same ([io.github.realkhfan.onda.core.Smart.groupKey]s), on this PC. */
    var notSame by mutableStateOf(runCatching { org.json.JSONArray(notSameFile.readText()).let { a -> (0 until a.length()).map(a::getString).toSet() } }
        .getOrDefault(emptySet())); private set

    fun setNotSame(key: String, notSameNow: Boolean) {
        notSame = if (notSameNow) notSame + key else notSame - key
        runCatching { Store.data.mkdirs(); notSameFile.writeText(org.json.JSONArray(notSame.toList()).toString()) }
    }

    /** Reads the list again ([clear]: cleared first); false when the server can't be asked. */
    suspend fun loadProblems(clear: Boolean = false): Boolean {
        val cfg = settings.server ?: return false
        if (!canShowProblems) return false
        return withContext(Dispatchers.IO) { runCatching { Subsonic.problems(cfg, clear) } }.onSuccess { serverProblems = it }.isSuccess
    }

    /** This PC's and your phone's problems, with the server's: the Problems page. */
    var deviceProblems by mutableStateOf(ProblemLog.problems.value); private set
    init { scope.launch { ProblemLog.problems.collect { deviceProblems = it } } }
    val problems: List<Subsonic.Problem> get() = ProblemLog.all(serverProblems, deviceProblems)
    val newProblems: Int get() = problems.count { it.at > problemsSeen }

    /** A quick look at Onda Server's status, which says when its newest problem came; the list is read when that's new. */
    suspend fun checkProblems() {
        val cfg = settings.server?.takeIf { canShowProblems } ?: return
        // Twice in a row (5 minutes apart): a server that's really away, noted once until it's back.
        if (serverStatus(cfg) != null) unanswered = 0
        else if (++unanswered == 2) ProblemLog.note("connection", "Your music server doesn't answer")
    }
    private var unanswered = 0

    /** Clears this PC's and your phone's (there with the next sync), and the server's when it answers. */
    fun clearProblems(onMessage: (String) -> Unit) {
        ProblemLog.clear()
        if (canShowProblems) launch { if (!loadProblems(clear = true)) onMessage("Onda Server can't be reached right now, so its own stay") }
    }

    fun seeProblems(at: Long = System.currentTimeMillis()) {
        problemsSeen = at
        ProblemLog.see(at)
        runCatching { Store.data.mkdirs(); problemsSeenFile.writeText(at.toString()) }
    }
    var recent by mutableStateOf(Store.recent()); private set
    var mixes by mutableStateOf(Store.mixes()); private set
    var building by mutableStateOf(setOf<Discovery.Kind>()); private set
    var releases by mutableStateOf(Store.releases()); private set
    /** Your listening history (a linked phone's plays come in with sync): for mixes, Most played and Your stats. */
    var plays by mutableStateOf(Store.plays()); private set

    /** Community list of AI-generated "artists" (CennoxX/spotify-ai-blocker, MIT), shipped with the app. */
    private val aiList: Set<String> = runCatching {
        SpotifyImport.parseCsv(javaClass.getResourceAsStream("/ai_artists.csv")!!.bufferedReader().readText()).drop(1)
            .mapNotNull { r -> r.firstOrNull()?.let(Match::norm)?.takeIf { it.isNotEmpty() } }.toSet()
    }.getOrDefault(emptySet())

    /** Catalog songs shown or played this run, so the heart and menus can save them. */
    private val seen = java.util.concurrent.ConcurrentHashMap<String, RemoteTrack>() // filled from page loads off the UI thread

    init {
        Loudness.server = serverGains(serverSongs) // from the list kept since last time
        accentState.value = androidx.compose.ui.graphics.Color(settings.accent.toInt()); Lrclib.init(Store.cache); Overrides.load(Store.data); io.github.realkhfan.onda.data.DriveLists.toJpeg = ::toJpeg; ListenBrainz.load(Store.data)
        // Cover photos no playlist uses any more (deleted playlists, replaced photos), once per start so Undo still works.
        val used = collection.playlists.mapNotNull { it.cover }.toSet()
        java.io.File(Store.data, "playlist_covers").listFiles()?.filter { it.path !in used }?.forEach { it.delete() }
    }

    /** Details accepted from the online match (shown instead of the file's tags) and artist photos found with it. */
    // Never "equal": a picture of yours that arrives after its edit is shown by setting the same edits again.
    var meta by mutableStateOf(Overrides.meta.value, androidx.compose.runtime.neverEqualPolicy()); private set
    /** Files renamed in Onda here or on the phone ([Overrides.names]): a rename here reaches the phone. */
    var names by mutableStateOf(Overrides.names.value); private set
    var artistPics by mutableStateOf(Overrides.artistPics.value); private set

    private val serverTracks by derivedStateOf { Navidrome.tracks(serverSongs, settings.server, settings.kbps) }

    // Proton Drive (Proton.kt): the songs in your chosen Drive folders, by name, downloaded when they play.
    var proton by mutableStateOf(Proton.load()); private set
    /** The Drive tool (null: not found); whether you're signed in with it (null: not known yet). */
    var protonCli by mutableStateOf(Proton.cli(proton.cli)); private set
    var protonSignedIn by mutableStateOf<Boolean?>(null); private set
    /** Why Proton Drive can't be reached now, in words; null when it can (or isn't set up). */
    var protonProblem by mutableStateOf<String?>(null); private set
    var protonBusy by mutableStateOf(false); private set
    private val protonTracks by derivedStateOf { proton.songs.map(Proton::track) }
    val protonLibrary by derivedStateOf { Overrides.apply(protonTracks, meta) }

    init {
        // Onda Server's problems: looked at every 5 minutes while Onda is open (one small request), so the badge comes on its own.
        scope.launch { while (true) { kotlinx.coroutines.delay(5 * 60_000L); runCatching { checkProblems() } } }
    }

    init {
        // A quiet check a little after start (the tool and the network take a moment), again every 30 minutes, every 2 while
        // Drive is out of reach (its songs are greyed out until it's back); the list itself is refreshed when an hour old, so
        // files deleted in Drive leave soon (names only, a few calls to the tool).
        scope.launch {
            kotlinx.coroutines.delay(8_000)
            while (true) {
                if (proton.folders.isNotEmpty()) {
                    protonCheck().join()
                    if (protonSignedIn == true && protonProblem == null && System.currentTimeMillis() - proton.scanned > LIST_AGE_MS) protonScan().join()
                }
                kotlinx.coroutines.delay(if (protonProblem != null) 120_000L else 30 * 60_000L)
            }
        }
    }

    /**
     * Your files, server songs and Proton Drive songs, each song once: a local copy wins, then the server's (with Onda Server
     * that's the same Drive, so this PC's own Drive copy is only its fallback, see [resolve]).
     * Hidden songs (duplicates you hid) stay out of the library; playlists that hold them still play them.
     */
    val library by derivedStateOf {
        Overrides.apply(Match.mergeLibrary(Match.mergeLibrary(local, serverTracks), protonOnlyHere), meta).filterNot { it.id in collection.hidden }
    }

    /**
     * Drive copies the library hides behind another song → the one it shows: your file, else (for this PC's own Drive copy) the
     * server's. Lists only ever hold the shown one (a sync put the hidden one in, and your file counted as in no playlist).
     */
    internal val hiddenCopies: Map<String, String> by derivedStateOf {
        val server = Match.copies(local, serverTracks)
        server + serverCopyOf.mapValues { (_, srv) -> server[srv] ?: srv } + Match.copies(local, protonTracks)
    }

    /** Server song id → this PC's Drive song id, for the same file in Drive (Onda Server says which file each song is). */
    private val serverDrive by derivedStateOf {
        val here = protonTracks.mapTo(HashSet()) { it.id }
        serverSongs.mapNotNull { s -> s.driveId?.let { Proton.PREFIX + it }?.takeIf { it in here }?.let { Navidrome.PREFIX + s.id to it } }.toMap()
    }
    /**
     * This PC's Drive songs that aren't the server's files or songs (names still catch the rest, as for any two sources). With
     * Onda Server only while this PC can use its own Drive sign-in: signed out, its list isn't refreshed, so it held files deleted from Drive
     * since (the user's "(2)" copies), shown as duplicates that couldn't even play.
     */
    private val protonOnlyHere by derivedStateOf {
        if (serverIsOnda && (protonCli == null || protonSignedIn == false)) emptyList()
        else {
            val same = serverDrive.values.toSet()
            // With Onda Server, also not a song the server has under the same name as shown (your edits applied): Proton's tool
            // can list a file under its old name after the server renamed it, so files, ids and raw names don't always match.
            val onServer = if (serverIsOnda) Overrides.apply(serverTracks, meta).mapTo(HashSet(), io.github.realkhfan.onda.core.Smart::songKey) else emptySet()
            val shown = Overrides.apply(protonTracks, meta).associateBy { it.id }
            protonTracks.filterNot { it.id in same || shown[it.id]?.let(io.github.realkhfan.onda.core.Smart::songKey) in onServer }
        }
    }

    /** The Proton Drive page: Onda Server's songs (as the phone lists them) and the ones only this PC's Drive folders have; else this PC's. */
    val driveLibrary by derivedStateOf {
        if (serverIsOnda) Overrides.apply(Match.mergeLibrary(serverTracks, protonOnlyHere), meta).filterNot { it.id in collection.hidden } else protonLibrary
    }
    /** How many songs of the Proton Drive page the phone doesn't list: Onda Server doesn't have them, only this PC's Drive folders. */
    val driveOnlyHere by derivedStateOf { if (serverIsOnda) driveLibrary.count { !it.id.startsWith(Navidrome.PREFIX) } else 0 }

    /** This PC's own Drive copy of a server song (the same file, else the same name), for when the server can't be reached. */
    private fun protonTwin(i: Player.Item): String? =
        (serverDrive[i.id] ?: protonTracks.firstOrNull { Match.same(it.title, it.artist, i.title, i.artist) }?.id)?.takeIf { !protonOff(it) }

    @Volatile internal var serverSeen = 0L to true // when the server was last asked, and whether it answered

    /** Whether the music server answers (asked at most once a minute). */
    private suspend fun serverUp(cfg: Subsonic.Config): Boolean = withContext(Dispatchers.IO) {
        val (at, up) = serverSeen
        if (System.currentTimeMillis() - at < 60_000) return@withContext up
        val ok = runCatching { Subsonic.unwrap(Http.get(Subsonic.url(cfg, "ping"), readTimeoutMs = 3000)) }.isSuccess
        serverSeen = System.currentTimeMillis() to ok
        ok
    }

    /** Every song by id, server and Drive copies of your files included, so saved ids always resolve. */
    val byId by derivedStateOf { Overrides.apply(serverTracks + protonTracks + local, meta).associateBy { it.id } }

    /** Albums from your folders, newest files first. */
    val recentlyAdded by derivedStateOf {
        val added = addedAt
        Grouping.albums(Overrides.apply(local, meta)).sortedByDescending { a -> a.tracks.maxOf { added[it.id] ?: 0L } }.take(14)
    }

    /** A song starts: Home's "Recently played". */
    fun started(i: Player.Item) {
        if (recent.firstOrNull()?.id == i.id) return
        recent = (listOf(i) + recent.filterNot { it.id == i.id }).take(20)
        Store.saveRecent(recent)
    }

    /** A song played long enough to count ([Player.onPlayed]), every time, loops included. */
    fun played(i: Player.Item) {
        plays = (plays + Discovery.Play(i.id, i.artist, i.title, System.currentTimeMillis())).takeLast(LinkSync.MAX_PLAYS)
        Store.savePlays(plays)
    }

    /* ---------- Taste, filters, follows ---------- */

    fun onAiList(name: String) = Match.norm(name) in aiList
    fun isAi(name: String) = Match.norm(name).let { it.isNotEmpty() && (it in aiList || it in collection.ai) }
    fun toggleAi(name: String) = Match.norm(name).let { k -> change(collection.copy(ai = if (k in collection.ai) collection.ai - k else collection.ai + k)) }
    fun isBlocked(name: String) = Match.norm(name) in collection.blocked
    fun toggleBlocked(name: String) = Match.norm(name).let { k -> change(collection.copy(blocked = if (k in collection.blocked) collection.blocked - k else collection.blocked + k)) }
    fun isHidden(key: String) = key in collection.hidden
    /** Brings back library songs hidden as duplicates (suggestions you hid stay hidden). */
    fun showHiddenSongs() = change(collection.copy(hidden = collection.hidden.filterNot { it.startsWith("file:") || it.startsWith(Navidrome.PREFIX) }))
    fun toggleHidden(key: String) = change(collection.copy(hidden = if (key in collection.hidden) collection.hidden - key else collection.hidden + key))
    /** Left out of suggestions: a hidden song, an artist you don't want suggested, or an AI "artist". */
    fun notWanted(r: RemoteTrack) = isHidden(r.key) || isBlocked(r.artist) || isAi(r.artist)

    fun isFollowed(a: RemoteArtist) = collection.followed.any { it.id == a.id }
    fun toggleFollow(a: RemoteArtist) = change(collection.copy(followed = if (isFollowed(a)) collection.followed.filterNot { it.id == a.id } else listOf(a) + collection.followed))
    fun isSaved(a: RemoteAlbum) = collection.albums.any { it.id == a.id && it.source == a.source && it.ref == a.ref }
    fun toggleAlbum(a: RemoteAlbum) = change(collection.copy(albums = if (isSaved(a)) collection.albums.filterNot { it.id == a.id && it.ref == a.ref } else listOf(a) + collection.albums))

    fun setAutoplay(on: Boolean) = update(settings.copy(autoplay = on))
    fun setBackground(on: Boolean) = update(settings.copy(background = on))
    fun setReleaseAlerts(on: Boolean) = update(settings.copy(releaseAlerts = on))
    fun setApple(on: Boolean) = update(settings.copy(apple = on))
    fun setListenBrainz(on: Boolean) = update(settings.copy(listenBrainz = on))
    fun setBackupDir(dir: String?) = update(settings.copy(backupDir = dir))
    fun setEqualizer(gains: List<Double>, preset: String) = update(settings.copy(eq = gains, eqPreset = preset))
    fun setSoftware(on: Boolean) = update(settings.copy(software = on))
    fun setSongNotify(on: Boolean) = update(settings.copy(songNotify = on))
    fun rememberSearch(q: String) {
        val t = q.trim().takeIf { it.length >= 2 } ?: return
        update(settings.copy(searches = (listOf(t) + settings.searches.filterNot { it.equals(t, ignoreCase = true) }).take(10)))
    }
    fun forgetSearch(q: String?) = update(settings.copy(searches = if (q == null) emptyList() else settings.searches - q))

    /** Name, description and cover of a playlist; a new cover image is copied, so moving the original doesn't lose it. */
    fun editPlaylist(id: String, name: String, description: String, coverFrom: java.io.File?, removeCover: Boolean) {
        val pl = collection.playlists.firstOrNull { it.id == id } ?: return
        var cover = if (removeCover) null else pl.cover
        if (removeCover || coverFrom != null) pl.cover?.let { java.io.File(it).delete() }
        if (coverFrom != null) cover = runCatching {
            val dir = java.io.File(Store.data, "playlist_covers").apply { mkdirs() }
            java.io.File(dir, "$id-${System.currentTimeMillis()}.${coverFrom.extension.lowercase().ifBlank { "jpg" }}").also { coverFrom.copyTo(it) }.path
        }.getOrNull()
        change(collection.copy(playlists = collection.playlists.map {
            if (it.id == id) it.copy(name = name.trim().ifBlank { pl.name }, description = description.trim(), cover = cover) else it
        }))
    }

    /** Songs like a playlist's (its most frequent artists), not already in it; kept for this session. */
    private val recommended = HashMap<String, List<RemoteTrack>>()
    suspend fun recommendFor(playlistId: String, refresh: Boolean = false): List<RemoteTrack> {
        if (!refresh) recommended[playlistId]?.let { return it }
        val tracks = playlistTracks(playlistId)
        val inIt = tracks.flatMap { listOf(it.id, Match.norm(it.artist) + "|" + Match.norm(it.title)) }.toSet()
        val artists = tracks.groupingBy { it.artist }.eachCount().entries.sortedByDescending { it.value }.map { it.key }.shuffled().take(5)
        if (artists.isEmpty()) return emptyList()
        val found = runCatching {
            Discover.similar(artists, settings.listenBrainz, skip = { it.key in inIt || Match.norm(it.artist) + "|" + Match.norm(it.title) in inIt || notWanted(it) }, n = 10)
        }.getOrDefault(emptyList())
        found.forEach { seen[it.key] = it }
        recommended[playlistId] = found
        return found
    }

    fun setAlbumGain(on: Boolean) = update(settings.copy(albumGain = on))
    fun setOutput(device: String?) = update(settings.copy(output = device))

    /** Ids of the songs on the same album, for album-wide loudness. */
    private val albumIds by derivedStateOf { library.groupBy { it.albumKey }.mapValues { e -> e.value.map { it.id } } }
    fun albumMates(id: String): List<String> = if (!settings.albumGain) emptyList() else byId[id]?.let { albumIds[it.albumKey] }.orEmpty()

    /** Where long songs (over 20 minutes) were left: id to ms, the newest 200. */
    private val resumeFile = java.io.File(Store.data, "resume.json")
    private val resume = runCatching { org.json.JSONObject(resumeFile.readText()).let { o -> o.keySet().associateWith { o.getLong(it) } } }.getOrDefault(emptyMap()).toMutableMap()
    fun resumeAt(id: String): Long = resume[id] ?: 0
    fun leftAt(id: String, pos: Long, dur: Long) {
        if (dur < 20 * 60_000) return
        if (pos in 60_000..(dur - 60_000)) resume[id] = pos else resume.remove(id) // near the start or end: start over next time
        while (resume.size > 200) resume.remove(resume.keys.first())
        runCatching { java.io.File(resumeFile.path + ".tmp").apply { writeText(org.json.JSONObject(resume as Map<*, *>).toString()) }.renameTo(resumeFile) }
    }

    /** Built-in playlists from your own library and history. */
    enum class Smart(val title: String, val about: String) {
        ADDED("Recently added", "The newest files in your music folders"),
        TOP("Most played", "Your 100 most played songs"),
        NEVER("Never played", "Songs in your library you haven't played yet"),
        FORGOTTEN("Forgotten favourites", "Liked songs you haven't played in two months"),
        REPEAT("On repeat", "What you've played most in the last 30 days"),
    }

    /** Your songs no playlist or Liked Songs holds (a saved catalog song shown as your file counts as it), A–Z; live. */
    /** Your songs a playlist or Liked Songs holds (the rows' ✓); [inNoPlaylist] is the rest. */
    val held by derivedStateOf {
        io.github.realkhfan.onda.core.Smart.held(library, collection.playlists.map { it.trackIds } + listOf(collection.liked)) { trackFor(it)?.id }
    }
    val inNoPlaylist by derivedStateOf { library.filter { it.id !in held }.sortedBy { it.title.lowercase() } }
    /** Your songs Liked Songs holds (their rows show a heart instead of the ✓). */
    val likedHeld by derivedStateOf { io.github.realkhfan.onda.core.Smart.held(library, listOf(collection.liked)) { trackFor(it)?.id } }

    fun smart(kind: Smart): List<Track> {
        val counts = playCounts
        val last = plays.groupBy { it.key }.mapValues { e -> e.value.maxOf { it.atMs } }
        return when (kind) {
            Smart.ADDED -> library.filter { it.id in addedAt }.sortedByDescending { addedAt[it.id] }.take(100)
            Smart.TOP -> library.filter { (counts[it.id] ?: 0) > 0 }.sortedByDescending { counts[it.id] }.take(100)
            Smart.NEVER -> library.filter { it.id !in counts }.sortedBy { it.title.lowercase() }
            Smart.REPEAT -> (System.currentTimeMillis() - 30 * 86_400_000L).let { since ->
                plays.filter { it.atMs >= since }.groupingBy { it.key }.eachCount().entries.filter { it.value >= 2 }
                    .sortedByDescending { it.value }.take(30).mapNotNull { trackFor(it.key) }
            }
            Smart.FORGOTTEN -> (System.currentTimeMillis() - 60 * 86_400_000L).let { since ->
                collection.liked.mapNotNull(::trackFor).filter { (last[it.id] ?: 0) < since }.sortedBy { last[it.id] ?: 0 }
            }
        }
    }

    fun setCacheMb(mb: Int) { update(settings.copy(cacheMb = mb)); scope.launch(Dispatchers.IO) { SongCache.setLimit(mb) } }
    fun setCache(on: Boolean) { update(settings.copy(cache = on)); if (!on) SongCache.clear() }
    fun setAccent(argb: Long) { update(settings.copy(accent = argb)); accentState.value = androidx.compose.ui.graphics.Color(argb.toInt()) }
    fun setCompact(on: Boolean) = update(settings.copy(compact = on))
    fun setPlaylistOrder(order: String) = update(settings.copy(playlistOrder = order))
    fun setLyricsScale(scale: Float) = update(settings.copy(lyricsScale = (Math.round(scale * 10) / 10f).coerceIn(0.6f, 1.8f)))

    /** A copy of a playlist ("… (copy)"), with its own copy of a custom cover. */
    fun duplicatePlaylist(id: String): String? {
        val pl = collection.playlists.firstOrNull { it.id == id } ?: return null
        val newId = UUID.randomUUID().toString()
        val cover = pl.cover?.let { c -> runCatching { java.io.File(c).let { f -> java.io.File(f.parentFile, "$newId.${f.extension}").also { f.copyTo(it) }.path } }.getOrNull() }
        change(collection.copy(playlists = collection.playlists + pl.copy(id = newId, name = "${pl.name} (copy)", cover = cover)))
        return newId
    }

    /** Your playlists in the sidebar's order: pinned first, then by your choice. */
    val sidebarPlaylists by derivedStateOf {
        val pins = settings.pinned
        val ordered = when (settings.playlistOrder) {
            "A–Z" -> collection.playlists.sortedBy { it.name.lowercase() }
            "Most songs" -> collection.playlists.sortedByDescending { it.trackIds.size }
            else -> collection.playlists
        }
        ordered.sortedBy { pins.indexOf(it.id).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    }

    /** How many library songs you hid (as duplicates or on purpose). */
    val hiddenSongs get() = collection.hidden.count { it.startsWith("file:") || it.startsWith(Navidrome.PREFIX) }

    fun setWindow(box: List<Int>, maximized: Boolean) { if (box != settings.window || maximized != settings.maximized) update(settings.copy(window = box, maximized = maximized)) }

    /** Files from outside your library (opened from the file manager, dropped on the window) as songs to play. */
    fun itemsForFiles(uris: List<String>): List<Player.Item> = uris.mapNotNull { u ->
        byId[u]?.let(::item) ?: runCatching { java.io.File(java.net.URI(u)) }.getOrNull()?.takeIf(Scanner::isAudio)?.let { item(Scanner.read(it, it.parentFile?.name ?: "")) }
    }

    /** Your most played artists of the last three months (names), for the top mixes. */
    fun topArtists(n: Int): List<String> = (System.currentTimeMillis() - 90 * 86_400_000L).let { since ->
        // A file without an artist tag has no artist to make a mix of.
        plays.filter { it.atMs >= since && !isBlocked(it.artist) && Match.norm(it.artist) !in setOf("", "unknown artist", "unknown", "various artists") }.groupingBy { it.artist }.eachCount().entries.sortedByDescending { it.value }.take(n).map { it.key }
    }

    /** An artist's mix: their songs in your library mixed with songs of similar artists (for this session). */
    private val artistMixes = HashMap<String, Pair<Long, List<Track>>>()
    /** Mixes and the radar are made again after this long (or with Refresh). */
    private val freshMs = 6 * 3_600_000L
    suspend fun artistMix(name: String, refresh: Boolean = false): List<Track> {
        artistMixes[name]?.takeIf { !refresh && System.currentTimeMillis() - it.first < freshMs }?.let { return it.second }
        val own = library.filter { Match.norm(it.artist) == Match.norm(name) }.shuffled().take(10)
        val ownKeys = own.map { Match.norm(it.artist) + "|" + Match.norm(it.title) }.toSet()
        val similar = runCatching { Discover.similar(listOf(name), settings.listenBrainz, skip = { notWanted(it) || Match.norm(it.artist) + "|" + Match.norm(it.title) in ownKeys }, n = 20) }
            .getOrDefault(emptyList()).shuffled().onEach { seen[it.key] = it }.map { own(it) ?: asTrack(it) }
        val mixed = ArrayList<Track>()
        val a = own.iterator(); val b = similar.iterator()
        while (a.hasNext() || b.hasNext()) { if (a.hasNext()) mixed += a.next(); repeat(2) { if (b.hasNext()) mixed += b.next() } }
        return mixed.distinctBy { it.id }.also { artistMixes[name] = System.currentTimeMillis() to it }
    }

    /** New releases as songs: the tracks of the newest releases of your artists (for this session). */
    private var radar: Pair<Long, List<RemoteTrack>>? = null
    suspend fun releaseRadar(refresh: Boolean = false): List<RemoteTrack> {
        radar?.takeIf { !refresh && System.currentTimeMillis() - it.first < freshMs }?.let { return it.second }
        val tracks = releases.items.take(12).flatMap { a -> runCatching { Deezer.album(a.id).second }.getOrDefault(emptyList()).take(3) }
            .filterNot(::notWanted).onEach { seen[it.key] = it }
        return tracks.also { if (it.isNotEmpty()) radar = System.currentTimeMillis() to it }
    }

    fun setGapless(on: Boolean) = update(settings.copy(gapless = on))
    fun togglePin(id: String) = update(settings.copy(pinned = if (id in settings.pinned) settings.pinned - id else listOf(id) + settings.pinned))

    /** Lyrics you picked for a song (LRCLIB id, 0 = the one found) and how far they're shifted (ms; + = shown earlier). */
    fun lyricsPick(id: String): Pair<Long, Long> = settings.picks[id] ?: (0L to 0L)
    fun setLyricsPick(id: String, lrclibId: Long, shiftMs: Long) =
        update(settings.copy(picks = if (lrclibId == 0L && shiftMs == 0L) settings.picks - id else settings.picks + (id to (lrclibId to shiftMs))))

    /** Starts with your desktop session ([background]: only its tray icon, without the window). */
    private val autostartFile = java.io.File(System.getenv("XDG_CONFIG_HOME") ?: (System.getProperty("user.home") + "/.config"), "autostart/io.github.realkhfan.Onda.desktop")
    var autostart by mutableStateOf(autostartFile.isFile); private set
    /** Starting with your session: only the tray icon, or the window too. */
    var autostartInTray by mutableStateOf(autostart && "--background" in runCatching { autostartFile.readText() }.getOrDefault("")); private set
    fun setAutostart(on: Boolean, background: Boolean = true) {
        runCatching {
            if (!on) autostartFile.delete()
            else {
                val exe = System.getProperty("onda.launcher") // the start script; the process itself is the bundled Java
                    ?: ProcessHandle.current().info().command().orElse(System.getProperty("user.home") + "/.local/bin/onda")
                autostartFile.parentFile.mkdirs()
                autostartFile.writeText("[Desktop Entry]\nType=Application\nName=Onda\nExec=\"$exe\"" + (if (background) " --background" else "") +
                    "\nIcon=io.github.realkhfan.Onda\nX-GNOME-Autostart-enabled=true\n")
            }
        }
        autostart = autostartFile.isFile
        autostartInTray = autostart && background
    }

    private fun afterLibraryChange() {
        measureLoudness()
        val got = cleanWant()
        if (got.isNotEmpty()) Discover.notify(if (got.size == 1) "“${got[0].title}” is in your library now" else "${got.size} songs you wanted are in your library now",
            "Removed from Want to listen.")
    }

    /** Songs from Want to listen that are now in your library (a download, a scan, a match) leave the list. */
    fun cleanWant(): List<RemoteTrack> {
        if (library.isEmpty() || collection.want.isEmpty()) return emptyList()
        val got = collection.want.filter { w -> own(w) != null }
        if (got.isNotEmpty()) change(collection.copy(want = collection.want - got.toSet()))
        return got
    }

    fun setZoom(z: Float) = update(settings.copy(zoom = (Math.round(z * 10) / 10f).coerceIn(0.7f, 1.6f)))

    fun setNormalize(on: Boolean) { update(settings.copy(normalize = on)); if (on) measureLoudness() else Loudness.stop() }

    /** Measures the loudness of library songs not measured yet (files directly, server songs through their download link). */
    /**
     * The lyrics a song brings itself, shown before LRCLIB's: your file's .lrc or its own lyrics; a Drive song's through Onda Server
     * (when its list says it has some).
     */
    suspend fun ownLyrics(id: String): Lrclib.Lyrics? = withContext(Dispatchers.IO) {
        when {
            id.startsWith("file:") -> runCatching { FileLyrics.read(java.io.File(java.net.URI(id))) }.getOrNull()
            id.startsWith(Navidrome.PREFIX) -> {
                val cfg = settings.server
                val sid = id.removePrefix(Navidrome.PREFIX)
                if (cfg == null || serverSongs.none { it.id == sid && it.lyrics }) null
                else runCatching { io.github.realkhfan.onda.data.OwnLyrics.fromServer(Subsonic.unwrap(Http.get(Subsonic.lyricsUrl(cfg, sid), readTimeoutMs = 30_000))) }.getOrNull()
            }
            else -> null
        }
    }

    private fun serverGains(songs: List<Subsonic.Song>) =
        songs.mapNotNull { s -> s.gain?.let { Navidrome.PREFIX + s.id to Loudness.Gain(it, s.peak ?: 1.0) } }.toMap()

    fun measureLoudness() {
        if (!settings.normalize) return
        val cfg = settings.server
        Loudness.adopt(local, serverTracks)
        Loudness.measure(scope, library.mapNotNull { t ->
            if (t.id.startsWith("file:")) t.id to t.uri else Downloads.forTrack(t, cfg)?.let { t.id to it.url }
        })
    }

    /** Your artists, strongest first: followed ones, then plays, likes and your library (the phone's rule). */
    fun seeds(): List<String> =
        (collection.followed.map { it.name } + Discovery.seedArtists(plays, likedTracks.filterNot(::isPreviewRow), collection.want, library, System.currentTimeMillis()))
            .distinctBy(Match::norm).filterNot { isAi(it) || isBlocked(it) }

    /** Builds each mix whose day / week has changed (or all, with [force]). */
    fun refreshMixes(force: Boolean = false) {
        val today = java.time.LocalDate.now()
        val due = Discovery.Kind.entries.filter { k -> force || mixes[k]?.period != Discovery.period(k, today) }.filter { it !in building }
        if (due.isEmpty()) return
        val seeds = seeds()
        if (seeds.isEmpty()) return
        val known = (library.map { it.artist } + plays.map { it.artist }).map(Match::norm).toSet()
        val playedKeys = plays.map { it.key }.toSet()
        building = building + due
        scope.launch {
            for (k in due) {
                try {
                    val m = Discover.mix(k, Discovery.period(k, today), seeds, known, settings.listenBrainz) { r -> r.key in playedKeys || own(r) != null || notWanted(r) }
                    if (m.tracks.isNotEmpty()) { mixes = mixes + (k to m); withContext(Dispatchers.IO) { Store.saveMixes(mixes) } }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                } finally {
                    building = building - k
                }
            }
        }
    }

    /** New releases of your artists (every 6 hours at most); a notification on release day if allowed. */
    fun checkReleases() {
        val r = releases
        if (System.currentTimeMillis() - r.lastCheck < 6 * 3_600_000L) return
        val artists = seeds()
        if (artists.isEmpty()) return
        scope.launch {
            val today = java.time.LocalDate.now()
            val found = runCatching { Discover.releases(artists) }.getOrNull() ?: return@launch
            val recent = NewReleases.recent(found, today).filterNot { isAi(it.artist) || isBlocked(it.artist) }
            if (settings.releaseAlerts) {
                NewReleases.toNotify(recent, r.seen, today, firstCheck = r.lastCheck == 0L).take(5).forEach {
                    Discover.notify("New from ${it.artist}", "${it.title} (${it.type ?: "release"})")
                }
            }
            releases = Store.Releases(recent, recent.map { it.id }.toSet(), System.currentTimeMillis())
            withContext(Dispatchers.IO) { Store.saveReleases(releases) }
        }
    }

    /** On the last song: add about 10 similar songs (your own copies in full, others as previews or free full copies). */
    /** Song radio: songs like this artist's, for after the song you started it from. */
    suspend fun radio(artist: String, skipKey: String): List<Player.Item> =
        runCatching { Discover.similar(listOf(artist), settings.listenBrainz, skip = { it.key == skipKey || notWanted(it) }, n = 25) }
            .getOrDefault(emptyList()).mapNotNull(::item)

    /** How often each song was played (your history, a linked phone's plays included). */
    val playCounts by derivedStateOf { plays.groupingBy { it.key }.eachCount() }

    /** The mini player window is open. */
    var mini by mutableStateOf(false)

    /** Songs the mini player's heart wants in Add to playlist; the main window opens it. */
    var pickFor by mutableStateOf<List<String>?>(null)

    /** A playlist file (M3U) becomes a playlist; returns its name and how many songs were found. */
    fun importPlaylistFile(file: java.io.File): Pair<String, Int> {
        val (name, ids) = M3u.read(file, library)
        if (ids.isNotEmpty()) createPlaylist(name, ids)
        return name to ids.size
    }

    fun extend(player: Player) {
        if (!settings.autoplay) return
        val inQueue = player.queue.map { it.id }.toSet()
        val last = player.queue.takeLast(5).reversed().map { it.artist }
        scope.launch {
            val more = runCatching { Discover.similar(last, settings.listenBrainz, skip = { it.key in inQueue || notWanted(it) }) }.getOrDefault(emptyList()).mapNotNull(::item)
            if (more.isNotEmpty() && player.index == player.queue.lastIndex) player.append(more)
        }
    }

    /* ---------- Backup ---------- */

    private val backupFiles = listOf("collection.json", "plays.json", "recent.json", "overrides.json")

    /** One ZIP with playlists, likes, history and settings; not your server login or folders (they belong to this PC). */
    fun backup(to: java.io.File) {
        java.util.zip.ZipOutputStream(to.outputStream()).use { z ->
            backupFiles.map { java.io.File(Store.data, it) }.filter { it.isFile }.forEach { f ->
                z.putNextEntry(java.util.zip.ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
            val s = settings
            z.putNextEntry(java.util.zip.ZipEntry("settings.json"))
            z.write(org.json.JSONObject().put("kbps", s.kbps).put("volume", s.volume).put("autoplay", s.autoplay)
                .put("background", s.background).put("releaseAlerts", s.releaseAlerts).put("apple", s.apple)
                .put("listenBrainz", s.listenBrainz).put("normalize", s.normalize)
                .put("eq", org.json.JSONArray(s.eq)).put("eqPreset", s.eqPreset).put("songNotify", s.songNotify).put("zoom", s.zoom.toDouble()).toString().toByteArray())
            z.closeEntry()
        }
    }

    /** Once a day into the chosen folder, keeping the newest 5 of Onda's own backups there. Call off the UI thread. */
    fun dailyBackup() {
        val dir = java.io.File(settings.backupDir ?: return)
        if (!dir.isDirectory) return ProblemLog.note("backup", "The daily backup couldn't be saved: its folder isn't there", dir.path)
        if (backupsIn(dir).firstOrNull()?.let { System.currentTimeMillis() - it.lastModified() < 20 * 3_600_000L } == true) return
        runCatching { backupToFolder() }.onFailure { ProblemLog.note("backup", "The daily backup couldn't be saved: ${it.message ?: it.javaClass.simpleName}", dir.path) }
    }

    private fun backupsIn(dir: java.io.File) =
        dir.listFiles { f: java.io.File -> f.isFile && f.name.startsWith("onda-backup-") && f.name.endsWith(".zip") }.orEmpty().sortedByDescending { it.lastModified() }

    /** "Back up now" with a daily-backup folder set: today's backup there (replaced if there is one), newest 5 kept. Off the UI thread. */
    fun backupToFolder(): java.io.File {
        val dir = settings.backupDir?.let { java.io.File(it) }?.takeIf { it.isDirectory } ?: throw java.io.IOException("The backup folder isn't there")
        val file = java.io.File(dir, "onda-backup-${java.time.LocalDate.now()}.zip")
        backup(file)
        backupsIn(dir).drop(5).forEach { it.delete() }
        return file
    }

    /** Replaces playlists, likes, history and settings with the backup's (a copy of the current ones is kept). Returns false if it isn't one. */
    fun restore(from: java.io.File): Boolean {
        val found = HashMap<String, String>()
        java.util.zip.ZipInputStream(from.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name !in backupFiles && e.name != "settings.json") continue
                val bytes = z.readNBytes(32 shl 20)
                val text = String(bytes)
                if (runCatching { org.json.JSONTokener(text).nextValue() }.isSuccess) found[e.name] = text
            }
        }
        if (found.isEmpty()) return false
        backup(java.io.File(Store.data, "before-restore.zip"))
        found.forEach { (name, text) ->
            if (name == "settings.json") {
                val o = org.json.JSONObject(text)
                update(settings.copy(kbps = o.optInt("kbps", settings.kbps), volume = o.optDouble("volume", settings.volume),
                    autoplay = o.optBoolean("autoplay", settings.autoplay), background = o.optBoolean("background", settings.background),
                    releaseAlerts = o.optBoolean("releaseAlerts", settings.releaseAlerts), apple = o.optBoolean("apple", settings.apple),
                    listenBrainz = o.optBoolean("listenBrainz", settings.listenBrainz), normalize = o.optBoolean("normalize", settings.normalize),
                    eq = o.optJSONArray("eq")?.let { a -> List(10) { a.optDouble(it, 0.0) } } ?: settings.eq, eqPreset = o.optString("eqPreset", settings.eqPreset),
                    songNotify = o.optBoolean("songNotify", settings.songNotify), zoom = o.optDouble("zoom", settings.zoom.toDouble()).toFloat()))
            } else {
                java.io.File(Store.data, "$name.tmp").apply { writeText(text) }.renameTo(java.io.File(Store.data, name))
            }
        }
        collection = Store.collection(); plays = Store.plays(); recent = Store.recent(); Overrides.load(Store.data)
        return true
    }

    /** A saved catalog song as a list row: your own copy once you have it, else the preview. */
    fun trackFor(id: String): Track? = byId[id] ?: remoteByKey[id]?.let { r -> own(r) ?: asTrack(r) }

    /** Lookups made once per change, not per song: your songs by title, saved catalog songs by key. */
    private val titles by derivedStateOf { Match.Titles(library) }
    private val remoteByKey by derivedStateOf { collection.remote.associateBy { it.key } }
    private fun own(r: RemoteTrack) = titles.find(r.title, r.artist)
    fun asTrack(r: RemoteTrack) = Track(r.key, "", r.title, r.artist, r.album, r.artist, 0, r.durationSec * 1000L, PREVIEW, r.cover)
    fun isPreviewRow(t: Track) = t.folderName == PREVIEW && t.uri.isEmpty()

    /** Can the heart / playlists hold this id? (Your songs, or a catalog song seen this run.) */
    /** The catalog song behind a row: a saved preview, or the Deezer match you accepted for a file. */
    fun remoteFor(t: Track): RemoteTrack? = remoteByKey[t.id] ?: seen[t.id]
        ?: meta[t.id]?.deezerId?.takeIf { it > 0 }?.let { RemoteTrack(it, t.title, t.artist, t.album, null, null, 0) }

    fun remember(r: RemoteTrack) { seen[r.key] = r }
    /** A song from the catalog you don't have (a preview): saving it goes to Want to listen, as on the phone. */
    fun catalogSong(id: String): RemoteTrack? = if (byId.containsKey(id)) null else remoteByKey[id] ?: seen[id]

    fun canSave(id: String) = byId.containsKey(id) || seen.containsKey(id) || remoteByKey.containsKey(id) || LinkSync.isMissing(id)

    private fun withRemote(id: String, c: Store.Collection): Store.Collection {
        val r = seen[id] ?: return c
        return if (c.remote.any { it.key == id }) c else c.copy(remote = c.remote + r.copy(preview = null))
    }

    fun start() {
        scope.launch(Dispatchers.IO) { SongCache.setLimit(settings.cacheMb); SongCache.tidy() }
        scope.launch { Overrides.meta.collect { meta = it } }
        @OptIn(kotlinx.coroutines.FlowPreview::class) // once per batch of pictures, not once each
        scope.launch { Overrides.coversHere.debounce(800).collect { if (it > 0) meta = Overrides.meta.value } }
        scope.launch { Overrides.names.collect { names = it } }
        scope.launch { Overrides.artistPics.collect { artistPics = it } }
        if (settings.folders.isNotEmpty()) rescan()
        if (settings.server != null) sync()
        Downloads.resume(this)
    }

    private fun update(s: Store.Settings) { settings = s; Store.save(s) }
    private fun change(c: Store.Collection) { collection = c; Store.saveCollection(c) }
    internal fun setPlaylistForTest(id: String, ids: List<String>) = change(collection.copy(playlists = collection.playlists.map { if (it.id == id) it.copy(trackIds = ids) else it }))

    /* ---------- Phone link (library sync) ---------- */

    /* Playlist covers over the link: known by their hash, kept in playlist_covers. */
    private val coverHashes = HashMap<String, String>()
    fun coverHash(path: String): String? = coverHashes[path] ?: runCatching { LinkSync.hashOf(java.io.File(path).readBytes()) }.getOrNull()?.also { coverHashes[path] = it }
    fun coverFiles(): Map<String, String> = (java.io.File(Store.data, "playlist_covers").listFiles().orEmpty().map { it.path } + collection.playlists.mapNotNull { it.cover } +
        listOfNotNull(settings.picture)) // your profile picture travels the same way
        .distinct().mapNotNull { p -> coverHash(p)?.let { it to p } }.toMap() +
        // and your own pictures as song covers (named by their hash already)
        Overrides.ownCovers().mapNotNull { h -> Overrides.coverFile(h)?.let { h to it.path } }
    /** A cover the phone sent (checked against its hash). */
    fun saveCover(hash: String, bytes: ByteArray): Boolean {
        if (LinkSync.hashOf(bytes) != hash) return false
        val dir = java.io.File(Store.data, "playlist_covers").apply { mkdirs() }
        java.io.File(dir, "$hash.img").writeBytes(bytes)
        Overrides.putCover(hash, bytes) // it may be a song's cover: the edit naming it comes with the sync after it (a non-picture is refused there)
        return true
    }

    /* ---------- Playlist folders ---------- */

    fun createFolder(name: String): String {
        val id = UUID.randomUUID().toString()
        change(collection.copy(folders = collection.folders + Store.Folder(id, name.trim().ifBlank { "New folder" })))
        return id
    }
    fun renameFolder(id: String, name: String) = change(collection.copy(folders = collection.folders.map { if (it.id == id) it.copy(name = name.trim().ifBlank { it.name }) else it }))
    /** The folder goes; its playlists stay, outside any folder. Returns what Undo needs. */
    fun deleteFolder(id: String): Pair<Store.Folder, List<String>>? {
        val f = collection.folders.firstOrNull { it.id == id } ?: return null
        val inside = collection.playlists.filter { it.folder == id }.map { it.id }
        change(collection.copy(folders = collection.folders - f, playlists = collection.playlists.map { if (it.folder == id) it.copy(folder = null) else it }))
        return f to inside
    }
    fun restoreFolder(f: Store.Folder, ids: List<String>) =
        change(collection.copy(folders = collection.folders + f, playlists = collection.playlists.map { if (it.id in ids) it.copy(folder = f.id) else it }))
    fun moveToFolder(playlistId: String, folderId: String?) =
        change(collection.copy(playlists = collection.playlists.map { if (it.id == playlistId) it.copy(folder = folderId) else it }))

    /**
     * This PC's own Drive copy → Onda Server's copy of the same song (the same file, or the same name as shown): in lists the
     * server's stands for it, the PC's own is only its fallback when the server can't be reached.
     */
    private val serverCopyOf by derivedStateOf {
        if (!serverIsOnda) return@derivedStateOf emptyMap()
        val byKey = Overrides.apply(serverTracks, meta).associateBy(io.github.realkhfan.onda.core.Smart::songKey)
        val only = protonOnlyHere.mapTo(HashSet()) { it.id }
        serverDrive.entries.associate { (srv, own) -> own to srv } + Overrides.apply(protonTracks, meta)
            .filter { it.id !in only && it.id !in serverDrive.values }
            .mapNotNull { t -> byKey[io.github.realkhfan.onda.core.Smart.songKey(t)]?.let { t.id to it.id } }
    }

    /**
     * Greyed-out songs (only on your phone) that are in your library now become the songs themselves; entries for this PC's own
     * Drive copy of a song Onda Server has become the server's (one row for one song: a name from the phone could land on it).
     */
    fun healMissing() {
        val listed = (collection.playlists.flatMap { it.trackIds } + collection.liked).toSet()
        Overrides.twins = hiddenCopies.filterKeys { it.startsWith(Navidrome.PREFIX) }
        val map = LinkSync.heal(listed.filter(LinkSync::isMissing).toSet(), library) + hiddenCopies.filterKeys { it in listed } + gone(listed)
        if (map.isEmpty()) return
        change(collection.copy(playlists = collection.playlists.map { p -> p.copy(trackIds = p.trackIds.map { map[it] ?: it }.distinct()) },
            liked = collection.liked.map { map[it] ?: it }.distinct()))
        plays = plays.map { p -> map[p.key]?.let { p.copy(key = it) } ?: p }
        Store.savePlays(plays)
    }

    /**
     * Entries whose song is gone from this PC (its file renamed or replaced outside Onda, or deleted in Drive) → the same song as it's
     * called today, else a greyed row. They were left out of the list here but still sent to the phone, which then asked for them in vain.
     * Only when the song is surely gone: its music folder is there (a drive may not be mounted), or the server just answered.
     */
    private fun gone(listed: Set<String>): Map<String, String> {
        if (scanning) return emptyMap()
        val ids = listed.filter { it !in byId && it !in remoteByKey && Source.of(it) == null && !LinkSync.isMissing(it) }.filter { id ->
            when {
                id.startsWith("file:") -> runCatching { java.io.File(java.net.URI(id)) }.getOrNull()?.let { f ->
                    !f.exists() && settings.folders.any { d -> realDir(f.path).startsWith(realDir(d) + "/") && java.io.File(d).list()?.isNotEmpty() == true }
                } == true
                id.startsWith(Navidrome.PREFIX) -> serverIsOnda && serverSongs.isNotEmpty() && serverRead
                else -> false
            }
        }
        if (ids.isEmpty()) return emptyMap()
        val lib = LinkSync.Library(library, rawTracks, emptyMap(), own = hiddenCopies)
        return ids.mapNotNull { id -> Link.songOf(id)?.let { s -> id to lib.id(s.copy(ref = null)) } }.toMap()
    }

    /** The server's list was read since Onda started (the kept one may be older than your Drive). */
    internal var serverRead = false

    /** Puts your playlists and Liked Songs back as they were before a sync; the phone follows at the next one. */
    fun restoreLists(s: LinkSync.Snapshot) {
        Link.keepLists(linkSnapshot(emptyMap(), HashMap()), s)
        val lib = LinkSync.Library(byId.values.toList(), rawTracks, emptyMap(), own = hiddenCopies)
        val covers = coverFiles()
        change(collection.copy(
            playlists = s.playlists.map { p -> Store.Playlist(p.id, p.name, p.songs.map(lib::id).distinct(), p.description, p.cover?.let { covers[it] }, p.folder) },
            folders = s.folders.map { Store.Folder(it.id, it.name) }, liked = s.liked.map(lib::id).distinct(),
            remote = (s.catalog + collection.remote).distinctBy { it.key },
        ))
    }

    fun setCrossfade(s: Int) = update(settings.copy(crossfade = s.coerceIn(0, 12)))

    /** What a sync carries, as one number (history aside): the phone is told to sync when it changes. */
    fun linkFingerprint(): Int = listOf(collection, meta, settings.picture, sharedSettings(), settings.pinned, settings.searches, settings.picks, mixes, names, deviceProblems.let { ProblemLog.mark() }).hashCode()

    /** The settings both apps share ([LinkSync.SETTINGS]) as text; "server" only when logged in, so a missing one never logs the phone out. */
    fun sharedSettings(): Map<String, String> = settings.let { s ->
        listOfNotNull(
            "accent" to s.accent.toString(), "crossfade" to s.crossfade.toString(), "normalize" to s.normalize.toString(),
            "albumGain" to s.albumGain.toString(), "eq" to s.eq.joinToString(","), "eqPreset" to s.eqPreset, "lyricsScale" to s.lyricsScale.toString(),
            "playlistOrder" to s.playlistOrder, "autoplay" to s.autoplay.toString(), "releaseAlerts" to s.releaseAlerts.toString(),
            "apple" to s.apple.toString(), "listenBrainz" to s.listenBrainz.toString(), "kbps" to s.kbps.toString(),
            "heartTo" to HeartTo.text(s.heartTo), "serverPage" to s.serverPage,
            s.server?.let { "server" to org.json.JSONObject().put("url", it.url).put("user", it.user).put("salt", it.salt).put("token", it.token).toString() },
        ).toMap()
    }

    /** Settings from the phone (anything unreadable stays as it is; no "server": logged out); the player follows them (see Main). */
    private fun applyShared(m: Map<String, String>) {
        val s = settings
        fun bool(k: String, now: Boolean) = m[k]?.toBooleanStrictOrNull() ?: now
        val server = when (val v = m["server"].orEmpty()) {
            "" -> null
            else -> runCatching { org.json.JSONObject(v).let { Subsonic.Config(it.getString("url"), it.getString("user"), it.getString("salt"), it.getString("token")) } }
                .getOrNull()?.takeIf { it.url.isNotBlank() && it.token.isNotBlank() } ?: s.server
        }
        val next = s.copy(
            accent = m["accent"]?.toLongOrNull() ?: s.accent, crossfade = m["crossfade"]?.toIntOrNull()?.coerceIn(0, 12) ?: s.crossfade,
            normalize = bool("normalize", s.normalize), albumGain = bool("albumGain", s.albumGain),
            eq = m["eq"]?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 10 } ?: s.eq,
            eqPreset = m["eqPreset"]?.takeIf { it.isNotBlank() } ?: s.eqPreset,
            lyricsScale = m["lyricsScale"]?.toFloatOrNull()?.coerceIn(0.6f, 1.8f) ?: s.lyricsScale,
            playlistOrder = m["playlistOrder"]?.takeIf { it.isNotBlank() } ?: s.playlistOrder,
            autoplay = bool("autoplay", s.autoplay), releaseAlerts = bool("releaseAlerts", s.releaseAlerts),
            apple = bool("apple", s.apple), listenBrainz = bool("listenBrainz", s.listenBrainz),
            kbps = m["kbps"]?.toIntOrNull()?.coerceAtLeast(0) ?: s.kbps, server = server,
            heartTo = m["heartTo"]?.let(HeartTo::parse) ?: s.heartTo, serverPage = m["serverPage"] ?: s.serverPage,
        )
        if (next == s) return
        update(next)
        accentState.value = androidx.compose.ui.graphics.Color(next.accent.toInt())
        if (next.server != s.server) {
            serverSongs = emptyList(); serverPlaylists = emptyList(); Loudness.server = emptyMap()
            Store.saveServerSongs(emptyList()); Store.saveServerPlaylists(emptyList())
            sync() // the new server's songs (nothing when it was removed)
        }
    }

    /** Your files and server songs with their own tags (no edits). */
    val rawTracks: List<Track> get() = serverTracks + protonTracks + local

    /** Your collection as the phone can read it ([foreign]: the edits agreed last time; only a restore here removes one). */
    fun linkSnapshot(foreign: Map<String, LinkSync.Edit>, known: MutableMap<String, LinkSync.Song>): LinkSync.Snapshot {
        val c = collection
        val lib = LinkSync.Library(byId.values.toList(), rawTracks, c.remote.associateBy { it.key }, known, hiddenCopies)
        return LinkSync.Snapshot(
            // This PC's own Drive copy of a song Onda Server has goes as the server's: the phone knows that one (by id), not this PC's.
            playlists = c.playlists.map { p -> LinkSync.Playlist(p.id, p.name, p.description, p.trackIds.map { serverCopyOf[it] ?: it }.mapNotNull(lib::song), p.cover?.let(::coverHash), p.folder) },
            folders = c.folders.map { LinkSync.Folder(it.id, it.name) },
            liked = c.liked.map { serverCopyOf[it] ?: it }.mapNotNull(lib::song),
            want = c.want, catalog = c.remote, followed = c.followed, albums = c.albums,
            notInterested = c.hidden.filter { Source.of(it) != null }, blocked = c.blocked, ai = c.ai,
            plays = plays.map { it.copy(key = it.key.takeIf { k -> Source.of(k) != null }.orEmpty()) },
            edits = Overrides.forSync(rawTracks, foreign),
            picture = settings.picture?.let(::coverHash).orEmpty(),
            pins = settings.pinned,
            hidden = c.hidden.filter { Source.of(it) == null }.mapNotNull(lib::song),
            searches = settings.searches,
            settings = sharedSettings(),
            lyrics = settings.picks.mapNotNull { (id, v) -> lib.songId(id)?.let { it to LinkSync.Lyric(v.first, v.second) } }.toMap(),
            added = addedAt.mapNotNull { (id, t) -> lib.songId(id)?.let { it to t } }.toMap(),
            mixes = mixes.values.map { LinkSync.Mix(it.kind.name, it.period, it.tracks) },
            restores = Overrides.restoresForSync(rawTracks),
            names = Overrides.names.value,
            loud = Loudness.forSync(local),
            // Your Proton Drive songs, for the phone to list and play through this PC.
            proton = protonLibrary.take(20_000).map { LinkSync.Song(null, it.title, it.artist, it.album, it.durationMs) },
        ).also { known += lib.learned }
    }

    /** The merged collection from the phone; returns the edits for songs that aren't on this PC. */
    fun applyLink(s: LinkSync.Snapshot, known: MutableMap<String, LinkSync.Song>): Map<String, LinkSync.Edit> {
        val raw = rawTracks
        val foreign = Overrides.fromSync(raw, s.edits)
        // Songs are found by the details shown after the edits above.
        val shown = Overrides.apply(raw, Overrides.meta.value)
        val lib = LinkSync.Library(shown, raw, emptyMap(), own = hiddenCopies)
        val c = collection
        Link.keepLists(linkSnapshot(emptyMap(), HashMap(known)), s)
        s.loud?.let { Loudness.fromSync(it, local, serverTracks) }
        s.problems?.let { p -> ProblemLog.take(p).let { if (it > problemsSeen) seeProblems(it) } }
        val covers = coverFiles()
        change(c.copy(
            playlists = s.playlists.map { p -> Store.Playlist(p.id, p.name, p.songs.map(lib::id).distinct(), p.description, p.cover?.let { covers[it] }, p.folder) },
            folders = s.folders.map { Store.Folder(it.id, it.name) },
            liked = s.liked.map(lib::id).distinct(),
            want = s.want, remote = (s.catalog + c.remote).distinctBy { it.key }, followed = s.followed, albums = s.albums,
            hidden = (s.hidden?.map(lib::id) ?: c.hidden.filter { Source.of(it) == null }) + s.notInterested, blocked = s.blocked, ai = s.ai,
        ))
        s.settings?.let(::applyShared)
        update(settings.copy(
            pinned = s.pins ?: settings.pinned,
            searches = s.searches ?: settings.searches,
            // Picks for songs that aren't here stay; the rest are as agreed (one put back on either side is gone).
            picks = s.lyrics?.let { m ->
                settings.picks.filterKeys { lib.songId(it) == null } + m.mapNotNull { (k, l) -> lib.local(k)?.let { it to (l.id to l.shiftMs) } }
            } ?: settings.picks,
        ))
        s.added?.let { m ->
            val seen = firstSeen + m.mapNotNull { (k, t) -> lib.local(k)?.let { it to t } }.filter { (id, t) -> t > 0 && t < (firstSeen[id] ?: Long.MAX_VALUE) }
            if (seen != firstSeen) { firstSeen = seen; Store.saveFirstSeen(seen) }
        }
        s.mixes?.let { list ->
            val got = list.mapNotNull { m -> Discovery.Kind.entries.firstOrNull { it.name == m.kind }?.let { it to Discover.Mix(it, m.period, m.tracks) } }.toMap()
            if (got.any { (k, m) -> mixes[k] != m }) { mixes = mixes + got; Store.saveMixes(mixes) }
        }
        plays = s.plays.map { p -> p.copy(key = p.key.ifEmpty { lib.id(LinkSync.Song(null, p.title, p.artist)) }) }.takeLast(LinkSync.MAX_PLAYS)
        Store.savePlays(plays)
        known += lib.learned
        // Your profile picture as agreed: the phone's (it sent it just before), or none.
        val mine = settings.picture?.let(::coverHash).orEmpty()
        when {
            s.picture == "" && settings.picture != null -> setPicture(null as java.io.File?)
            !s.picture.isNullOrEmpty() && s.picture != mine -> covers[s.picture]?.let { f -> runCatching { java.io.File(f).readBytes() }.getOrNull() }?.let(::setPicture)
        }
        return foreign
    }

    /* ---------- Folders ---------- */

    fun addFolder(path: String) {
        if (path in settings.folders) return
        update(settings.copy(folders = settings.folders + path)); rescan()
    }

    fun removeFolder(path: String) { update(settings.copy(folders = settings.folders - path)); rescan() }

    fun rescan() {
        if (scanning) return
        scope.launch { rescanNow() }
    }

    /** Reads your folders again (only changed files are opened); waits for a scan already running. */
    suspend fun rescanNow() {
        while (scanning) kotlinx.coroutines.delay(100)
        scanning = true
        try {
            val found = withContext(Dispatchers.IO) { Scanner.scan(settings.folders, localCache).also(Store::saveLocal) }
            localCache = found
            local = found.values.map { it.second }
            // Edits on songs whose file moved (a folder renamed or moved) follow them by file name.
            Overrides.relink(local)
        } finally {
            scanning = false
        }
        afterLibraryChange()
    }

    fun launch(block: suspend CoroutineScope.() -> Unit) = scope.launch(block = block)

    /** Spotify import: songs into the playlist of that name (made if needed), plus likes, Want to listen and history. */
    fun importSpotify(lists: List<Pair<String, List<String>>>, catalog: List<RemoteTrack>, liked: List<String>,
                      want: List<RemoteTrack>, newPlays: List<Discovery.Play>) {
        var c = collection.copy(remote = (collection.remote + catalog.map { it.copy(preview = null) }).distinctBy { it.key })
        for ((name, ids) in lists) {
            val pl = c.playlists.firstOrNull { it.name == name }
            c = if (pl == null) c.copy(playlists = c.playlists + Store.Playlist(UUID.randomUUID().toString(), name, ids.distinct()))
            else c.copy(playlists = c.playlists.map { if (it.id == pl.id) it.copy(trackIds = (it.trackIds + ids).distinct()) else it })
        }
        c = c.copy(liked = liked.filterNot { it in c.liked }.distinct() + c.liked,
            want = c.want + want.filterNot { w -> c.want.any { it.key == w.key } }.distinctBy { it.key })
        change(c)
        plays = (plays + newPlays).distinctBy { Triple(it.artist, it.title, it.atMs / 60_000) }.sortedBy { it.atMs }.takeLast(3000)
        Store.savePlays(plays)
    }

    /** A file was renamed or a server song downloaded: likes, playlists, history and matches move to the new id. */
    fun migrateIds(moved: Map<String, String>) {
        if (moved.isEmpty()) return
        fun m(id: String) = moved[id] ?: id
        change(collection.copy(liked = collection.liked.map(::m).distinct(),
            playlists = collection.playlists.map { it.copy(trackIds = it.trackIds.map(::m)) }))
        // A file's id is its file URI, so a moved song plays from its new place.
        recent = recent.map { i -> moved[i.id]?.let { i.copy(id = it, uri = it) } ?: i }.distinctBy { it.id }; Store.saveRecent(recent)
        plays = plays.map { it.copy(key = m(it.key)) }; Store.savePlays(plays)
        Overrides.migrateIds(moved)
        // A renamed song isn't new; its old id stays until its copy has the new name too (tidyCopies, if this rename can't reach it).
        readCopied().let { c -> if (c.any { it in moved }) writeCopied(c + c.mapNotNull { moved[it] }) }
        renameCopies(moved)
    }

    /**
     * Renames files: yours ([at] now) or the phone's renames ([at] their date). Recorded, so the other device names its copy the
     * same (the newest rename wins); playlists, likes, history and the copy in the copy folder follow ([migrateIds]).
     */
    suspend fun renameFiles(plan: List<FileNames.Rename>, at: (FileNames.Rename) -> Long = { System.currentTimeMillis() }): Renames.Result {
        renaming = Progress(0, plan.size)
        renameNote = null
        try {
            val (own, rest) = plan.partition { it.id.startsWith(Proton.PREFIX) }
            val (drive, files) = rest.partition { it.id.startsWith(Navidrome.PREFIX) }
            val raw = local.associateBy { it.id } // own tags, before the rescan gives the files their new ids
            val r = withContext(Dispatchers.IO) { Renames.apply(files) }
            renaming = renaming?.let { it.copy(finished = it.finished + r.moved.keys) }
            Overrides.knowNames(files.filter { it.id in r.moved }.mapNotNull { p -> raw[p.id]?.let { LinkSync.nameOf(it, p.to, at(p)) } }.toMap())
            if (files.isNotEmpty()) { rescanNow(); migrateIds(r.moved) }
            progress(files.size)
            // Onda Server renames these in your Proton Drive; a renamed song keeps its id there. 0.1.5 and newer take them all at
            // once and carry on by themselves (a few seconds each); older ones one by one while Onda waits.
            val cfg = settings.server
            val later = canRenameLater
            val sent = ArrayList<FileNames.Rename>()
            if (cfg != null && later && canSendLists) { // 0.1.7: a few lists instead of a request per file
                val notTaken = withContext(Dispatchers.IO) {
                    DriveLists.send(cfg, "ondaRename", drive.map { org.json.JSONObject().put("id", it.id.removePrefix(Navidrome.PREFIX)).put("name", it.to) })
                }.map { Navidrome.PREFIX + it }.toSet()
                sent += drive.filter { it.id !in notTaken }
                progress(drive.size, onServer = sent.size)
            } else if (cfg != null) for (p in drive) {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { Subsonic.unwrap(Http.get(Subsonic.renameUrl(cfg, p.id.removePrefix(Navidrome.PREFIX), p.to, later), readTimeoutMs = if (later) 30_000 else 120_000)) }.isSuccess
                }
                if (ok) sent += p
                progress(1, onServer = if (later) sent.size else 0)
            }
            val sentIds = sent.map { it.id }
            val stuck = if (later && sent.isNotEmpty() && cfg != null)
                waitForQueue(cfg, { it.renaming }, onScan = { st ->
                    renaming = renaming?.let { it.copy(finished = it.finished + Subsonic.finished(sentIds, st.renamingIds, Navidrome.PREFIX)) }
                }) { n -> renaming = renaming?.copy(onServer = n) } else null
            val listed = drive.isEmpty() || syncAndWait()
            val left = renaming?.onServer ?: 0
            // Which Drive files have their new name, as the server's list shows them now; those still queued there aren't failures.
            val inDrive = if (listed) Subsonic.renamed(serverSongs, Navidrome.PREFIX, sent) else emptyList()
            val refused = drive.filterNot { it in sent } + if (listed && left == 0) sent.filterNot { it in inDrive } else emptyList()
            renameNote = when {
                left > 0 -> "Onda Server still renames $left in your Drive" + (stuck?.let { " once this is solved: $it" } ?: ", also when Onda is closed.")
                !listed -> "Your server's list couldn't be read again to show the Drive renames: press Sync now."
                else -> null
            }
            // Drive songs only this PC's own sign-in lists (no Onda Server for them): its tool renames them, ids stay.
            val renamedHere = renameOwnDrive(own)
            val done = inDrive + renamedHere
            val failedNames = r.failed + (refused + own.filterNot { it in renamedHere }).map { it.from }
            noteFailures("Renaming files", failedNames, stuck)
            return Renames.Result(r.moved + done.associate { it.id to it.id }, failedNames, r.undo + done.map { FileNames.Rename(it.id, it.to, it.from) })
        } finally {
            renaming = null
        }
    }

    /**
     * "Rename files" or "Write your edits into the files" while it runs: [done] of [total] handled here; Onda Server still has [onServer]
     * to do. The page shows it when you come back.
     */
    data class Progress(val done: Int, val total: Int, val onServer: Int = 0, val finished: Set<String> = emptySet())
    var renaming by mutableStateOf<Progress?>(null); private set
    /** What the last "Rename files" did, for the page when you come back; [renameNote]: what Onda Server still does. */
    var renamed by mutableStateOf<Renames.Result?>(null)
    var renameNote by mutableStateOf<String?>(null); private set
    internal var serverPollMs = 5_000L

    private fun progress(more: Int, onServer: Int = 0) { renaming = renaming?.let { it.copy(done = it.done + more, onServer = onServer) } }

    /** Lists the server's songs again and waits for it (after a sync already running, which may list the old state); false if it couldn't. */
    private suspend fun syncAndWait(): Boolean {
        while (syncing) delay(200)
        sync()
        while (syncing) delay(200)
        return serverNote == null
    }

    /**
     * Asks Onda Server how many of a queue are left ([left]) until none are, telling [onLeft] each count; gives up after [maxMs]. Returns
     * the server's problem when the queue stood still for a minute with one (Proton signed out: it carries on once connected again).
     */
    private suspend fun waitForQueue(cfg: Subsonic.Config, left: (Subsonic.Scan) -> Int, maxMs: Long = 12 * 3_600_000L,
                                     onScan: (Subsonic.Scan) -> Unit = {}, onLeft: (Int) -> Unit): String? {
        var waited = 0L
        var before = -1
        var still = 0L
        while (waited < maxMs) {
            delay(serverPollMs); waited += serverPollMs
            val st = serverStatus(cfg) ?: continue // out of reach for a moment: it carries on there
            val n = left(st)
            onScan(st)
            onLeft(n)
            if (n == 0) return null
            still = if (st.problem != null && n == before) still + serverPollMs else 0
            if (still >= maxOf(60_000L, serverPollMs * 3)) return st.problem
            before = n
        }
        return null
    }

    /** "Identify songs by their sound" while Onda Server listens; [identifyNote]: how the last round went. */
    var identifying by mutableStateOf<Progress?>(null); private set
    var identifyNote by mutableStateOf<String?>(null); private set
    /** Onda Server keeps an AcoustID key; null: not known yet, or a server before 0.1.11 (which can't stop a round either). */
    var acoustidKey by mutableStateOf<Boolean?>(null); private set

    /** Your Drive songs for "Identify by sound": those to send, and how far AcoustID got ([Subsonic.IdentifyView]). */
    val identifyView: Subsonic.IdentifyView get() =
        Subsonic.identifyView(if (serverIsOnda) serverSongs else emptyList(), settings.server?.user.orEmpty(), Overrides.meta.value.keys, Navidrome.PREFIX)

    /** AcoustID's answers that differ from what Onda shows. */
    val identified: List<io.github.realkhfan.onda.core.SpotifyImport.Details> get() = Subsonic.identified(library, serverSongs, Navidrome.PREFIX)

    /** Onda Server fingerprints [ids] and asks AcoustID which recordings they are, with your [key] (kept there; blank: its own). */
    fun identify(ids: List<String>, key: String) {
        val cfg = settings.server ?: return
        if (identifying != null || ids.isEmpty()) return
        identifying = Progress(0, ids.size, ids.size)
        identifyNote = null
        launch {
            try {
                val refused = withContext(Dispatchers.IO) { DriveLists.identify(cfg, ids.map { it.removePrefix(Navidrome.PREFIX) }, key.trim().ifEmpty { null }) }
                if (refused != null) { identifyNote = refused; return@launch }
                if (acoustidKey != null) acoustidKey = true // taken, so the server has one now
                followIdentify(cfg)
            } finally { identifying = null }
        }
    }

    /** "Not right": AcoustID's answers for [ids] are dropped, so they aren't offered again. */
    fun forgetIdentified(ids: List<String>) {
        val cfg = settings.server ?: return
        launch { withContext(Dispatchers.IO) { DriveLists.identify(cfg, ids.map { it.removePrefix(Navidrome.PREFIX) }, null, forget = true) }; syncAndWait() }
    }

    /** Ends the round on the server (0.1.11): songs not told yet stay as they are. */
    fun stopIdentify() {
        val cfg = settings.server ?: return
        identifyStopped = true
        launch { withContext(Dispatchers.IO) { DriveLists.identify(cfg, emptyList(), null, stop = true) } }
    }
    private var identifyStopped = false

    /** How often the song list is read again while the server listens, so answers show as they come. */
    internal var identifyRefreshMs = 120_000L

    private suspend fun followIdentify(cfg: Subsonic.Config) {
        var listed = System.currentTimeMillis()
        val stuck = waitForQueue(cfg, { it.identifying }) { n ->
            identifying = identifying?.copy(onServer = n)
            if (System.currentTimeMillis() - listed >= identifyRefreshMs) { listed = System.currentTimeMillis(); sync() }
        }
        val st = serverStatus(cfg)
        syncAndWait()
        identifyNote = Subsonic.identifyDone(identifying?.onServer ?: 0, st?.identifyProblem ?: stuck, st?.identifyFailed ?: 0, identifyStopped)
        identifyStopped = false
    }

    /** Shows renames and writes Onda Server still works through (from the phone, or before Onda was closed) until they're done. */
    fun watchServerQueues() {
        val cfg = settings.server ?: return
        launch {
            val st = serverStatus(cfg) ?: return@launch
            acoustidKey = st.acoustidKey
            if (canRenameLater && st.renaming > 0 && renaming == null) launch {
                renaming = Progress(st.renaming, st.renaming, st.renaming)
                try {
                    val stuck = waitForQueue(cfg, { it.renaming }) { n -> renaming = renaming?.copy(onServer = n) }
                    syncAndWait()
                    renameNote = renaming?.onServer?.takeIf { it > 0 }?.let { "Onda Server still renames $it in your Drive" + (stuck?.let { p -> " once this is solved: $p" } ?: ".") }
                } finally { renaming = null }
            }
            if (canSendLists && st.identifying > 0 && identifying == null) launch {
                identifying = Progress(st.identifying, st.identifying, st.identifying)
                try { followIdentify(cfg) } finally { identifying = null }
            }
            if (canWriteTags && st.writing > 0 && writing == null) launch {
                writing = Progress(st.writing, st.writing, st.writing)
                try {
                    val stuck = waitForQueue(cfg, { it.writing }) { n -> writing = writing?.copy(onServer = n) }
                    syncAndWait()
                    writeNote = writing?.onServer?.takeIf { it > 0 }?.let { stillWriting(it, stuck) }
                } finally { writing = null }
            }
        }
    }

    private suspend fun serverStatus(cfg: Subsonic.Config): Subsonic.Scan? = withContext(Dispatchers.IO) {
        runCatching { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getScanStatus"), readTimeoutMs = 30_000))) }.getOrNull()
    }?.also { st -> if (st.problemAt > (serverProblems.firstOrNull()?.at ?: 0L)) loadProblems() } // a new one came meanwhile

    private suspend fun renameOwnDrive(plan: List<FileNames.Rename>): List<FileNames.Rename> {
        val cli = protonCli ?: return emptyList()
        if (plan.isEmpty()) return emptyList()
        val byId = proton.songs.associateBy { Proton.PREFIX + it.uid }
        val renamed = HashMap<String, Proton.Song>()
        withContext(Dispatchers.IO) {
            for (p in plan) byId[p.id]?.let { s -> runCatching { Proton.rename(cli, s, p.to) }.getOrNull()?.let { renamed[s.uid] = it } }
        }
        if (renamed.isNotEmpty()) saveProton(proton.copy(songs = proton.songs.map { renamed[it.uid] ?: it }))
        return plan.filter { p -> renamed.keys.any { Proton.PREFIX + it == p.id } }
    }

    /** Your own songs as Onda shows them, each once: files here, Onda Server's and this PC's own Proton Drive songs. */
    val ownSongs: List<Track> get() = Overrides.apply(local + serverTracks + protonOnlyHere, meta).distinctBy { it.id }

    /** What plays of a server song: its original file ("FLAC · 900 kbps"), or what Navidrome converts it to. */
    fun serverQuality(id: String): String? = serverSongs.firstOrNull { Navidrome.PREFIX + it.id == id }?.let { s ->
        if (settings.kbps > 0 && !serverIsOnda) "MP3 · ${settings.kbps} kbps" else s.quality
    }

    /**
     * Songs whose edited details aren't in their files yet, for "Write details into files": your files here, and Onda Server's songs in
     * your own Drive (0.1.4 and newer).
     */
    val toWrite: List<io.github.realkhfan.onda.core.SpotifyImport.Details> get() {
        val drive = settings.server?.takeIf { canWriteTags }?.let { Subsonic.driveFiles(serverTracks, serverSongs, it.user, Navidrome.PREFIX) }.orEmpty()
        // A cover counts until the file holds it: the server's list says so for Drive songs, this PC remembers what it wrote into yours.
        val held = serverSongs.associate { Navidrome.PREFIX + it.id to it.coverFrom }
        return Overrides.toWrite(local.filter { it.id.startsWith("file:") } + drive, Overrides.meta.value) { t ->  // the newest edits, also right after one
            if (t.id.startsWith(Navidrome.PREFIX)) held[t.id] else Overrides.writtenCover(t.id)
        }
    }

    /** [drive]: Proton Drive files whose new details Onda Server's list shows; [failed]: titles that kept their details. */
    class Written(val files: Int, val drive: Int, val failed: List<String>)
    var writing by mutableStateOf<Progress?>(null); private set
    /** What the last "Write your edits into the files" did, for the page when you come back; [writeNote]: what Onda Server still does. */
    var written by mutableStateOf<Written?>(null)
    var writeNote by mutableStateOf<String?>(null); private set

    private fun stillWriting(left: Int, problem: String?) =
        "Onda Server still writes $left ${if (left == 1) "file" else "files"} in your Drive" + (problem?.let { " once this is solved: $it" } ?: ", also when Onda is closed.")

    /**
     * Writes the details into the files: yours here at once (their copy in the copy folder too, so your backup gets them), Drive songs
     * through Onda Server, which takes them all at once and writes them one after another (each downloaded and uploaded as a new
     * revision, so hundreds take hours) while Onda shows how far it is.
     */
    suspend fun writeTags(changes: List<io.github.realkhfan.onda.core.SpotifyImport.Details>): Written {
        writing = Progress(0, changes.size)
        writeNote = null
        Overrides.rememberKeys(changes.map { it.from }) // the phone's copies keep these tags until the new files reach them
        try {
            val (drive, files) = changes.partition { it.from.id.startsWith(Navidrome.PREFIX) }
            val dir = settings.copyDir?.let { java.io.File(it).absoluteFile }
            val roots = settings.folders.map { java.io.File(it).absoluteFile }
            val failed = ArrayList<String>()
            val why = java.util.Collections.synchronizedList(ArrayList<String>())
            var here = 0
            for (c in files) {
                val ok = withContext(Dispatchers.IO) {
                    val f = runCatching { java.io.File(java.net.URI(c.from.id)) }.getOrNull()
                    val picture = c.cover?.let(DriveLists::picture)
                    if (f == null || !TagWriter.write(f, c.title, c.artist, c.album, picture) { why += "“${c.from.title}”: $it" }) return@withContext false
                    if (picture != null) Overrides.coverWritten(c.from.id, c.cover!!)
                    dir?.let { copyOf(f.absoluteFile, roots, it) }?.takeIf { it.isFile }?.let { copy ->
                        // Whole first, then in its place, as the copy folder always does: a backup never sees half a song.
                        val part = java.io.File(copy.parentFile, ".${copy.name}.part")
                        runCatching {
                            java.nio.file.Files.copy(f.toPath(), part.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                            java.nio.file.Files.move(part.toPath(), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        }.onFailure { part.delete() }
                    }
                    true
                }
                if (ok) here++ else failed += c.from.title
                writing = writing?.let { it.copy(done = it.done + 1, finished = if (ok) it.finished + c.from.id else it.finished) }
            }
            if (here > 0) rescanNow()
            val cfg = settings.server
            val sent = ArrayList<io.github.realkhfan.onda.core.SpotifyImport.Details>()
            if (drive.isNotEmpty()) loadProblems()
            val noted = serverProblems.maxOfOrNull { it.at } ?: 0L
            if (cfg != null && canSendLists) { // 0.1.7: a few lists (covers first) instead of a request per file
                val notTaken = withContext(Dispatchers.IO) {
                    DriveLists.send(cfg, "ondaWriteTags", DriveLists.writeItems(cfg, drive, Navidrome.PREFIX) { why += it }, why = { why += it })
                }.map { Navidrome.PREFIX + it }.toSet()
                sent += drive.filter { it.from.id !in notTaken }
                writing = writing?.let { it.copy(done = it.done + drive.size, onServer = sent.size) }
            } else if (cfg != null) for (c in drive) {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { Subsonic.unwrap(Http.get(Subsonic.writeTagsUrl(cfg, c.from.id.removePrefix(Navidrome.PREFIX), c.title, c.artist, c.album), readTimeoutMs = 30_000)) }.isSuccess
                }
                if (ok) sent += c
                writing = writing?.let { it.copy(done = it.done + 1, onServer = sent.size) }
            }
            val sentIds = sent.map { it.from.id }
            val stuck = if (sent.isNotEmpty() && cfg != null) waitForQueue(cfg, { it.writing }, onScan = { st ->
                writing = writing?.let { it.copy(finished = it.finished + Subsonic.finished(sentIds, st.writingIds, Navidrome.PREFIX)) }
            }) { n -> writing = writing?.copy(onServer = n) } else null
            val listed = drive.isEmpty() || syncAndWait()
            val left = writing?.onServer ?: 0
            // What the server's list shows now: a file it couldn't write keeps its old details (and shows up again to try once more).
            val inDrive = if (listed) Subsonic.written(serverSongs, Navidrome.PREFIX, sent) else emptyList()
            val refused = drive.filterNot { it in sent } + if (listed && left == 0) sent.filterNot { it in inDrive } else emptyList()
            // Why, in the server's words (0.1.19 says it for every way a write can go wrong).
            if (refused.isNotEmpty() && loadProblems()) why += Subsonic.writeReasons(serverProblems, noted)
            writeNote = when {
                left > 0 -> stillWriting(left, stuck)
                !listed -> "Your server's list couldn't be read again to show what was written: press Sync now."
                why.isNotEmpty() -> why.take(5).joinToString("\n") + if (why.size > 5) "\n…and ${why.size - 5} more (Settings → Freeze or crash report)" else ""
                else -> null
            }
            noteFailures("Writing your edits", failed + refused.map { it.from.title }, stuck, why)
            return Written(here, inDrive.size, failed + refused.map { it.from.title })
        } finally {
            writing = null
        }
    }

    /** A rename or write that left files out goes into the freeze or crash report, with which ones and why the server stopped. */
    private fun noteFailures(what: String, failed: List<String>, stuck: String?, why: List<String> = emptyList()) {
        if (failed.isNotEmpty()) Report.event("$what: ${failed.size} not done: " + failed.take(40).joinToString(", ") { "“$it”" } +
            (if (failed.size > 40) " and ${failed.size - 40} more" else ""))
        why.take(40).forEach { Report.event("$what: $it") }
        stuck?.let { Report.event("$what: Onda Server stopped: $it") }
        val where = if (what.startsWith("Writing")) "write" else "rename"
        if (failed.isNotEmpty()) ProblemLog.note(where, failed.size.let { n -> val files = if (n == 1) "file" else "files"
            if (where == "write") "Your edits couldn't be written into $n $files" else "$n $files couldn't be renamed" }, (failed.map { "“$it”" } + why).joinToString("\n"))
        stuck?.let { ProblemLog.note(where, "$what: Onda Server stopped: $it") }
    }

    /** Drive songs only this PC's own sign-in lists (with your edits), as files "Rename files" can name: a folder of their own per Drive folder. */
    val ownDriveFiles: List<Track> get() = proton.songs.associateBy { Proton.PREFIX + it.uid }.let { songs ->
        Overrides.apply(protonOnlyHere, meta).mapNotNull { t -> songs[t.id]?.let { s -> t.copy(folderName = "proton:" + s.path.substringBeforeLast('/')) } }
    }

    /** Onda Server songs in your own Proton Drive (with your edits), as files "Rename files" can name. */
    val driveFiles: List<Track> get() = settings.server?.takeIf { canScanAndRename }
        ?.let { Subsonic.driveFiles(Overrides.apply(serverTracks, meta), serverSongs, it.user, Navidrome.PREFIX) }.orEmpty()

    /** Renames made on the phone: the same song here gets the same name (the newest rename of a song wins). */
    fun adoptNames(names: Map<String, LinkSync.Name>) {
        val plan = LinkSync.renamesFor(names, Overrides.names.value, local)
        if (plan.isEmpty()) return
        val dates = plan.associate { (r, n) -> r.id to n.at }
        launch { renameFiles(plan.map { it.first }) { dates.getValue(it.id) } }
    }

    /** Where a song of yours is copied to in the copy folder [dir]: the same place as below its music folder. */
    private fun copyOf(f: java.io.File, roots: List<java.io.File>, dir: java.io.File) =
        java.io.File(dir, roots.firstOrNull { f.startsWith(it) }?.let { f.relativeTo(it).path } ?: f.name)

    /** Renamed files: their copies in the copy folder get the same name, in place (your backup sees a rename, not a new song). */
    private fun renameCopies(moved: Map<String, String>) {
        val dir = settings.copyDir?.let { java.io.File(it).absoluteFile } ?: return
        val roots = settings.folders.map { java.io.File(it).absoluteFile }
        val files = moved.filter { (a, b) -> a.startsWith("file:") && b.startsWith("file:") }
        if (files.isEmpty()) return
        // Off the UI thread: a share whose server is off can take seconds to answer.
        scope.launch(Dispatchers.IO) {
            for ((a, b) in files) runCatching {
                moveCopy(copyOf(java.io.File(java.net.URI(a)).absoluteFile, roots, dir), copyOf(java.io.File(java.net.URI(b)).absoluteFile, roots, dir))
            }
        }
    }

    /**
     * Gives a copy its song's new name in place. When the song is already there under that name (copied anew meanwhile), the
     * old copy goes, but only if it's byte for byte the same: a backup mirroring the folder then holds the song once.
     */
    private fun moveCopy(old: java.io.File, new: java.io.File): Boolean {
        if (!old.isFile || old == new) return false
        val a = old.toPath(); val b = new.toPath()
        return when {
            !new.exists() -> { new.parentFile.mkdirs(); java.nio.file.Files.move(a, b); true }
            // The same file (a share that ignores case and only the case changed): through a temporary name, never deleted.
            java.nio.file.Files.isSameFile(a, b) -> { val t = java.io.File(old.parentFile, ".${old.name}.renaming").toPath(); java.nio.file.Files.move(a, t); java.nio.file.Files.move(t, b); true }
            java.nio.file.Files.mismatch(a, b) == -1L -> old.delete()
            else -> false
        }
    }

    /**
     * Copies whose song is gone from where it was: renamed in Onda while the copy folder couldn't be reached, renamed in another
     * app, or copied again under its new name before. The song with the same size and file date (a rename keeps both) is the one
     * it became, if exactly one fits; its copy then has one name ([moveCopy]). A song deleted here keeps its copy.
     */
    private fun tidyCopies(done: MutableSet<String>, songs: List<String>, roots: List<java.io.File>, fromPhone: java.io.File?, dir: java.io.File) {
        val gone = done.filter { it.startsWith("file:") }.map { it to java.io.File(java.net.URI(it)).absoluteFile }.filter { !it.second.exists() }
        if (gone.isEmpty()) return
        val here by lazy {
            songs.map { it to java.io.File(java.net.URI(it)).absoluteFile }
                .filter { (_, f) -> f.isFile && !f.startsWith(dir) && (fromPhone == null || !f.startsWith(fromPhone)) }.groupBy { it.second.length() }
        }
        for ((id, f) in gone) runCatching {
            val old = copyOf(f, roots, dir)
            if (!old.isFile) {
                if (roots.firstOrNull { f.startsWith(it) }?.isDirectory == true) done -= id // nothing left of it (a drive that's away keeps its songs)
                return@runCatching
            }
            val (newId, song) = here[old.length()].orEmpty()
                .filter { (_, g) -> kotlin.math.abs(g.lastModified() - old.lastModified()) <= 2000 && copyOf(g, roots, dir) != old }
                .singleOrNull() ?: return@runCatching
            if (moveCopy(old, copyOf(song, roots, dir))) { done -= id; done += newId }
        }
    }

    /* ---------- Copy new songs to a folder ---------- */

    /** Songs already copied, or already here when you turned it on: each new song is copied once. */
    private val copiedFile = java.io.File(Store.data, "copied.json")
    private fun readCopied(): MutableSet<String> = runCatching {
        org.json.JSONArray(copiedFile.readText()).let { a -> (0 until a.length()).mapTo(HashSet()) { a.getString(it) } }
    }.getOrDefault(HashSet())
    private fun writeCopied(ids: Set<String>) = runCatching {
        java.io.File(Store.data, "copied.json.tmp").apply { writeText(org.json.JSONArray(ids).toString()) }.renameTo(copiedFile)
    }
    private fun localFiles() = local.map { it.id }.filter { it.startsWith("file:") }

    /** How far the copy is, or what the last one did. */
    var copyNote by mutableStateOf<String?>(null); private set
    private var copying = false

    /** [everything]: also the songs already here (those not in the folder yet); otherwise only songs added from now on. */
    fun setCopyDir(dir: String?, everything: Boolean = false) {
        if (dir != null) writeCopied(if (everything) emptySet() else localFiles().toSet())
        copyNote = null
        update(settings.copy(copyDir = dir))
        if (dir != null) launch { copyNewSongs() }
    }

    /**
     * Copies the songs added since last time into the chosen folder, at the same place as below your music folder
     * (Artist/Album/…), so your own backup can take them to your phone. Nothing there is deleted or replaced.
     */
    suspend fun copyNewSongs() {
        val dir = settings.copyDir?.let { java.io.File(it).absoluteFile } ?: return
        if (copying) return
        if (scanning) { copyNote = "Waiting for the music scan to finish; Onda checks again in 30 minutes."; return }
        // Off the UI thread: a share whose server is off can take seconds to answer.
        if (!withContext(Dispatchers.IO) { dir.isDirectory }) { copyNote = "The folder isn't there right now (a drive or share not connected?). Onda tries again in 30 minutes."; return }
        copying = true
        try {
            val done = withContext(Dispatchers.IO) { readCopied() }
            val roots = settings.folders.map { java.io.File(it).absoluteFile }
            val fromPhone = Downloads.target(this)?.let { java.io.File(it, "Onda from phone").absoluteFile }
            val songs = localFiles()
            withContext(Dispatchers.IO) { tidyCopies(done, songs, roots, fromPhone, dir) }
            val todo = songs.filter { it !in done }
            var copied = 0; var failed = 0; var why = ""
            for ((i, id) in todo.withIndex()) {
                if (todo.size > 3) copyNote = "Copying new songs: ${i + 1} of ${todo.size}…"
                val r = withContext(Dispatchers.IO) { runCatching { copyOne(java.io.File(java.net.URI(id)).absoluteFile, roots, fromPhone, dir) }.also { if (it.isFailure && !dir.isDirectory) return@withContext null } }
                    ?: break // the folder went away (share disconnected): the rest waits for the next check
                if (r.isSuccess) { done += id; if (r.getOrThrow()) copied++ } else { failed++; why += "$id: ${r.exceptionOrNull()?.message}\n" }
                if (i % 25 == 24) withContext(Dispatchers.IO) { writeCopied(done) }
            }
            withContext(Dispatchers.IO) { writeCopied(done) }
            if (failed > 0) ProblemLog.note("backup", "Some new songs couldn't be copied to your folder", "$failed this time\n$why")
            copyNote = "Checked at ${java.time.LocalTime.now().withSecond(0).withNano(0)}: " +
                (if (copied == 0) "no new songs" else if (copied == 1) "1 new song copied" else "$copied new songs copied") +
                (if (failed > 0) " · $failed couldn't be copied (Onda tries again in 30 minutes)" else "")
        } finally { copying = false }
    }

    /** True when copied; false when it needn't be (sent from your phone, or already in the folder). */
    private fun copyOne(f: java.io.File, roots: List<java.io.File>, fromPhone: java.io.File?, dir: java.io.File): Boolean {
        if (fromPhone != null && f.startsWith(fromPhone)) return false // your phone has these already
        if (f.startsWith(dir)) return false
        val out = copyOf(f, roots, dir)
        if (out.exists()) return false
        out.parentFile.mkdirs()
        // Copied next to it under a hidden name, then renamed: a song never shows up half-copied.
        val part = java.io.File(out.parentFile, ".${out.name}.part")
        java.nio.file.Files.copy(f.toPath(), part.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        part.setLastModified(f.lastModified())
        java.nio.file.Files.move(part.toPath(), out.toPath())
        return true
    }

    /**
     * Your profile picture: a copy of [from] (JPG, PNG, WebP or GIF, up to 20 MB) in Onda's data folder, or none. False when
     * the file isn't a picture Onda can show.
     */
    fun setPicture(from: java.io.File?): Boolean {
        if (from == null) { settings.picture?.let { java.io.File(it).delete() }; update(settings.copy(picture = null)); return true }
        if (from.length() !in 1..20L * 1024 * 1024) return false
        return setPicture(runCatching { from.readBytes() }.getOrNull() ?: return false)
    }

    /** A picture's bytes (picked here, or from your phone); false when it isn't a JPG, PNG, WebP or GIF Onda can show. */
    fun setPicture(bytes: ByteArray): Boolean {
        val ext = LinkSync.pictureType(bytes) ?: return false
        if (runCatching { org.jetbrains.skia.Codec.makeFromData(org.jetbrains.skia.Data.makeFromBytes(bytes)).frameCount }.getOrDefault(0) < 1) return false
        val old = settings.picture?.let { java.io.File(it) }
        val copy = java.io.File(Store.data, "profile-${System.currentTimeMillis()}.$ext").apply { writeBytes(bytes) }
        update(settings.copy(picture = copy.path))
        old?.delete()
        return true
    }

    /** Where Want to listen is exported as text ("Artist - Title" per line). */
    fun setWantFile(path: String) = update(settings.copy(wantFile = path))

    /* ---------- Server ---------- */

    /** Returns an error to show, or null when connected. */
    suspend fun connect(url: String, user: String, password: String): String? = try {
        update(settings.copy(server = Navidrome.connect(url, user, password)))
        sync(); null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Subsonic.ApiError) {
        if (e.code == 40) "Wrong username or password." else e.message
    } catch (e: Exception) {
        "Couldn't reach the server (${e.message ?: e.javaClass.simpleName})."
    }

    fun disconnect() {
        update(settings.copy(server = null))
        serverSongs = emptyList(); serverPlaylists = emptyList(); serverProblems = emptyList(); Loudness.server = emptyMap(); markOnda(false)
        Store.saveServerSongs(emptyList()); Store.saveServerPlaylists(emptyList())
    }

    fun setKbps(k: Int) = update(settings.copy(kbps = k))
    fun setVolume(v: Double) = update(settings.copy(volume = v))

    fun sync() {
        val cfg = settings.server ?: return
        if (syncing) return
        syncing = true; serverNote = null
        scope.launch {
            try {
                val ping = withContext(Dispatchers.IO) { Subsonic.unwrap(Http.get(Subsonic.url(cfg, "ping"), readTimeoutMs = 30_000)) }
                markOnda(Subsonic.isOnda(ping), Subsonic.serverVersion(ping))
                val songs = Navidrome.songs(cfg)
                serverRead = true
                serverSongs = songs
                Loudness.server = serverGains(songs)
                withContext(Dispatchers.IO) { Store.saveServerSongs(songs) }
                val lists = Navidrome.playlists(cfg)
                serverPlaylists = lists
                withContext(Dispatchers.IO) { Store.saveServerPlaylists(lists) }
                afterLibraryChange()
                loadProblems()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                serverNote = "Your server isn't reachable right now. Showing the last list."
                if (e is Subsonic.ApiError || e.message.orEmpty().startsWith("HTTP "))
                    ProblemLog.note("connection", "Your music server refused to give its song list: ${e.message}")
            } finally {
                syncing = false
            }
        }
    }

    /** Onda Server is looking through your Drive folders because you asked ([scanServer]). */
    var serverScanning by mutableStateOf(false); private set

    /**
     * "Sync now" isn't done yet, as the buttons show it. With Onda Server that's its list, a few seconds; this PC's own Drive list (only
     * the fallback then, and slow: the tool asks Drive folder by folder) goes on in the background. Without it, that list is the sync.
     */
    val driveSyncing: Boolean get() = if (serverIsOnda && serverNote == null) syncing || serverScanning else syncing || protonBusy

    /** "Sync now" (Music server, Proton Drive): the server's list, and this PC's own Drive list, the fallback, looked at now too. */
    fun syncNow() {
        if (settings.server != null) sync()
        lookAtOwnDrive()
    }

    private fun lookAtOwnDrive() {
        if (proton.folders.isNotEmpty() && protonSignedIn != false) protonScan(twice = true)
    }

    /** Onda Server looks through your Drive folders now, then its list is read again (new songs by name; details follow); this PC's own list too. */
    fun scanServer() {
        val cfg = settings.server ?: return
        if (serverScanning) return
        serverScanning = true
        lookAtOwnDrive()
        scope.launch {
            try {
                var st = withContext(Dispatchers.IO) { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "startScan"), readTimeoutMs = 30_000))) }
                var waited = 0
                while (st.scanning && waited < 900) {
                    delay(2_000); waited += 2
                    st = withContext(Dispatchers.IO) { Subsonic.parseScan(Subsonic.unwrap(Http.get(Subsonic.url(cfg, "getScanStatus"), readTimeoutMs = 30_000))) }
                }
                while (syncing) delay(200) // a sync already running listed the old songs
                sync()
                serverNote = st.problem?.let { "Onda Server: $it" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Subsonic.ApiError) {
                // It answered, but said no: an older Onda Server doesn't know this yet (not "out of reach").
                serverNote = Subsonic.refusal(e, serverVersion, Subsonic.SCAN_AND_RENAME, "look through your Drive on request")
            } catch (_: Exception) {
                serverNote = "Couldn't ask Onda Server to look through your Drive: it isn't reachable right now."
            } finally {
                serverScanning = false
            }
        }
    }

    /* ---------- Collection ---------- */

    fun isLiked(id: String) = id in collection.liked
    fun toggleLike(id: String) = change(withRemote(id, collection.copy(liked = if (isLiked(id)) collection.liked - id else listOf(id) + collection.liked)))
    val likedTracks: List<Track> get() = collection.liked.mapNotNull(::listed)

    /** The heart is filled: liked, or in a playlist the heart adds to. */
    fun hearted(id: String) = holds(collection.liked, id) || settings.heartTo.any { pid -> collection.playlists.any { it.id == pid && holds(it.trackIds, id) } }

    /**
     * The entries of [list] that are the song [id]: itself, and saved catalog songs shown as it (a Spotify import's song you
     * have the file of). Else the heart and Add to playlist added it a second time, and unticking left it in.
     */
    fun formsIn(list: List<String>, id: String): List<String> = list.filter { it == id || (remoteByKey.containsKey(it) && trackFor(it)?.id == id) }
    fun holds(list: List<String>, id: String) = formsIn(list, id).isNotEmpty()

    internal fun setServerForTest(cfg: Subsonic.Config?) = update(settings.copy(server = cfg))
    fun setServerPage(address: String) = update(settings.copy(serverPage = address.trim()))
    fun setHeartTo(ids: List<String>) = update(settings.copy(heartTo = ids))

    /** A row for a saved id: songs only on your phone (after a sync) are listed greyed out, never played. */
    fun listed(id: String): Track? = trackFor(id) ?: LinkSync.missingTrack(id)

    /** Words for the Search page to start with ("Search for it" on a song that isn't on this PC). */
    var searchFor by mutableStateOf<String?>(null)

    fun createPlaylist(name: String, first: List<String> = emptyList()): String {
        val id = UUID.randomUUID().toString()
        var c = collection.copy(playlists = collection.playlists + Store.Playlist(id, name.ifBlank { "New playlist" }, first))
        first.forEach { c = withRemote(it, c) }
        change(c)
        return id
    }

    fun renamePlaylist(id: String, name: String) =
        change(collection.copy(playlists = collection.playlists.map { if (it.id == id && name.isNotBlank()) it.copy(name = name) else it }))

    /** Undo: puts a deleted playlist back, with the catalog songs only it held. */
    fun restorePlaylist(pl: Store.Playlist, remotes: List<RemoteTrack>) = change(collection.copy(
        playlists = collection.playlists + pl, remote = (collection.remote + remotes).distinctBy { it.key }))
    fun setPlaylistTracks(id: String, ids: List<String>) = change(collection.copy(playlists = collection.playlists.map { if (it.id == id) it.copy(trackIds = ids) else it }))

    fun deletePlaylist(id: String) = change(collection.copy(playlists = collection.playlists.filterNot { it.id == id }))

    fun addToPlaylist(id: String, trackId: String) = change(withRemote(trackId, collection.copy(playlists = collection.playlists.map {
        if (it.id == id && trackId !in it.trackIds) it.copy(trackIds = it.trackIds + trackId) else it
    })))

    /** [from] / [to] are positions as shown (songs that can't be shown right now are skipped there). */
    /** A drag in Liked Songs' own order (Custom); it syncs like the likes themselves. */
    fun moveLiked(from: Int, to: Int) = change(collection.copy(liked = Grouping.moved(collection.liked, collection.liked.filter { listed(it) != null }, from, to)))

    /** A drag in a playlist: [from] and [to] count the rows shown ([ownOnly]: your songs only, the previews being listed after them). */
    fun movePlaylistTrack(id: String, from: Int, to: Int, ownOnly: Boolean = false) = change(collection.copy(playlists = collection.playlists.map { pl ->
        if (pl.id != id) pl else pl.copy(trackIds = Grouping.moved(pl.trackIds, pl.trackIds.filter { listed(it)?.let { t -> !ownOnly || !isPreviewRow(t) } == true }, from, to))
    }))

    /** A drag in your own order of the playlists ([shown]: the ids as the sidebar lists them); pinned ones move among themselves. It syncs. */
    fun dragPlaylist(shown: List<String>, from: Int, to: Int) {
        val (order, pins) = Grouping.dragPlaylist(collection.playlists.map { it.id }, settings.pinned, shown, from, to)
        if (pins != settings.pinned) update(settings.copy(pinned = pins))
        val pos = order.withIndex().associate { it.value to it.index }
        if (order != collection.playlists.map { it.id }) change(collection.copy(playlists = collection.playlists.sortedBy { pos[it.id] ?: Int.MAX_VALUE }))
    }

    /** Keyboard shortcuts that change the page ("search", "back"); the window picks them up. */
    var navRequest by mutableStateOf<String?>(null)

    fun removeFromPlaylist(id: String, trackId: String) =
        change(collection.copy(playlists = collection.playlists.map { if (it.id == id) it.copy(trackIds = it.trackIds - trackId) else it }))

    fun playlistTracks(id: String): List<Track> = collection.playlists.firstOrNull { it.id == id }?.trackIds?.mapNotNull(::listed).orEmpty()
    /** The playlist's first cover, looking only as far as needed. */
    fun playlistArt(id: String): String? = collection.playlists.firstOrNull { it.id == id }?.trackIds?.asSequence()?.mapNotNull(::listed)?.firstNotNullOfOrNull { it.artUri }
    fun serverPlaylistTracks(p: Subsonic.Playlist): List<Track> = p.songIds.mapNotNull { byId[Navidrome.PREFIX + it] }

    fun isWanted(r: RemoteTrack) = collection.want.any { it.key == r.key }
    /** Several at once (one save): those not in Want to listen yet go on top. */
    fun wantAll(rs: List<RemoteTrack>) = change(collection.copy(want = rs.filterNot(::isWanted).distinctBy { it.key }.map { it.copy(preview = null) } + collection.want))
    fun toggleWant(r: RemoteTrack) = change(collection.copy(want =
        if (isWanted(r)) collection.want.filterNot { it.key == r.key } else listOf(r.copy(preview = null)) + collection.want))

    /* ---------- Playing ---------- */

    /** [Player.describe]: a queued song as your library has it now (title, artist, album, cover). */
    fun describe(i: Player.Item): Player.Item = byId[i.id]?.let { t ->
        if (t.title == i.title && t.artist == i.artist && t.album == i.album && t.artUri == i.art) i
        else i.copy(title = t.title, artist = t.artist, album = t.album, art = t.artUri ?: i.art)
    } ?: i

    fun item(t: Track): Player.Item {
        // a preview row may be a saved song or one only shown on a page (a mix, an artist): both are in seen or the collection
        if (isPreviewRow(t)) (remoteByKey[t.id] ?: seen[t.id])?.let { r -> item(r)?.let { return it } }
        return Player.Item(t.id, t.title, t.artist, t.album, t.artUri, t.uri, durationMs = t.durationMs)
    }

    /** A catalog song: your own copy if you have one, a free full song, or a Deezer preview (link fetched when it plays). */
    fun item(r: RemoteTrack): Player.Item? {
        seen[r.key] = r
        own(r)?.let { return item(it) }
        if (r.source == Source.DEEZER) {
            return Player.Item(r.key, r.title, r.artist, r.album, r.cover, "", preview = true, deezerId = r.id, durationMs = r.durationSec * 1000L)
        }
        val url = FreeCatalogs.stream(r) ?: r.preview ?: return null
        return Player.Item(r.key, r.title, r.artist, r.album, r.cover, url, preview = !r.source.full, durationMs = r.durationSec * 1000L)
    }

    companion object {
        const val PREVIEW = "Preview"
        /** This PC's own Drive list is listed again when older than this. */
        const val LIST_AGE_MS = 3_600_000L
    }

    /** Full-copy lookups, by Deezer id: started once and kept, so a slow one still helps the next time the song plays. */
    private val fullCopies = HashMap<Long, Deferred<Player.Resolved?>>()
    private val previewLinks = HashMap<Long, Pair<Long, String>>() // Deezer id -> (fetched at, link); links expire

    private fun fullCopy(id: Long): Deferred<Player.Resolved?> = synchronized(fullCopies) {
        fullCopies.getOrPut(id) {
            scope.async(Dispatchers.IO) {
                runCatching { FullCopies.find(id, audius = true, jamendoId = "") }.getOrNull()
                    ?.let { c -> FreeCatalogs.stream(c)?.let { Player.Resolved(it, c.source.label) } }
            }
        }
    }

    private suspend fun previewLink(id: Long): String? {
        synchronized(previewLinks) { previewLinks[id] }?.takeIf { System.currentTimeMillis() - it.first < 10 * 60_000 }?.let { return it.second }
        return Deezer.previewNow(id)?.also { synchronized(previewLinks) { previewLinks[id] = System.currentTimeMillis() to it } }
    }

    /** For the player: a Deezer song plays as a free full copy when the artist's own account has one, else a fresh preview. */
    /** A Proton song that can't play now: not downloaded before, and Proton Drive out of reach. */
    fun protonOff(id: String) = id.startsWith(Proton.PREFIX) && (protonCli == null || protonSignedIn == false || protonProblem != null) && !SongCache.has(id)

    /** Greyed out, not played: a song only on your phone, or a Proton song out of reach. */
    fun unplayable(t: Track) = LinkSync.isMissing(t.id) || protonOff(t.id)

    private suspend fun saveProton(s: Proton.Saved) { proton = s; withContext(Dispatchers.IO) { runCatching { Proton.save(s) } } }

    private fun protonFailed(e: Throwable) {
        if ((e as? Proton.Failed)?.signedOut == true) { protonSignedIn = false; protonProblem = null }
        else protonProblem = e.message ?: "Proton Drive can't be reached."
    }

    /** Looks for the Drive tool and asks it whether you're signed in (in the background). */
    fun protonCheck() = launch {
        val cli = Proton.cli(proton.cli).also { protonCli = it } ?: run { protonSignedIn = null; protonProblem = null; return@launch }
        withContext(Dispatchers.IO) { runCatching { Proton.list(cli, Proton.ROOT) } }
            .onSuccess { protonSignedIn = true; protonProblem = null }.onFailure(::protonFailed)
    }

    /** The Drive tool you downloaded (made runnable, since a download isn't). */
    fun setProtonCli(path: String) = launch {
        withContext(Dispatchers.IO) { runCatching { java.io.File(path).setExecutable(true) } }
        saveProton(proton.copy(cli = path))
        protonCheck().join()
    }

    private var protonLogin: Process? = null

    /** Signs in with the Drive tool: it opens your browser; [onLink] gets the address too, for another device. */
    fun protonSignIn(onLink: (String) -> Unit) = launch {
        val cli = protonCli ?: return@launch
        if (protonBusy) return@launch
        protonBusy = true
        try {
            withContext(Dispatchers.IO) {
                val p = ProcessBuilder(cli.path, "auth", "login", "--json").redirectErrorStream(true)
                    .redirectInput(ProcessBuilder.Redirect.from(java.io.File("/dev/null"))).start().also { protonLogin = it }
                p.inputStream.bufferedReader().forEachLine { line ->
                    runCatching { org.json.JSONObject(line.trim()).optString("signInUrl") }.getOrNull()?.takeIf { it.startsWith("https://") }
                        ?.let { link -> scope.launch { onLink(link) } }
                }
                if (!p.waitFor(15, java.util.concurrent.TimeUnit.MINUTES)) p.destroyForcibly()
            }
        } finally { protonLogin = null; protonBusy = false }
        protonCheck().join()
        if (protonSignedIn == true && proton.folders.isNotEmpty()) protonScan()
    }

    fun protonCancelSignIn() { protonLogin?.destroy() }

    fun protonSignOut() = launch {
        val cli = protonCli ?: return@launch
        withContext(Dispatchers.IO) { runCatching { Proton.run(cli, 60, "auth", "logout") } }
        protonSignedIn = false
    }

    /** A Drive folder's folders, for choosing which ones Onda lists. */
    suspend fun protonFolders(path: String): Result<List<Proton.Node>> {
        val cli = protonCli ?: return Result.failure(IOException("The Proton Drive tool isn't set up."))
        return withContext(Dispatchers.IO) { runCatching { Proton.list(cli, path).filter { it.folder } } }.onFailure(::protonFailed)
    }

    fun addProtonFolder(path: String) = launch {
        if (path in proton.folders) return@launch
        saveProton(proton.copy(folders = proton.folders + path))
        protonScan()
    }

    fun removeProtonFolder(path: String) = launch {
        saveProton(proton.copy(folders = proton.folders - path, songs = proton.songs.filterNot { it.path.startsWith("$path/") }))
    }

    /** Lists this PC's Drive folders again (names only; nothing is downloaded); [twice] (you asked): renames made elsewhere show now. */
    fun protonScan(twice: Boolean = false) = launch {
        val cli = protonCli ?: return@launch
        if (protonBusy || proton.folders.isEmpty()) return@launch
        protonBusy = true
        try {
            withContext(Dispatchers.IO) { runCatching { Proton.scan(cli, proton.folders, twice = twice) } }
                .onSuccess { songs -> saveProton(proton.copy(songs = songs, scanned = System.currentTimeMillis())); protonSignedIn = true; protonProblem = null }
                .onFailure(::protonFailed)
        } finally { protonBusy = false }
    }

    /** A Proton song's file: kept from before, or downloaded now. Blocks: call it off the UI thread. */
    /**
     * A server song as a file, for the phone's "Get from your PC" of a song this PC has from Onda Server (the phone may know it by
     * another name): fetched once into the song cache, whole files only.
     */
    fun serverFile(id: String): java.io.File {
        val cfg = settings.server ?: throw IOException("No music server")
        val sid = id.removePrefix(Navidrome.PREFIX)
        val song = serverSongs.firstOrNull { it.id == sid } ?: throw IOException("Your music server doesn't list this song")
        val key = "whole:" + id + "@" + (song.rev ?: "")
        SongCache.get(key)?.let { return it }
        SongCache.dir.mkdirs()
        val part = java.io.File.createTempFile("link-", ".part", SongCache.dir)
        try {
            val conn = java.net.URI(Subsonic.downloadUrl(cfg, sid, song.rev)).toURL().openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 15_000; conn.readTimeout = 60_000
            try {
                if (conn.responseCode !in 200..299) throw IOException("Your music server answered ${conn.responseCode}")
                part.outputStream().use { out -> conn.inputStream.use { it.copyTo(out, 64 * 1024) } }
                val expected = conn.contentLengthLong
                if (expected > 0 && part.length() != expected) throw IOException("Cut off at ${part.length()} of $expected bytes")
            } finally { conn.disconnect() }
            return SongCache.put(key, part)
        } finally { part.delete() }
    }

    /** The kind of file a song is ("mp3"), for a copy that has no name of its own (a kept Drive or server song). */
    fun suffixOf(id: String): String = when {
        id.startsWith(Navidrome.PREFIX) -> serverSongs.firstOrNull { Navidrome.PREFIX + it.id == id }?.suffix.orEmpty()
        id.startsWith(Proton.PREFIX) -> proton.songs.firstOrNull { Proton.PREFIX + it.uid == id }?.rel?.substringAfterLast('.', "").orEmpty().lowercase()
        else -> ""
    }

    fun protonFile(id: String): java.io.File {
        SongCache.get(id)?.let { return it }
        val song = proton.songs.firstOrNull { Proton.PREFIX + it.uid == id } ?: throw IOException("This song isn't in your Proton Drive folders any more.")
        val cli = protonCli ?: throw IOException("Onda needs Proton's Drive tool for this song: see Settings → Proton Drive.")
        return try {
            Proton.fetch(cli, song).also { if (protonProblem != null || protonSignedIn != true) scope.launch { protonProblem = null; protonSignedIn = true } }
        } catch (e: Exception) {
            scope.launch { protonFailed(e) }
            throw e
        }
    }

    suspend fun resolve(i: Player.Item): Player.Resolved = coroutineScope {
        if (i.id.startsWith(Proton.PREFIX)) return@coroutineScope Player.Resolved(protonFile(i.id).toURI().toString())
        if (i.id.startsWith(Navidrome.PREFIX)) {
            // Kept by the file's version: a file written since (new details, a cover) is fetched again, not the old copy played.
            val kept = Navidrome.cacheKey(i.id, i.uri)
            if (settings.cache) SongCache.get(kept)?.let { return@coroutineScope Player.Resolved(it.toURI().toString()) }
            // The server out of reach: this PC's own Proton sign-in plays the same song from Drive, if it has it.
            val cfg = settings.server
            val twin = protonTwin(i)
            if (cfg != null && twin != null && !serverUp(cfg)) {
                return@coroutineScope Player.Resolved(withContext(Dispatchers.IO) { protonFile(twin) }.toURI().toString())
            }
            if (settings.cache) SongCache.keep(scope, kept, i.uri) // streams now; kept for next time
        }
        if (i.deezerId <= 0) return@coroutineScope Player.Resolved(i.uri)
        val full = fullCopy(i.deezerId)
        val preview = async { previewLink(i.deezerId) } // asked at the same time, so a preview never waits for the lookup
        // Never hold a preview up for long: after 1.5 s it plays the preview, and the lookup finishes for next time.
        val copy = if (full.isCompleted) full.await() else withTimeoutOrNull(1500) { full.await() }
        copy?.also { preview.cancel() } ?: Player.Resolved(preview.await() ?: throw IOException("No preview"))
    }

    /** The next song's link is looked up while this one plays, so it starts at once. */
    fun prefetch(i: Player.Item) {
        if (i.id.startsWith(Proton.PREFIX)) { scope.launch(Dispatchers.IO) { runCatching { protonFile(i.id) } }; return }
        if (i.deezerId <= 0) return
        scope.launch(Dispatchers.IO) { runCatching { fullCopy(i.deezerId).await(); previewLink(i.deezerId) } }
    }
}
