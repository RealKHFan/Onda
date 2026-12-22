package io.github.realkhfan.onda.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File

/** Streamed songs are kept (up to 1 GB, oldest out first) so replays and seeking cost no data. Android may clear it. */
@UnstableApi
object PlaybackCache {
    const val MAX_BYTES = 1L shl 30
    private var cache: SimpleCache? = null

    /** One instance per folder for the whole run (a second one on the same folder would throw). */
    @Synchronized
    fun get(context: Context): SimpleCache = cache ?: SimpleCache(
        File(context.cacheDir, "media"), LeastRecentlyUsedCacheEvictor(MAX_BYTES), StandaloneDatabaseProvider(context.applicationContext),
    ).also { cache = it }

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
