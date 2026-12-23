package io.github.realkhfan.onda.core

/** Playlists made from your library and listening history (the desktop's smart playlists). */
object Smart {
    enum class Kind(val title: String, val about: String) {
        TOP("Most played", "Your 100 most played songs"),
        REPEAT("On repeat", "What you've played most in the last 30 days"),
        NEVER("Never played", "Songs in your library you haven't played yet"),
        FORGOTTEN("Forgotten favourites", "Liked songs you haven't played in two months"),
    }

    fun list(kind: Kind, library: List<Track>, plays: List<Discovery.Play>, liked: List<String>, trackFor: (String) -> Track?, now: Long): List<Track> {
        val counts = plays.groupingBy { it.key }.eachCount()
        val last = plays.groupBy { it.key }.mapValues { e -> e.value.maxOf { it.atMs } }
        return when (kind) {
            Kind.TOP -> library.filter { (counts[it.id] ?: 0) > 0 }.sortedByDescending { counts[it.id] }.take(100)
            Kind.REPEAT -> plays.filter { it.atMs >= now - 30 * DAY }.groupingBy { it.key }.eachCount().entries
                .filter { it.value >= 2 }.sortedByDescending { it.value }.take(30).mapNotNull { trackFor(it.key) }
            Kind.NEVER -> library.filter { it.id !in counts }.sortedBy { it.title.lowercase() }
            Kind.FORGOTTEN -> liked.mapNotNull(trackFor).filter { (last[it.id] ?: 0) < now - 60 * DAY }.sortedBy { last[it.id] ?: 0 }
        }
    }

    /** Plays per hour of the day (0–23) and per weekday (Monday first), in [zone]. */
    fun clock(plays: List<Discovery.Play>, zone: java.time.ZoneId): Pair<IntArray, IntArray> {
        val hours = IntArray(24); val days = IntArray(7)
        plays.forEach { p -> java.time.Instant.ofEpochMilli(p.atMs).atZone(zone).let { hours[it.hour]++; days[it.dayOfWeek.value - 1]++ } }
        return hours to days
    }

    /** How a list is ordered (the desktop's sort menu). */
    enum class Sort(val label: String) { CUSTOM("Custom order"), TITLE("Title"), ARTIST("Artist"), ALBUM("Album"), PLAYS("Most played"), ADDED("Recently added"), LENGTH("Length") }

    /** [added]: when each song came (newest first for [Sort.ADDED]). */
    fun sorted(tracks: List<Track>, sort: Sort, plays: Map<String, Int>, added: Map<String, Long> = emptyMap()): List<Track> = when (sort) {
        Sort.CUSTOM -> tracks
        Sort.TITLE -> tracks.sortedBy { it.title.lowercase() }
        Sort.ARTIST -> tracks.sortedWith(compareBy({ it.artist.lowercase() }, { it.album.lowercase() }, { it.trackNo }))
        Sort.ALBUM -> tracks.sortedWith(compareBy({ it.album.lowercase() }, { it.trackNo }))
        Sort.PLAYS -> tracks.sortedByDescending { plays[it.id] ?: 0 }
        Sort.ADDED -> tracks.sortedByDescending { added[it.id] ?: 0 }
        Sort.LENGTH -> tracks.sortedBy { it.durationMs }
    }

    /** "48 min", "1 h 12 min". */
    fun length(tracks: List<Track>): String = length(tracks.sumOf { it.durationMs })
    fun length(ms: Long): String {
        val min = ms / 60_000
        return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    }

    private const val DAY = 86_400_000L

    /** Your most played artists of the last three months, for "Your top mixes" (files without an artist tag are left out). */
    fun topArtists(plays: List<Discovery.Play>, now: Long, n: Int, skip: (String) -> Boolean = { false }): List<String> {
        val since = now - 90 * 86_400_000L
        return plays.filter { it.atMs >= since && Match.norm(it.artist) !in NO_ARTIST && !skip(it.artist) }
            .groupBy { Match.norm(it.artist) }.entries.sortedByDescending { it.value.size }.take(n).map { it.value.last().artist }
    }
    private val NO_ARTIST = setOf("", "unknown artist", "unknown", "various artists", "<unknown>")

