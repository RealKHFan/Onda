package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.Quality
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

/** OpenSubsonic API (Navidrome, Gonic, Airsonic…): token login, full-library listing, stream and cover URLs. */
object Subsonic {

    data class Config(val url: String, val user: String, val salt: String, val token: String)

    data class Song(
        val id: String,
        val title: String,
        val artist: String,
        val album: String,
        val albumArtist: String,
        val track: Int,
        val durationSec: Int,
        val coverArt: String?,
        /** Onda Server only: the song's file in Proton Drive, to know it's the same file as a Drive song the PC lists. */
        val driveId: String? = null,
        /** The file's place on the server ("Artist/Album/01 Song.mp3"), its kind ("mp3") and bit rate (kbps, 0 unknown). */
        val path: String? = null,
        val suffix: String = "",
        val bitRate: Int = 0,
        /** Onda Server: whose Proton Drive it's in (Subsonic's "parent"; other servers put a folder id there). */
        val owner: String? = null,
        /** ReplayGain track gain (dB) and peak, measured on the server (OpenSubsonic "replayGain"); null when not known. */
        val gain: Double? = null,
        val peak: Double? = null,
        /** Onda Server: lyrics of its own (an .lrc next to it, or in the file): ask getLyricsBySongId. */
        val lyrics: Boolean = false,
        /** Onda Server: the cover written into the file came from this edit cover (a link or onda-cover:…). */
        val coverFrom: String? = null,
        /** Onda Server: what AcoustID knows this recording as, or [Identified.none] when it doesn't. */
        val identified: Identified? = null,
        /** Onda Server: the file's tags don't name it; the details come from its file name. */
        val tagless: Boolean = false,
        /** Onda Server: the file's version ("ondaRev", 0.1.14; from 0.1.9 the cover link's ending says it too); null when unknown. */
        val rev: String? = null,
        /** When the server first had it (Subsonic "created", ms; Onda Server since 0.1.18); 0 when it doesn't say. */
        val created: Long = 0,
    ) {
        /** "FLAC · 900 kbps": the original file's quality (what plays when the server sends originals). */
        val quality: String? get() = suffix.takeIf { it.isNotBlank() }?.let { Quality.badge(Quality.formatOf(null, "x.$it"), bitRate.toLong(), 0, 0) }
    }

    /** How Onda Server's look through your Drive folders goes ([count]: songs listed; details are read in the background). */
    /**
     * [writing]: songs whose details still wait to be written into their files; [renaming]: files still to be renamed, [renameFailed]
     * of this round couldn't be (a name taken meanwhile, a file gone).
     */
    /** [acoustidKey]: Onda Server keeps an AcoustID key (null: a server before 0.1.11, which can't say, nor stop a round). */
    /** [problemAt]: when the newest of the server's problems you can see came (ms; 0: none, or a server before 0.1.13). */
    data class Scan(val scanning: Boolean, val count: Int, val indexing: Boolean, val withDetails: Int, val problem: String?, val writing: Int = 0,
                    val renaming: Int = 0, val renameFailed: Int = 0, val writeFailed: Int = 0,
                    val identifying: Int = 0, val identifyFailed: Int = 0, val identifyProblem: String? = null, val acoustidKey: Boolean? = null,
                    val problemAt: Long = 0,
                    /** The songs (server ids) still to write / rename; null: a server before 0.1.17, which only counts them. */
                    val writingIds: Set<String>? = null, val renamingIds: Set<String>? = null)

