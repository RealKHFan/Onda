package io.github.realkhfan.onda.desktop

import androidx.compose.runtime.mutableStateListOf

/**
 * Browser-like page history: back and forward through every page, sidebar pages included, up to [max] steps each way (the
 * mouse's side buttons, Alt+← / Alt+→, Esc). Each visit has its own [Entry.key] for its saved state (scroll and the like): a
 * sidebar page reused the key of the one before it, so its state was never saved and Settings came back at the top.
 */
class History<V>(first: V, private val max: Int = 5) {
    /** [root]: the sidebar page this one was opened from (what the sidebar highlights). */
    data class Entry<V>(val view: V, val root: V, val key: String)

    private var made = 0
    private fun entry(v: V, root: V) = Entry(v, root, "page${made++}")

    /** Visited pages; the last is the one shown. */
    val pages = mutableStateListOf(entry(first, first))
    /** Pages gone back from, nearest first. */
    val ahead = mutableStateListOf<Entry<V>>()

    /** Called with the key of a visit no step can reach any more, so its saved state goes. */
    var forget: (String) -> Unit = {}

    val current: Entry<V> get() = pages.last()
    val canBack: Boolean get() = pages.size > 1
    val canForward: Boolean get() = ahead.isNotEmpty()

    /** A sidebar page (a new branch of the history; the same page again does nothing). */
    fun go(v: V) { if (current.view != v) open(entry(v, v)) }

    /** A page opened from the one shown. */
    fun push(v: V) = open(entry(v, current.root))

    fun back(): Boolean {
        if (!canBack) return false
        ahead.add(0, pages.removeAt(pages.lastIndex))
        while (ahead.size > max) forget(ahead.removeAt(ahead.lastIndex).key)
        return true
    }

    fun forward(): Boolean {
        if (!canForward) return false
        pages.add(ahead.removeAt(0))
        trim()
        return true
    }

    private fun open(e: Entry<V>) {
        ahead.forEach { forget(it.key) }
        ahead.clear()
        pages.add(e)
        trim()
    }

    private fun trim() { while (pages.size > max + 1) forget(pages.removeAt(0).key) }
}
