package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.core.Track
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A song list's columns, left to right as they show; a click on one cycles it ascending → descending → off, like Spotify's. */
enum class Col(val label: String) { TITLE("Title"), ARTIST("Artist"), ALBUM("Album"), ADDED("Date added"), PLAYS("Plays"), LENGTH("Length") }

/** The sorting columns, true = ascending. */
internal typealias Sorting = Map<Col, Boolean>

internal fun cycle(on: Sorting, c: Col): Sorting = when (on[c]) {
    null -> on + (c to true)
    true -> on + (c to false)
    false -> on - c
}

/** The order the sorting columns apply in: left first, except that Artist leads Title (they share a column: artists, then titles A–Z). */
internal fun precedence(on: Sorting): List<Col> =
    Col.entries.filter { it in on }.let { l -> if (Col.TITLE in on && Col.ARTIST in on) listOf(Col.ARTIST) + (l - Col.ARTIST) else l }

/** Several columns sort at once ([precedence]); none = the list's own order. Ties keep the list's order. */
internal fun sorted(tracks: List<Track>, on: Sorting, plays: Map<String, Int>, added: Map<String, Long> = emptyMap()): List<Track> {
    if (on.isEmpty()) return tracks
    val cmp = precedence(on).map { c ->
        val k: Comparator<Track> = when (c) {
            Col.TITLE -> compareBy { it.title.lowercase() }
            Col.ARTIST -> compareBy { it.artist.lowercase() }
            Col.ALBUM -> compareBy { it.album.lowercase() }
            Col.ADDED -> compareBy { added[it.id] ?: 0L }
            Col.PLAYS -> compareBy { plays[it.id] ?: 0 }
            Col.LENGTH -> compareBy { it.durationMs }
        }
        if (on.getValue(c)) k else k.reversed()
    }.reduce { a, b -> a.thenComparing(b) }
    // An album's songs stay in their track order (whichever way the albums go), after every column you picked.
    return tracks.sortedWith(if (Col.ALBUM in on) cmp.thenBy { it.trackNo } else cmp)
}

private val day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

/** "12 Dec 2026", or nothing when Onda doesn't know when the song came. */
internal fun addedOn(ms: Long?): String = if (ms == null || ms <= 0) "" else day.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
