package io.github.realkhfan.onda.core

object Queues {
    /**
     * The playable ones of [items], and where [start] lands among them: the song picked, else the next one that can play, else
     * the first (a shuffle that picked a greyed song started every time at the list's first song). Null: none can play.
     */
    fun <T> pick(items: List<T>, start: Int, ok: (T) -> Boolean): Pair<List<T>, Int>? {
        val kept = items.withIndex().filter { ok(it.value) }
        if (kept.isEmpty()) return null
        val at = kept.indexOfFirst { it.index >= start }.let { if (it < 0) 0 else it }
        return kept.map { it.value } to at
    }
}
