package io.github.realkhfan.onda.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Reads Spotify's "Download your data" files and Exportify CSVs. Pure, for JVM tests. */
object SpotifyImport {

    /**
     * [local]: a file Spotify played from the device, so only your own library can have it. [durationMs], [isrc] and [cover] come
     * with Exportify CSVs or are looked up on Deezer (see SpotifyLookup); 0 / "" when unknown.
     */
    data class Song(val title: String, val artist: String, val album: String, val local: Boolean = false,
                    val durationMs: Long = 0, val isrc: String = "", val cover: String = "")

    /** Playlist1.json, Playlist2.json, …: name -> songs (podcast episodes are skipped). */
    fun playlists(json: String): List<Pair<String, List<Song>>> {
        val arr = JSONObject(json).optJSONArray("playlists") ?: return emptyList()
        return objects(arr).map { pl ->
            pl.optString("name").ifBlank { "Spotify playlist" } to objects(pl.optJSONArray("items") ?: JSONArray()).mapNotNull { item ->
                item.optJSONObject("track")?.let { t -> song(t.optString("trackName"), t.optString("artistName"), t.optString("albumName")) }
                    ?: item.optJSONObject("localTrack")?.let { localUri(it.optString("uri")) }
            }
        }
    }

    /** YourLibrary.json: your liked songs. */
    fun liked(json: String): List<Song> =
        objects(JSONObject(json).optJSONArray("tracks") ?: JSONArray()).mapNotNull { song(it.optString("track"), it.optString("artist"), it.optString("album")) }