    /** One of yours, then two others, like the desktop's artist mix. */
    fun <T> interleave(own: List<T>, others: List<T>): List<T> {
        val out = ArrayList<T>(own.size + others.size)
        val a = own.iterator(); val b = others.iterator()
        while (a.hasNext() || b.hasNext()) { if (a.hasNext()) out += a.next(); repeat(2) { if (b.hasNext()) out += b.next() } }
        return out
    }

    /**
     * Songs in your library more than once: same artist and title, the same version (a slowed, sped-up, live or remixed take is
     * another song, like [MetaMatch.sameVersion]), the same note in brackets ([note]) and about the same length ([sameLength]).
     * Sorted by title.
     */
    fun duplicates(library: List<Track>): List<List<Track>> =
        library.groupBy(::songKey).values.flatMap(::sameLength).filter { it.size > 1 }.sortedBy { it[0].title.lowercase() }

    /**
     * Songs that may be the same though [duplicates] keeps them apart: a version written another way ("Song - Slowed" and
     * "Song (Slowed)"), another note in brackets or braces ("[SHE WILL] 1st FC", "{#1 725pp}"), or lengths up to 10 s apart.
     * Different version words ("Slowed" vs "Super Slowed") still keep songs apart. A group that's only one of [duplicates]' own
     * isn't shown again, nor one you said isn't the same ([notSame], [groupKey]s).
     */
    fun possibleDuplicates(library: List<Track>, notSame: Set<String> = emptySet()): List<List<Track>> {
        val sure = duplicates(library).map { g -> g.mapTo(HashSet()) { it.id } }
        return library.groupBy(::looseKey).values.flatMap { sameLength(it, 10_000) }
            .filter { g -> g.size > 1 && groupKey(g) !in notSame && sure.none { s -> g.all { it.id in s } } }
            .sortedBy { it[0].title.lowercase() }
    }

    /** A group's key for [possibleDuplicates]' "not the same": its songs, in any order (a new copy makes a new group). */
    fun groupKey(g: List<Track>): String = g.map { it.id }.sorted().joinToString("\n")

    /**
     * Your songs that none of [lists] (your playlists and Liked Songs) holds, A–Z. [ownOf]: a list's entry → the song of yours it
     * shows as (a Spotify import's catalog song you have the file of), so it counts as held, as the heart and Add to playlist see it.
     */
    fun inNoPlaylist(library: List<Track>, lists: List<List<String>>, ownOf: (String) -> String?): List<Track> {
        val held = held(library, lists, ownOf)
        return library.filter { it.id !in held }.sortedBy { it.title.lowercase() }
    }

    /**
     * Your songs that a list holds (the rows' ✓): an entry itself, the song of yours an entry shows as ([ownOf]), and another
     * copy of the exact same song (your file and its Drive copy), as lists sync it.
     */
    fun held(library: List<Track>, lists: List<List<String>>, ownOf: (String) -> String?): Set<String> {
        val held = HashSet<String>()
        for (l in lists) for (e in l) { held += e; ownOf(e)?.let(held::add) }
        val heldSongs = library.filter { it.id in held }.mapTo(HashSet()) { LinkSync.exactOf(it.artist, it.title) }
        library.forEach { if (LinkSync.exactOf(it.artist, it.title) in heldSongs) held += it.id }
        return held
    }

    private val braces = Regex("""\{[^\}]*\}""") // Android's regex (ICU) refuses a bare "}"; Java's doesn't

    /**
     * [songKey] loosened: the title up to its first bracket or brace (what follows is notes, often more than one: "Lullaby (uet
     * Remix) [SHE WILL] 1st +HD FC"), without video words or the way versions are written; the version words themselves stay.
     */
    fun looseKey(t: Track): String {
        val head = t.title.substringBefore('(').substringBefore('[').substringBefore('{')
        val title = if (Match.norm(head).isBlank()) t.title.replace(braces, " ") else head // "[e-]": the brackets are the title
        return Match.norm(t.artist) + "|" + Match.norm(MetaMatch.withoutVersions(title).replace(harmless, " ")) + "|" +
            MetaMatch.versionOf(t.title).sorted() + stronger.findAll(t.title).map { it.value.lowercase().replace(" ", "") }.toList().sorted()
    }