    fun parseScan(r: JSONObject): Scan = r.optJSONObject("scanStatus").let { o ->
        fun ids(k: String) = o?.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() }
        Scan(o?.optBoolean("scanning") == true, o?.optInt("count") ?: 0, o?.optBoolean("ondaIndexing") == true, o?.optInt("ondaWithDetails") ?: 0,
            o?.str("ondaProblem"), o?.optInt("ondaWriting") ?: 0, o?.optInt("ondaRenaming") ?: 0, o?.optInt("ondaRenameFailed") ?: 0,
            o?.optInt("ondaWriteFailed") ?: 0, o?.optInt("ondaIdentifying") ?: 0, o?.optInt("ondaIdentifyFailed") ?: 0, o?.str("ondaIdentifyProblem"),
            o?.takeIf { it.has("ondaAcoustidKey") }?.optBoolean("ondaAcoustidKey"), o?.optLong("ondaProblemAt") ?: 0,
            ids("ondaWritingIds"), ids("ondaRenamingIds"))
    }

    /** Of the songs handed to the server ([sent], app ids with [prefix]), those it's done with: no longer queued there. */
    fun finished(sent: Collection<String>, queued: Set<String>?, prefix: String): Set<String> =
        if (queued == null) emptySet() else sent.filterTo(HashSet()) { it.removePrefix(prefix) !in queued }

    /**
     * Something Onda Server or a device ran into (the Problems page): [at] (ms), [where] it happened, whose library ([user]; null: the
     * whole server), how often within an hour ([times]), and the error's details for a bug report ([detail], "" when none).
     */
    data class Problem(val at: Long, val where: String, val what: String, val user: String?, val times: Int = 1, val detail: String = "",
                       /** "server", or the device that noted it ([ProblemLog.PHONE], [ProblemLog.PC]). */
                       val from: String = "server")

    /** Whose problem it is, as the Problems page says it. */
    fun problemFrom(p: Problem): String = when (p.from) { ProblemLog.PHONE -> "Phone"; ProblemLog.PC -> "PC"; else -> "Server" }

    /** The Problems page's filters: "All", then who has some ("Phone 2"); none with only one of them. */
    fun problemFilters(list: List<Problem>): List<Pair<String, String>> = list.groupingBy(::problemFrom).eachCount().takeIf { it.size > 1 }
        ?.let { n -> listOf("" to "All ${list.size}") + listOf("Phone", "PC", "Server").mapNotNull { f -> n[f]?.let { f to "$f $it" } } }.orEmpty()

    /** A problem's small line: "Phone · Downloads · 5 min ago · 3 times". */
    fun problemLine(p: Problem, now: Long): String =
        listOfNotNull(problemFrom(p), problemPlace(p.where).takeIf { it != "Onda Server" }, p.user, problemWhen(p.at, now), "${p.times} times".takeIf { p.times > 1 }).joinToString(" · ")

    fun parseProblems(r: JSONObject): List<Problem> {
        val a = r.optJSONObject("ondaProblems")?.optJSONArray("problem") ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            Problem(o.optLong("at"), o.str("where") ?: "server", o.optString("what"), o.str("user"), o.optInt("times", 1).coerceAtLeast(1), o.optString("detail"))
        }.sortedByDescending { it.at }
    }

    fun problemsUrl(c: Config, clear: Boolean = false): String = url(c, "ondaProblems", if (clear) "clear=1" else "")

    /** The problems you can see on Onda Server, newest first; [clear] clears them first (yours, or all for its admin). Blocking. */
    fun problems(c: Config, clear: Boolean = false): List<Problem> = parseProblems(unwrap(
        if (clear) Http.post(problemsUrl(c, true), ByteArray(0), "application/x-www-form-urlencoded") else Http.get(problemsUrl(c), readTimeoutMs = 30_000)))

    /** Where a problem happened, in plain words. */
    fun problemPlace(where: String): String = when (where) {
        "scan" -> "Reading your Drive"
        "rename" -> "Renaming files"
        "write" -> "Writing details into files"
        "identify" -> "Identify by sound"
        "proton" -> "Proton Drive sign-in"
        "web" -> "Answering an app"
        "fetch" -> "Getting a song from Drive"
        // Noted by the apps themselves.
        "download" -> "Downloads"
        "play" -> "Playback"
        "link" -> "Phone and PC sync"
        "connection" -> "Connection to your server"
        "backup" -> "Backup"
        "freeze" -> "Freeze"
        "crash" -> "Crash"
        "app" -> "Onda"
        else -> "Onda Server"
    }

    /** When, in plain words: "just now", "5 min ago", "3 h ago", else the day and time ("16 Dec, 20:53"). */
    fun problemWhen(at: Long, now: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String {
        val min = (now - at) / 60_000
        return when {
            min < 1 -> "just now"
            min < 60 -> "$min min ago"
            min < 24 * 60 -> "${min / 60} h ago"
            else -> java.time.format.DateTimeFormatter.ofPattern("d MMM, HH:mm", java.util.Locale.ENGLISH).format(java.time.Instant.ofEpochMilli(at).atZone(zone))
        }
    }

    /** One problem as text to copy into a message or a bug report. */
    fun problemText(p: Problem, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String = buildString {
        append(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.time.Instant.ofEpochMilli(p.at).atZone(zone)))
        if (p.from != "server") append(" · ").append(problemFrom(p))
        append(" · ").append(problemPlace(p.where))
        p.user?.let { append(" · ").append(it) }
        if (p.times > 1) append(" · ${p.times} times")
        append('\n').append(p.what)
        if (p.detail.isNotBlank()) append("\n\n").append(p.detail.trimEnd())
    }

    /**
     * What "Identify by sound" can do and has done for your own Drive songs ([mine]): [nameless] have tags that don't name them
     * (not asked yet, not edited by you), [unchecked] weren't asked about yet, [known] were found by AcoustID, [unknown] weren't.
     */
    data class IdentifyView(val mine: List<Song>, val nameless: List<Song>, val unchecked: List<Song>, val known: Int, val unknown: List<Song>)

    fun identifyView(songs: List<Song>, user: String, edited: Set<String>, prefix: String): IdentifyView {
        val mine = songs.filter { it.owner == user }
        return IdentifyView(mine, toIdentify(songs, user, edited, prefix), mine.filter { it.identified == null },
            mine.count { it.identified?.none == false }, mine.filter { it.identified?.none == true })
    }

    /** A server song's file, to tell copies apart (Duplicates): "Proton Drive: Music/Song.flac · FLAC 905 kbps". */
    fun where(s: Song, onda: Boolean): String =
        listOfNotNull((if (onda) "Proton Drive: " else "Music server: ") + (s.path ?: "?"),
            s.suffix.uppercase().ifBlank { null }?.let { k -> if (s.bitRate > 0) "$k ${s.bitRate} kbps" else k }).joinToString(" · ")

    /** How a round ended ([left]: songs still waiting; [stopped]: you tapped Stop), for the page: the answers are listed there. */
    fun identifyDone(left: Int, problem: String?, failed: Int, stopped: Boolean = false): String = listOfNotNull(
        "Onda Server still listens to $left ${if (left == 1) "song" else "songs"}.".takeIf { left > 0 },
        problem?.let { "Stopped: $it" },
        "$failed couldn't be fingerprinted or looked up (a file that couldn't be read, or AcoustID busy).".takeIf { failed > 0 && problem == null },
    ).joinToString(" ").ifEmpty { if (stopped) "Stopped. What AcoustID found so far is below." else "Done. What AcoustID found is below." }

    /** About how long Onda Server takes for [songs] (each is fetched from Drive, fingerprinted and looked up: a few seconds). */
    fun identifyTime(songs: Int): String {
        val min = (songs * 4 + 59) / 60
        return when {
            min < 2 -> "about a minute"
            min < 60 -> "about $min minutes"
            else -> "about ${"%.1f".format(java.util.Locale.ROOT, min / 60.0).removeSuffix(".0")} hours"
        }
    }

    /**
     * Onda Server writes these details into the song's file in your Drive (in the background, as a new revision). Onda's stand-ins for
     * missing details ("Unknown artist") are sent empty, so they never end up in a file.
     */
    /** Your own Drive songs whose tags don't name them (their details come from file names), not edited by you, not asked about yet. */
    fun toIdentify(songs: List<Song>, user: String, edited: Set<String>, prefix: String): List<Song> =
        songs.filter { it.owner == user && it.tagless && (prefix + it.id) !in edited && it.identified == null }

    /** AcoustID's answers as details to use, where they differ from what Onda shows ([shown]: songs with your edits). */
    fun identified(shown: List<io.github.realkhfan.onda.core.Track>, songs: List<Song>, prefix: String): List<io.github.realkhfan.onda.core.SpotifyImport.Details> {
        val byId = shown.associateBy { it.id }
        return songs.mapNotNull { s ->
            val i = s.identified?.takeIf { !it.none } ?: return@mapNotNull null
            val t = byId[prefix + s.id] ?: return@mapNotNull null
            io.github.realkhfan.onda.core.SpotifyImport.Details(t, i.title, i.artist, i.album.ifBlank { t.album })
                .takeUnless { it.title == t.title && it.artist == t.artist && it.album == t.album }
        }
    }

    /** A detail to write: placeholders ("Unknown album") as nothing, so they're never written. */
    fun keep(s: String): String = s.takeUnless(::placeholder).orEmpty()

    fun writeTagsUrl(c: Config, id: String, title: String, artist: String, album: String): String {
        fun v(s: String) = Http.enc(keep(s))
        return url(c, "ondaWriteTags", "id=${Http.enc(id)}&title=${v(title)}&artist=${v(artist)}&album=${v(album)}")
    }

    /**
     * The address "Open the server page" opens: the one you typed ([page], "onda.example.org" gets https), else the connection's. Only
     * the browser goes there, never your login. Null when [page] isn't a web address.
     */
    fun pageUrl(page: String, connection: String): String? {
        val p = page.trim()
        if (p.isEmpty()) return connection
        val full = if ("://" in p) p else (if (isPrivateHost("http://$p")) "http://" else "https://") + p
        return full.takeIf { (it.startsWith("http://", true) || it.startsWith("https://", true)) && runCatching { !java.net.URI(it).host.isNullOrBlank() }.getOrDefault(false) }
    }

    /** What Onda shows for a missing artist or album: never written into a file. */
    fun placeholder(s: String) = s.isBlank() || s == "Unknown artist" || s == "Unknown album"

    /** The same detail in a file, which holds no spaces around it and may write its accents the other way. */
    fun sameText(a: String, b: String) = a == b || java.text.Normalizer.normalize(a.trim(), java.text.Normalizer.Form.NFC) == java.text.Normalizer.normalize(b.trim(), java.text.Normalizer.Form.NFC)

    /** What the server noted about writes after [since] (its own clock: the newest problem's time from before). */
    fun writeReasons(problems: List<Problem>, since: Long): List<String> = problems.filter { it.where == "write" && it.at > since }.map { it.what }.distinct()

    /** Of the details handed to Onda Server to write, those its song list (read again afterwards) shows (a cover by where it came from). */
    fun written(songs: List<Song>, prefix: String, sent: List<io.github.realkhfan.onda.core.SpotifyImport.Details>): List<io.github.realkhfan.onda.core.SpotifyImport.Details> {
        val byId = songs.associateBy { prefix + it.id }
        fun same(want: String, now: String) = placeholder(want) || sameText(want, now)
        return sent.filter { d ->
            byId[d.from.id]?.let { same(d.title, it.title) && same(d.artist, it.artist) && same(d.album, it.album) && (d.cover == null || d.cover == it.coverFrom) } == true
        }
    }

    /** OpenSubsonic: lyrics the song brings (Onda Server: an .lrc next to it, or in the file). */
    fun lyricsUrl(c: Config, id: String): String = url(c, "getLyricsBySongId", "id=${Http.enc(id)}")

    /**
     * Onda Server: gives the song's file in your Drive a new name (same folder; the song keeps its id). [later] (0.1.5): it's queued and
     * the answer comes at once; the server works through the queue by itself.
     */
    fun renameUrl(c: Config, id: String, name: String, later: Boolean = false): String =
        url(c, "ondaRename", "id=${Http.enc(id)}&name=${Http.enc(name)}" + if (later) "&queue=1" else "")

    /**
     * Onda Server songs in your own Drive as files "Rename files" can name: [shown] (with your edits) given the file's name, and
     * a folder of its own per Drive folder. Songs another user shares with you aren't yours to rename.
     */
    fun driveFiles(shown: List<io.github.realkhfan.onda.core.Track>, songs: List<Song>, user: String, prefix: String): List<io.github.realkhfan.onda.core.Track> {
        val byId = shown.associateBy { it.id }
        return songs.mapNotNull { s ->
            val path = s.path?.takeIf { s.driveId != null && s.owner.equals(user, ignoreCase = true) && '.' in it } ?: return@mapNotNull null
            byId[prefix + s.id]?.copy(fileName = path.substringAfterLast('/'), folderName = "drive:" + path.substringBeforeLast('/', ""))
        }
    }

    /** Of the renames handed to Onda Server, those its song list (read again afterwards) shows with their new name. */
    fun renamed(songs: List<Song>, prefix: String, sent: List<io.github.realkhfan.onda.core.FileNames.Rename>): List<io.github.realkhfan.onda.core.FileNames.Rename> {
        val names = songs.associate { prefix + it.id to it.path?.substringAfterLast('/') }
        return sent.filter { names[it.id] == it.to }
    }

    /** A playlist on the server: its songs as server song ids, in order. */
    data class Playlist(val id: String, val name: String, val songIds: List<String>)

    /** getPlaylists: (id, name) of each playlist. */
    fun parsePlaylistList(r: JSONObject): List<Pair<String, String>> {
        val arr = r.optJSONObject("playlists")?.optJSONArray("playlist") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            o.optString("id").takeIf { it.isNotEmpty() }?.let { it to o.optString("name").ifBlank { "Playlist" } }
        }
    }

    /** getPlaylist: the song ids. */
    fun parsePlaylistSongs(r: JSONObject): List<String> {
        val arr = r.optJSONObject("playlist")?.optJSONArray("entry") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotEmpty() } }
    }

    /** The server's own refusal. 40 = wrong login, 41 = token login not supported (LDAP/proxy setups). */
    class ApiError(val code: Int, message: String) : IOException(message)

    /** md5(password + salt). Onda stores this token, never the password. */
    fun token(password: String, salt: String): String = md5(password + salt)

    // One salt per login (not per request) keeps cover URLs stable, so the image cache works.
    private fun auth(c: Config) = "u=${Http.enc(c.user)}&t=${c.token}&s=${c.salt}&v=1.16.1&c=Onda&f=json"

    fun url(c: Config, method: String, params: String = ""): String =
        "${c.url}/rest/$method?" + (if (params.isEmpty()) "" else "$params&") + auth(c)

    /** [maxKbps] 0 streams the original file; otherwise the server converts to MP3 at that rate. */
    /**
     * [rev]: the file's version, so a file written since (new details, a cover) has a new address: the players' caches keep songs
     * by address and would otherwise join the start they kept of the old file to the rest of the new one (it broke off).
     */
    fun streamUrl(c: Config, id: String, maxKbps: Int, rev: String? = null): String =
        url(c, "stream", "id=${Http.enc(id)}" + (rev?.let { "&r=${Http.enc(it)}" } ?: "") + if (maxKbps > 0) "&maxBitRate=$maxKbps&format=mp3" else "")

    /** The file version in a stream address ([streamUrl]'s "r"), or null. */
    fun revOf(url: String): String? = Regex("""[?&]r=([^&]+)""").find(url)?.groupValues?.get(1)

    /** The original file, unconverted. */
    fun downloadUrl(c: Config, id: String, rev: String? = null): String = url(c, "download", "id=${Http.enc(id)}" + (rev?.let { "&r=${Http.enc(it)}" } ?: ""))

    fun coverUrl(c: Config, coverArt: String): String = url(c, "getCoverArt", "id=${Http.enc(coverArt)}&size=600")

    /** Onda Server (your Proton Drive music, set up on its own web page) says type "onda"; it streams the original files. */
    fun isOnda(r: JSONObject): Boolean = r.optString("type") == "onda"

    /** The server's own version ("0.1.3"), as every Onda Server answer says; "" when it doesn't. */
    fun serverVersion(r: JSONObject): String = r.optString("serverVersion")

    /** Onda Server versions that can do more: look through Drive and rename files on request, then write details into files. */
    const val SCAN_AND_RENAME = "0.1.3"
    /** Whole lists of renames and writes in one request, covers into files, lyrics and loudness from the files, telling songs by sound. */
    const val LISTS = "0.1.7"
    /** Writing details into Drive files: 0.1.4 and 0.1.5 listed your whole Drive again for each file asked for. */
    const val WRITE_TAGS = "0.1.6"
    /** Takes a whole list of renames at once and works through them by itself. */
    const val RENAME_LATER = "0.1.5"
    /** Keeps what went wrong there for the apps' Server problems page. */
    const val PROBLEMS = "0.1.13"

    /** [version] is [min] or newer ("0.1.10" > "0.1.9"); an unknown version isn't. */
    fun atLeast(version: String, min: String): Boolean {
        val a = version.split('.').map { it.toIntOrNull() ?: return false }
        val b = min.split('.').map { it.toInt() }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return true
    }

    /**
     * What to tell you when Onda Server said no to [what]: an older server can't do it yet (update it), else its own reason.
     */
    fun refusal(e: ApiError, version: String, min: String, what: String): String =
        if (!atLeast(version, min)) "Your Onda Server${if (version.isNotEmpty()) " ($version)" else ""} can't $what yet. Update it to $min or newer: " +
            "in CasaOS, pull ghcr.io/realkhfan/onda-server:latest and recreate the app."
        else "Onda Server: ${e.message}"

    /** The inner response object; throws [ApiError] with the server's reason when it says no. */
    fun unwrap(json: String): JSONObject {
        val r = JSONObject(json).optJSONObject("subsonic-response") ?: throw IOException("Not a Subsonic/Navidrome server")
        if (r.optString("status") != "ok") {
            val e = r.optJSONObject("error")
            throw ApiError(e?.optInt("code") ?: 0, e?.optString("message").orEmpty().ifBlank { "Server refused the request" })
        }
        return r
    }

    /** AcoustID's answer for a song: [none] when it didn't know the recording. */
    data class Identified(val title: String, val artist: String, val album: String, val score: Double, val none: Boolean = false)

    private fun identified(o: JSONObject?): Identified? = o?.let {
        if (it.optBoolean("none")) Identified("", "", "", 0.0, none = true)
        else Identified(it.str("title") ?: return null, it.str("artist") ?: return null, it.str("album").orEmpty(), it.optDouble("score", 0.0))
    }

    fun parseSongs(r: JSONObject): List<Song> {
        val arr = r.optJSONObject("searchResult3")?.optJSONArray("song") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            if (o.optBoolean("isDir")) return@mapNotNull null
            val artist = o.str("artist") ?: o.str("displayArtist") ?: ""
            val rg = o.optJSONObject("replayGain")
            Song(
                id = o.str("id") ?: return@mapNotNull null,
                title = o.str("title") ?: return@mapNotNull null,
                artist = artist,
                album = o.str("album") ?: "",
                albumArtist = o.str("displayAlbumArtist") ?: artist,
                track = o.optInt("track"),
                durationSec = o.optInt("duration"),
                coverArt = o.str("coverArt"),
                driveId = o.str("ondaDriveId"),
                path = o.str("path"),
                suffix = o.str("suffix").orEmpty().lowercase(),
                bitRate = o.optInt("bitRate"),
                owner = o.str("parent"),
                gain = rg?.takeIf { it.has("trackGain") }?.optDouble("trackGain")?.takeIf { !it.isNaN() },
                peak = rg?.takeIf { it.has("trackPeak") }?.optDouble("trackPeak")?.takeIf { !it.isNaN() && it > 0 },
                lyrics = o.optBoolean("ondaLyrics"),
                coverFrom = o.str("ondaCoverFrom"),
                identified = identified(o.optJSONObject("ondaIdentified")),
                tagless = o.optBoolean("ondaTagless"),
                rev = o.str("ondaRev") ?: revOfCover(o.str("id"), o.str("coverArt")),
                created = instant(o.str("created")),
            )
        }
    }

    /** "2026-11-15T09:12:00Z" (Subsonic's dates, with or without a fraction or an offset) → ms; 0 when missing or unreadable. */
    fun instant(s: String?): Long = s?.let { runCatching { java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
        ?: runCatching { java.time.LocalDateTime.parse(it).toInstant(java.time.ZoneOffset.UTC).toEpochMilli() }.getOrNull() } ?: 0L

    /** Onda Server 0.1.9–0.1.13: a song's cover link ends in its file's version ("<id>-<8 hex>"). */
    fun revOfCover(id: String?, coverArt: String?): String? =
        coverArt?.takeIf { id != null && it.startsWith("$id-") }?.substringAfterLast('-')?.takeIf { it.length == 8 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    /** A song as both apps keep it between starts (their own short keys). */
    fun songJson(s: Song): JSONObject = JSONObject().put("id", s.id).put("title", s.title).put("artist", s.artist).put("album", s.album)
        .put("albumArtist", s.albumArtist).put("track", s.track).put("duration", s.durationSec).put("cover", s.coverArt).put("drive", s.driveId)
        .put("path", s.path).put("suffix", s.suffix).put("kbps", s.bitRate).put("owner", s.owner).put("gain", s.gain).put("peak", s.peak)
        .put("lyrics", s.lyrics).put("coverFrom", s.coverFrom).put("tagless", s.tagless).put("rev", s.rev).put("created", s.created)
        .put("identified", s.identified?.let { i -> if (i.none) JSONObject().put("none", true) else JSONObject().put("title", i.title).put("artist", i.artist).put("album", i.album).put("score", i.score) })

    fun songFrom(o: JSONObject): Song = Song(
        o.getString("id"), o.optString("title"), o.optString("artist"), o.optString("album"), o.optString("albumArtist"), o.optInt("track"),
        o.optInt("duration"), o.optString("cover").ifBlank { null }, o.optString("drive").ifBlank { null }, o.optString("path").ifBlank { null },
        o.optString("suffix"), o.optInt("kbps"), o.optString("owner").ifBlank { null },
        gain = o.optDouble("gain").takeIf { o.has("gain") && !it.isNaN() }, peak = o.optDouble("peak").takeIf { o.has("peak") && !it.isNaN() },
        lyrics = o.optBoolean("lyrics"), coverFrom = o.optString("coverFrom").ifBlank { null }, identified = identified(o.optJSONObject("identified")),
        tagless = o.optBoolean("tagless"), rev = o.optString("rev").ifBlank { null } ?: revOfCover(o.optString("id"), o.optString("cover")),
        created = o.optLong("created"),
    )

    /** "192.168.1.20:4533" -> "http://192.168.1.20:4533"; a pasted web-UI link like ".../app/#/album/x" is trimmed too. */
    fun normalizeUrl(input: String): String {
        var u = input.trim().trimEnd('/')
        if (!u.contains("://")) u = "http://$u"
        u = u.substringBefore("/app/").substringBefore("/app#").removeSuffix("/app").removeSuffix("/rest")
        return u.trimEnd('/')
    }

    /** Addresses that stay inside your home or VPN: LAN ranges, localhost, .local names, bare host names, Tailscale. */
    fun isPrivateHost(url: String): Boolean {
        val h = runCatching { URI(url).host }.getOrNull()?.lowercase() ?: return false
        if (h.startsWith("[")) return h.startsWith("[fd") || h.startsWith("[fc") || h.startsWith("[fe80") || h == "[::1]"
        if (h == "localhost" || !h.contains('.') || listOf(".local", ".lan", ".home.arpa", ".internal").any { h.endsWith(it) }) return true
        val p = h.split('.').map { it.toIntOrNull() ?: return false }
        if (p.size != 4) return false
        return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
            (p[0] == 100 && p[1] in 64..127)
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