    private val endTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /**
     * StreamingHistory*.json (endTime/msPlayed) or the extended Streaming_History_Audio_*.json (ts/ms_played).
     * Keeps songs heard 30 s or more since [sinceMs]; older plays would weigh almost nothing in the mixes anyway.
     */
    fun history(json: String, sinceMs: Long): List<Discovery.Play> = objects(JSONArray(json)).mapNotNull { o ->
        val extended = o.has("ts")
        val title = o.optString(if (extended) "master_metadata_track_name" else "trackName").takeIf { it.isNotBlank() && it != "null" }
        val artist = o.optString(if (extended) "master_metadata_album_artist_name" else "artistName")
        if (title == null || artist.isBlank() || o.optLong(if (extended) "ms_played" else "msPlayed") < 30_000) return@mapNotNull null
        val at = runCatching {
            if (extended) Instant.parse(o.getString("ts")).toEpochMilli()
            else LocalDateTime.parse(o.getString("endTime"), endTime).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull() ?: return@mapNotNull null
        if (at < sinceMs) null else Discovery.Play("sp:" + o.optString("spotify_track_uri").substringAfterLast(':'), artist, title, at)
    }

    /** Exportify: one playlist per CSV, named after the file. Columns are found by their header. */
    fun csv(fileName: String, text: String): Pair<String, List<Song>> {
        val rows = parseCsv(text)
        val head = rows.firstOrNull().orEmpty().map { it.trim().lowercase() }
        fun col(name: String) = head.indexOfFirst { it.startsWith(name) }
        val t = col("track name")
        val a = col("artist name")
        val al = col("album name")
        val ms = col("track duration (ms)").takeIf { it >= 0 } ?: col("duration (ms)")
        val isrc = col("isrc") // Exportify's cover link points at Spotify: covers come from Deezer instead
        val name = fileName.substringBeforeLast('.').replace('_', ' ').trim().ifBlank { "Spotify playlist" }
        if (t < 0 || a < 0) return name to emptyList()
        fun cell(r: List<String>, i: Int) = if (i >= 0) r.getOrElse(i) { "" }.trim() else ""
        return name to rows.drop(1).mapNotNull { r ->
            // Exportify writes several artists as "A,B" (Spotify's own export names the first only).
            song(cell(r, t), cell(r, a).split(',').map(String::trim).filter(String::isNotEmpty).joinToString(", "), cell(r, al))?.copy(
                durationMs = cell(r, ms).toLongOrNull() ?: 0, isrc = cell(r, isrc).uppercase(),
            )
        }
    }

    /** "spotify:local:Artist:Album:Title:215" (parts URL-encoded, "+" = space). */
    fun localUri(uri: String): Song? {
        val p = uri.split(':')
        if (p.size < 5 || p[1] != "local") return null
        fun d(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
        return song(d(p[4]), d(p[2]), d(p[3]))?.copy(local = true, durationMs = (p.getOrNull(5)?.toLongOrNull() ?: 0) * 1000)
    }

    /** RFC 4180: quoted fields may hold commas, quotes ("") and line breaks. */
    fun parseCsv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c == '"' && text.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                c == '"' -> quoted = !quoted
                !quoted && c == ',' -> { row += cell.toString(); cell.clear() }
                !quoted && (c == '\n' || c == '\r') -> {
                    if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                    row += cell.toString(); cell.clear()
                    if (row.any { it.isNotEmpty() }) rows += row
                    row = ArrayList()
                }
                else -> cell.append(c)
            }
            i++
        }
        row += cell.toString()
        if (row.any { it.isNotEmpty() }) rows += row
        return rows
    }

    /** A song of yours ([from], as Onda shows it) and the title, artist and album Spotify has for it; [cover]: a picture link for it. */
    data class Details(val from: Track, val title: String, val artist: String, val album: String, val cover: String? = null)

    /** A file that fits more than one Spotify song about as well, or one only loosely: you pick ([options], best first). */
    data class Unsure(val from: Track, val options: List<Details>)

    /**
     * [details]: your songs matched and differing from Spotify's details (a cover counts); [same]: matched and already the same;
     * [unsure]: yours to pick; [unmatched]: your files no Spotify song fits; [missing]: Spotify songs none of your files is.
     */
    data class Matching(val details: List<Details>, val same: Int, val unsure: List<Unsure>, val unmatched: List<Track>, val missing: List<Song>,
                        /** Spotify songs that fit any of your files at all: worth looking up (length, cover). */
                        val fitting: List<Song> = emptyList())

    /** The old name: only the sure matches that change something. */
    fun details(spotify: List<Song>, tracks: List<Track>): List<Details> = match(spotify, tracks).details

    /**
     * Spotify's details for your own files and Proton Drive songs, so songs you moved over from Spotify show (and can be named) the
     * way they were there. Each of your songs is scored against Spotify's songs that share a title word:
     *  - the title: all of Spotify's title words (a "feat." part or a " - Remastered" ending aside) must be in the file's title, its
     *    file name or "Artist - Title" name, in any order, with few other words; a live, remixed or sped-up take never stands in for
     *    the original, or the other way round;
     *  - the artist: one of Spotify's artists must be in the file's artist, file name or folder; a file whose artist is known and is
     *    someone else is ruled out; one without an artist needs the length to agree instead;
     *  - the length: within 3 s counts, more than 10 s apart rules it out (when both are known);
     *  - the album: the same one counts a little, and decides between Spotify's copies of one song (a single and the album).
     * A clear winner is a match; two different songs about as good, or a loose fit, go to [Matching.unsure]. Spotify's own "local
     * files" don't count; the album stays when Spotify has none.
     */
    fun match(spotify: List<Song>, tracks: List<Track>): Matching {
        val songs = spotify.filterNot { it.local }.distinctBy { Triple(it.title, it.artist, it.album) }.map(::Scored)
        val byWord = HashMap<String, MutableList<Scored>>()
        songs.forEach { s -> s.titles.flatten().toSet().forEach { w -> byWord.getOrPut(w) { ArrayList() } += s } }
        val details = ArrayList<Details>()
        val unsure = ArrayList<Unsure>()
        val unmatched = ArrayList<Track>()
        val used = HashSet<Scored>()
        val fitting = LinkedHashSet<Song>()
        var same = 0
        for (t in tracks) {
            val file = FileSide(t)
            val fits = file.allWords.flatMap { byWord[it].orEmpty() }.distinct().mapNotNull { s -> score(s, file)?.let { s to it } }
                .sortedByDescending { it.second.total }
            if (fits.isEmpty()) { unmatched += t; continue }
            fits.forEach { fitting += it.first.song }
            // Spotify's copies of one song (a single and the album) aren't a choice: the album yours is on, then the length, wins.
            val songsFit = fits.groupBy { it.first.key }.values.map { copies -> copies.maxBy { it.second.total } }.sortedByDescending { it.second.total }
            val best = songsFit.first()
            val runnerUp = songsFit.getOrNull(1)
            fun detail(s: Scored) = Details(t, s.song.title, s.song.artist, s.song.album.ifBlank { t.album }, s.song.cover.ifBlank { null })
            val clear = runnerUp == null || best.second.total - runnerUp.second.total >= 0.35
            if (best.second.sure && clear) {
                used += best.first
                val d = detail(best.first)
                if (d.title == t.title && d.artist == t.artist && d.album == t.album && d.cover == null) same++ else details += d
            } else {
                unsure += Unsure(t, songsFit.take(3).map { detail(it.first) })
            }
        }
        val usedKeys = used.map { it.key }.toSet()
        val missing = songs.filter { it.key !in usedKeys }.map { it.song }.distinctBy { it.title.lowercase() to it.artist.lowercase() }
        return Matching(details, same, unsure, unmatched, missing, fitting.toList())
    }

    /** How well one Spotify song fits one file; null when it's ruled out. [sure]: good enough to take without asking. */
    private class Fit(val total: Double, val sure: Boolean)

    private fun score(s: Scored, f: FileSide): Fit? {
        // The title: the best of the file's readings, compared with Spotify's title with and without its extras.
        var title = 0.0
        for ((variant, fileTitle) in f.titles) {
            if (!MetaMatch.sameVersion(s.song.title, variant)) continue
            for (sw in s.titles) {
                // An "Artist - Title" file name: its artist part isn't extra title words (unless the title has them too).
                val fileWords = fileTitle - (s.artistWords - sw.toSet())
                if (sw.isEmpty() || fileWords.isEmpty()) continue
                val covered = sw.count { it in fileTitle }.toDouble() / sw.size
                val extra = sw.count { it in fileWords }.toDouble() / fileWords.size
                title = maxOf(title, if (covered < 1.0) minOf(covered, extra) * 0.8 else minOf(1.0, extra + 0.25))
            }
        }
        if (title < 0.6) return null
        // The artist: one of Spotify's artists in the file's artist tag, else in its name or folder.
        val artist = when {
            s.artists.any { a -> a.isNotEmpty() && a.all { it in f.artistWords } } -> 1.0
            s.artists.any { a -> a.isNotEmpty() && a.all { it in f.nameWords } } -> 0.9
            f.artistKnown && s.artists.flatten().none { it.length >= 3 && it in f.artistWords } -> return null // someone else's song
            s.artists.flatten().any { it.length >= 3 && (it in f.artistWords || it in f.nameWords) } -> 0.5
            else -> 0.0 // nothing to tell: the length has to
        }
        val length = if (s.song.durationMs > 0 && f.durationMs > 0) {
            val d = kotlin.math.abs(s.song.durationMs - f.durationMs)
            when { d <= 3_000 -> 1.0; d <= 10_000 -> 0.4; else -> return null }
        } else -1.0
        val album = if (f.album.isNotEmpty() && s.albumWords.isNotEmpty() &&
            (s.albumWords.all { it in f.album } || f.album.all { it in s.albumWords })) 0.3 else 0.0
        val sure = title >= 0.95 && (artist >= 0.9 || (artist >= 0.5 && length == 1.0) || (artist == 0.0 && length == 1.0 && title >= 1.0))
        return Fit(title * 2 + artist + maxOf(length, 0.0) * 0.8 + album, sure)
    }

    private val feat = Regex("""\s*[(\[]\s*(?:feat|ft|featuring|with)\b\.?[^)\]]*[)\]]|\s+(?:feat|ft|featuring)\.?\s.*$""", RegexOption.IGNORE_CASE)
    private val splitArtists = Regex("""\s*(?:,|&|\+|\s/\s|\bfeat\.?|\bft\.?|\bfeaturing\b|\bwith\b|\bx\b|\band\b)\s*""", RegexOption.IGNORE_CASE)
    private val placeholder = setOf("unknown artist", "unknown album", "various artists", "various", "")

    /** Lowercase words without accents ("B-Lion" -> b, lion; "Beyoncé" -> beyonce). */
    internal fun words(s: String): List<String> =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "").lowercase()
            .split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotEmpty() }

    private class Scored(val song: Song) {
        val key = SpotifyImport.words(song.title).joinToString(" ") + "|" + SpotifyImport.words(song.artist).joinToString(" ")
        /** The title as Spotify writes it, without "feat." and without a " - Remastered 2011" kind of ending. */
        val titles = listOf(song.title, song.title.replace(SpotifyImport.feat, ""), song.title.substringBefore(" - ").replace(SpotifyImport.feat, ""))
            .map { SpotifyImport.words(it) }.distinct().filter { it.isNotEmpty() }
        val artists = song.artist.split(SpotifyImport.splitArtists).map(::words).filter { it.isNotEmpty() }
        val artistWords = artists.flatten().toSet()
        val albumWords = SpotifyImport.words(song.album).toSet()
    }

    /** What a file tells: its readings of title (tags, "Artist - Title" name, the name alone), artist words, name words, album, length. */
    private class FileSide(t: Track) {
        val artistKnown = t.artist.trim().lowercase() !in SpotifyImport.placeholder
        val artistWords = (if (artistKnown) SpotifyImport.words(t.artist) else emptyList()).toSet()
        private val stem = t.fileName.substringBeforeLast('.').replace(Regex("""^\d{1,3}[\s._-]+(?=\S)"""), "")
        val nameWords = (SpotifyImport.words(t.fileName.substringBeforeLast('.')) + SpotifyImport.words(t.folderName)).toSet() // "21 Savage - …" keeps its 21
        val titles: List<Pair<String, Set<String>>> = buildList {
            val cleaned = MetaMatch.cleaned(t).first
            if (cleaned.isNotBlank()) add(cleaned to SpotifyImport.words(cleaned).toSet())
            SpotifyImport.fileNameParts(t.fileName).forEach { (title, _) -> add(title to SpotifyImport.words(title).toSet()) }
            if (stem.isNotBlank()) add(stem to SpotifyImport.words(stem).toSet())
        }.distinct()
        val allWords = titles.flatMap { it.second }.toSet()
        val album = (if (t.album.trim().lowercase() !in SpotifyImport.placeholder) SpotifyImport.words(t.album) else emptyList()).toSet()
        val durationMs = t.durationMs
    }

    /** "Artist - Title" read from a file name (a leading track number dropped too): (title, artist) pairs. */
    internal fun fileNameParts(fileName: String): List<Pair<String, String>> {
        val base = fileName.substringBeforeLast('.')
        return listOf(base, base.replace(Regex("""^\d{1,3}[\s._-]+(?=\S)"""), "")).distinct().mapNotNull { b ->
            val dash = b.indexOf(" - ").takeIf { it > 0 } ?: return@mapNotNull null
            b.substring(dash + 3).trim().takeIf { it.isNotEmpty() }?.let { it to b.substring(0, dash).trim() }
        }
    }

    /** Spotify writes versions as "Song - Remastered 2011", catalogs as "Song (Remastered 2011)". */
    fun matches(s: Song, title: String, artist: String): Boolean = MetaMatch.sameVersion(s.title, title) && (
        Match.same(s.title, s.artist, title, artist) ||
            (" - " in s.title && Match.same(s.title.substringBefore(" - "), s.artist, title, artist)))

    private fun song(title: String, artist: String, album: String): Song? =
        title.trim().takeIf { it.isNotEmpty() }?.let { Song(it, artist.trim(), album.trim()) }

    private fun objects(a: JSONArray): List<JSONObject> = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}