    // "Super Slowed" is another take than "Slowed" (the version words alone don't tell them apart).
    private val stronger = Regex("""\b(super|ultra|extra|hyper|very)\s+(slowed|sped|speed|reverb)""", RegexOption.IGNORE_CASE)

    /** Which song this is, for [duplicates]: artist, title, bracket note and version words (the length is checked apart). */
    fun songKey(t: Track): String = songKey(t.artist, t.title)
    fun songKey(artist: String, title: String): String = Match.norm(artist) + "|" + Match.norm(title) + "|" + note(title) + "|" + MetaMatch.versionOf(title).sorted()

    /** Two titles of the same song name the same version (both plain, both "Slowed", …). */
    /** How many groups the Duplicates page lists: the sure ones and the possible ones you haven't marked "Not the same". */
    fun duplicateGroups(library: List<Track>, notSame: Set<String>): Int = duplicates(library).size + possibleDuplicates(library, notSame).size

    /** Songs of yours that show no cover: none in the file, and none you gave them. By artist, then title. */
    fun withoutCover(library: List<Track>): List<Track> = library.filter { it.artUri.isNullOrBlank() && !LinkSync.isMissing(it.id) }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, Track::artist).thenBy(String.CASE_INSENSITIVE_ORDER, Track::title))

    fun sameVersion(a: String, b: String): Boolean = a == b || (note(a) == note(b) && MetaMatch.versionOf(a) == MetaMatch.versionOf(b))

    /**
     * [songKey] for songs written very differently on two devices: an artist named twice counts once ("PR1SVX, PR1SVX"), and spaces, dots
     * and apostrophes don't matter ("you.wont.do.shit" = "you won't do shit"). The version still does.
     */
    fun bareKey(artist: String, title: String): String =
        artist.split(',', ';', '&', '/').map { Match.norm(it).replace(" ", "") }.filter { it.isNotEmpty() }.distinct().sorted().joinToString("+") +
            "|" + Match.norm(title).replace(" ", "") + "|" + note(title).replace(" ", "") + "|" + MetaMatch.versionOf(title).sorted()

    private val brackets = Regex("""[(\[]([^)\]]*)[)\]]""")
    private val credit = Regex("""^\s*(feat|ft|featuring|with|prod)\b""", RegexOption.IGNORE_CASE)
    private val copyMark = Regex("""\s*\d{1,2}\s*""") // "Song (2)": a second copy of a file, not another take
    private val harmless = Regex("""\b(remaster(ed)?|\d{4}|official|audio|video|music|lyrics?|explicit|clean|hd|hq|mv|version)\b""", RegexOption.IGNORE_CASE)

    /**
     * What a title's brackets say beyond credits, copy numbers, remasters and video notes: "(ALT Version)" → "alt", "(feat. X)",
     * "(2)" and "[Remastered 2011]" → "". Another note means another take, even at the same length.
     */
    private fun note(title: String): String = brackets.findAll(title).map { it.groupValues[1] }
        .filterNot { credit.containsMatchIn(it) || copyMark.matches(it) }
        .map { Match.norm(it.replace(harmless, " ")) }.filter { it.isNotEmpty() }.sorted().joinToString("+")

    /**
     * Splits songs into runs whose lengths are within [within] (3 s) of the run's shortest. A song of unknown length joins only when all the
     * others are one length (it can't be told apart otherwise); several of unknown length stay together.
     */
    private fun sameLength(songs: List<Track>, within: Long = 3_000): List<List<Track>> {
        val (known, unknown) = songs.partition { it.durationMs > 0 }
        val runs = mutableListOf<MutableList<Track>>()
        for (t in known.sortedBy { it.durationMs }) {
            val run = runs.lastOrNull()
            if (run != null && t.durationMs - run.first().durationMs <= within) run += t else runs += mutableListOf(t)
        }
        if (unknown.isNotEmpty()) { if (runs.size == 1) runs[0] += unknown else runs += unknown.toMutableList() }
        return runs
    }
}
