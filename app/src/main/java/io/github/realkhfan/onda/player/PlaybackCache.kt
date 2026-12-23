package io.github.realkhfan.onda.player

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import io.github.realkhfan.onda.data.Prefs
import java.io.File
import java.util.TreeSet

/**
 * Streamed songs are kept so replays and seeking cost no data: up to the size set in Settings (512 MB at first), the least
 * recently played out first, and songs not played for [MAX_AGE_MS] leave by themselves. Downloads aren't part of it. Android may clear it.
 */
@UnstableApi
object PlaybackCache {
    val SIZES_MB = listOf(256, 512, 1024, 2048)
    const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    private var cache: SimpleCache? = null
    private var evictor: SizedEvictor? = null

    /** One instance per folder for the whole run (a second one on the same folder would throw). */
    @Synchronized
    fun get(context: Context): SimpleCache = cache ?: SizedEvictor(Prefs.cacheMb(context).toLong() shl 20).let { e ->
        evictor = e
        SimpleCache(File(context.cacheDir, "media"), e, StandaloneDatabaseProvider(context.applicationContext))
    }.also { cache = it }

    /** A new size from Settings; songs over it leave now (call off the main thread). */
    fun setLimit(context: Context, mb: Int) {
        Prefs.setCacheMb(context, mb)
        val c = get(context)
        val e = evictor ?: return
        e.maxBytes = mb.toLong() shl 20
        synchronized(c) { e.evict(c, 0) } // the cache's own lock, as when it calls the evictor itself
    }

    /** Songs not played for two weeks leave, even with room left (when Onda starts and Settings opens; off the main thread). */
    fun tidy(context: Context, now: Long = System.currentTimeMillis()) {
        val c = get(context)
        val e = evictor ?: return
        synchronized(c) { e.dropUntouchedBefore(c, now - MAX_AGE_MS) }
    }

    /** Deezer preview links carry a fresh signature each time; the same song is the same file without it. */
    fun key(url: String): String = if (".dzcdn.net/" in url) url.substringBefore('?') else url

    /**
     * Once, after updating to 0.41.0: songs kept before then may be the start of an old file joined to the rest of a newer one
     * (they broke off at the same spot every time); since then a file's version is in its address, so that can't happen again.
     */
    fun clearOldOnce(context: Context) {
        val mark = File(context.filesDir, "playback-cache-versioned")
        if (mark.exists()) return
        runCatching { clear(context) }
        runCatching { mark.writeText("1") }
    }

    /** The whole song at [url] is kept here (it plays without the server). */
    fun whole(context: Context, url: String): Boolean = runCatching {
        val c = get(context)
        val key = key(url)
        val length = androidx.media3.datasource.cache.ContentMetadata.getContentLength(c.getContentMetadata(key))
        length > 0 && c.isCached(key, 0, length)
    }.getOrDefault(false)

    fun clear(context: Context) {
        val c = get(context)
        c.keys.toList().forEach { runCatching { c.removeResource(it) } }
    }
}

/** Least recently played first (then by song and place, so no two spans tie). */
@UnstableApi
internal val oldestFirst = Comparator<CacheSpan> { a, b ->
    if (a.lastTouchTimestamp != b.lastTouchTimestamp) a.lastTouchTimestamp.compareTo(b.lastTouchTimestamp) else a.compareTo(b)
}

/** The spans to drop, oldest first, so [required] more bytes fit under [max]. */
@UnstableApi
internal fun overLimit(oldestFirst: Iterable<CacheSpan>, size: Long, required: Long, max: Long): List<CacheSpan> {
    var left = size
    val out = ArrayList<CacheSpan>()
    for (s in oldestFirst) {
        if (left + required <= max) break
        out += s; left -= s.length
    }
    return out
}

/** Media3's least-recently-used evictor with a size that can change while Onda runs, and an age limit. */
@UnstableApi
internal class SizedEvictor(@Volatile var maxBytes: Long) : CacheEvictor {
    private val spans = TreeSet(oldestFirst)
    var size = 0L; private set

    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() {}
    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) { if (length != C.LENGTH_UNSET.toLong()) evict(cache, length) }
    override fun onSpanAdded(cache: Cache, span: CacheSpan) { spans.add(span); size += span.length; evict(cache, 0) }
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) { if (spans.remove(span)) size -= span.length }
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) { onSpanRemoved(cache, oldSpan); onSpanAdded(cache, newSpan) }

    fun evict(cache: Cache, required: Long) = overLimit(spans, size, required, maxBytes).forEach { runCatching { cache.removeSpan(it) } }

    fun dropUntouchedBefore(cache: Cache, before: Long) = spans.takeWhile { it.lastTouchTimestamp < before }.forEach { runCatching { cache.removeSpan(it) } }
}
