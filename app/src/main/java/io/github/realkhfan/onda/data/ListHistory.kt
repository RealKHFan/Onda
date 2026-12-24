package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import org.json.JSONObject
import java.io.File

/**
 * Your playlists and Liked Songs as they were before a sync changed their songs (the newest [KEEP]), so a sync that went wrong can be
 * undone. Kept by song, not by this device's ids: files renamed since are still found.
 */
class ListHistory(private val dir: File) {
    class Entry(val file: File, val at: Long, val playlists: Int, val songs: Int, val left: Int)

    /** Keeps [before] when [after] holds other songs; returns how many left the lists. */
    fun keep(before: LinkSync.Snapshot, after: LinkSync.Snapshot, at: Long = System.currentTimeMillis()): Int {
        val left = left(before, after)
        if (left == 0 && count(before) == count(after)) return 0
        runCatching {
            dir.mkdirs()
            // Only the lists: no login, history or edits in these files.
            val lists = LinkSync.Snapshot(playlists = before.playlists, folders = before.folders, liked = before.liked, catalog = before.catalog)
            File(dir, "$at.tmp").apply { writeText(JSONObject().put("at", at).put("left", left).put("lists", LinkSync.toJson(lists)).toString()) }.renameTo(File(dir, "$at.json"))
            files().drop(KEEP).forEach { it.delete() }
        }
        return left
    }

    fun entries(): List<Entry> = files().mapNotNull { f ->
        runCatching {
            val o = JSONObject(f.readText())
            val s = LinkSync.fromJson(o.getJSONObject("lists"))
            Entry(f, o.getLong("at"), s.playlists.size, count(s), o.optInt("left"))
        }.getOrNull()
    }

    fun read(e: Entry): LinkSync.Snapshot? = runCatching { LinkSync.fromJson(JSONObject(e.file.readText()).getJSONObject("lists")) }.getOrNull()

    private fun files() = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedByDescending { it.name.removeSuffix(".json").toLongOrNull() ?: 0 }
    private fun count(s: LinkSync.Snapshot) = s.playlists.sumOf { it.songs.size } + s.liked.size

    /** Songs that leave a list (a playlist deleted counts all of its songs). */
    private fun left(before: LinkSync.Snapshot, after: LinkSync.Snapshot): Int {
        fun ids(l: List<LinkSync.Song>) = l.mapTo(HashSet()) { it.srv ?: it.exact }
        val now = after.playlists.associate { it.id to ids(it.songs) }
        return before.playlists.sumOf { p -> (ids(p.songs) - now[p.id].orEmpty()).size } + (ids(before.liked) - ids(after.liked)).size
    }

    companion object {
        const val KEEP = 10
        const val MANY = 10

        /** A sync that takes [MANY] songs or more out of your lists is worth a look, with where to undo it. */
        fun noteIfMany(left: Int, where: String) {
            if (left >= MANY) ProblemLog.note("link", "A sync took many songs out of your playlists or Liked Songs. If you didn't do that on the other " +
                "device: $where → Playlists before a sync… puts them back.", "$left songs")
        }

        /** "23 Dec, 16:11 · 4 playlists, 212 songs · that sync took 2 out". */
        fun label(e: Entry): String = java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(e.at)) +
            " · ${e.playlists} ${if (e.playlists == 1) "playlist" else "playlists"}, ${e.songs} ${if (e.songs == 1) "song" else "songs"}" +
            if (e.left > 0) " · that sync took ${e.left} out" else ""
    }
}
