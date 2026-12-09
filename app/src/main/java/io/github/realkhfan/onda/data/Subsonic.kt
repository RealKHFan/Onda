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
    ) {
        /** "FLAC · 900 kbps": the original file's quality (what plays when the server sends originals). */
        val quality: String? get() = suffix.takeIf { it.isNotBlank() }?.let { Quality.badge(Quality.formatOf(null, "x.$it"), bitRate.toLong(), 0, 0) }
    }

    /** How Onda Server's look through your Drive folders goes ([count]: songs listed; details are read in the background). */
    /**
     * [writing]: songs whose details still wait to be written into their files; [renaming]: files still to be renamed, [renameFailed]
     * of this round couldn't be (a name taken meanwhile, a file gone).
     */
    data class Scan(val scanning: Boolean, val count: Int, val indexing: Boolean, val withDetails: Int, val problem: String?, val writing: Int = 0,
                    val renaming: Int = 0, val renameFailed: Int = 0, val writeFailed: Int = 0)

    fun parseScan(r: JSONObject): Scan = r.optJSONObject("scanStatus").let { o ->
        Scan(o?.optBoolean("scanning") == true, o?.optInt("count") ?: 0, o?.optBoolean("ondaIndexing") == true, o?.optInt("ondaWithDetails") ?: 0,
            o?.str("ondaProblem"), o?.optInt("ondaWriting") ?: 0, o?.optInt("ondaRenaming") ?: 0, o?.optInt("ondaRenameFailed") ?: 0,
            o?.optInt("ondaWriteFailed") ?: 0)
    }

    /**
     * Onda Server writes these details into the song's file in your Drive (in the background, as a new revision). Onda's stand-ins for
     * missing details ("Unknown artist") are sent empty, so they never end up in a file.
     */
    fun writeTagsUrl(c: Config, id: String, title: String, artist: String, album: String): String {
        fun v(s: String) = Http.enc(s.takeUnless(::placeholder).orEmpty())
        return url(c, "ondaWriteTags", "id=${Http.enc(id)}&title=${v(title)}&artist=${v(artist)}&album=${v(album)}")
    }

    /** What Onda shows for a missing artist or album: never written into a file. */
    fun placeholder(s: String) = s.isBlank() || s == "Unknown artist" || s == "Unknown album"

    /** Of the details handed to Onda Server to write, those its song list (read again afterwards) shows. */
    fun written(songs: List<Song>, prefix: String, sent: List<io.github.realkhfan.onda.core.SpotifyImport.Details>): List<io.github.realkhfan.onda.core.SpotifyImport.Details> {
        val byId = songs.associateBy { prefix + it.id }
        fun same(want: String, now: String) = placeholder(want) || want == now
        return sent.filter { d -> byId[d.from.id]?.let { same(d.title, it.title) && same(d.artist, it.artist) && same(d.album, it.album) } == true }
    }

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
    fun streamUrl(c: Config, id: String, maxKbps: Int): String =
        url(c, "stream", "id=${Http.enc(id)}" + if (maxKbps > 0) "&maxBitRate=$maxKbps&format=mp3" else "")

    /** The original file, unconverted. */
    fun downloadUrl(c: Config, id: String): String = url(c, "download", "id=${Http.enc(id)}")

    fun coverUrl(c: Config, coverArt: String): String = url(c, "getCoverArt", "id=${Http.enc(coverArt)}&size=600")

    /** Onda Server (your Proton Drive music, set up on its own web page) says type "onda"; it streams the original files. */
    fun isOnda(r: JSONObject): Boolean = r.optString("type") == "onda"

    /** The server's own version ("0.1.3"), as every Onda Server answer says; "" when it doesn't. */
    fun serverVersion(r: JSONObject): String = r.optString("serverVersion")

    /** Onda Server versions that can do more: look through Drive and rename files on request, then write details into files. */
    const val SCAN_AND_RENAME = "0.1.3"
    /** Writing details into Drive files: 0.1.4 and 0.1.5 listed your whole Drive again for each file asked for. */
    const val WRITE_TAGS = "0.1.6"
    /** Takes a whole list of renames at once and works through them by itself. */
    const val RENAME_LATER = "0.1.5"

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

    fun parseSongs(r: JSONObject): List<Song> {
        val arr = r.optJSONObject("searchResult3")?.optJSONArray("song") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            if (o.optBoolean("isDir")) return@mapNotNull null
            val artist = o.str("artist") ?: o.str("displayArtist") ?: ""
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
            )
        }
    }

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
