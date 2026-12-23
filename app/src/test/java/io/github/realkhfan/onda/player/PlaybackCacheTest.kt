package io.github.realkhfan.onda.player

import android.net.Uri
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import io.github.realkhfan.onda.ui.sizeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.nio.file.Files

/** Backlog 18 (user: "I see almost all the time 1000 from 1024MB cache"): a smaller, adjustable cache that also empties by age. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackCacheTest {
    private fun span(key: String, length: Long, touched: Long) = CacheSpan(key, 0, length, touched, null)

    @Test fun theLeastRecentlyPlayedLeaveFirst() {
        val spans = java.util.TreeSet(oldestFirst).apply { add(span("new", 300, 30)); add(span("old", 300, 10)); add(span("mid", 300, 20)) }
        assertEquals(listOf("old"), overLimit(spans, size = 900, required = 0, max = 600).map { it.key })
        assertEquals(listOf("old", "mid"), overLimit(spans, size = 900, required = 200, max = 600).map { it.key })
        assertEquals(emptyList<String>(), overLimit(spans, size = 900, required = 0, max = 1000).map { it.key })
    }

    @Test fun sizesReadPlainly() {
        assertEquals(listOf("256 MB", "512 MB", "1 GB", "2 GB"), PlaybackCache.SIZES_MB.map(::sizeLabel))
    }

    /** A real Media3 cache: a smaller size drops the oldest songs; songs not played for two weeks go even with room left. */
    @Test fun aRealCacheKeepsToItsSizeAndAge() {
        val ctx = RuntimeEnvironment.getApplication()
        val e = SizedEvictor(1_000_000)
        val cache = SimpleCache(Files.createTempDirectory("onda-cache").toFile(), e, StandaloneDatabaseProvider(ctx))
        try {
            fun keep(name: String) {
                val source = CacheDataSource(cache, ByteArrayDataSource(ByteArray(300_000) { it.toByte() }))
                CacheWriter(source, DataSpec(Uri.parse("https://songs.example/$name")), null, null).cache()
                Thread.sleep(5) // a later "last played"
            }
            keep("a"); keep("b"); keep("c")
            assertEquals(900_000L, cache.cacheSpace)
            keep("d") // over 1 MB: the least recently played one goes
            assertFalse("https://songs.example/a" in cache.keys)
            assertEquals(setOf("https://songs.example/b", "https://songs.example/c", "https://songs.example/d"), cache.keys)
            // Settings: a smaller size.
            e.maxBytes = 650_000
            synchronized(cache) { e.evict(cache, 0) }
            assertEquals(setOf("https://songs.example/c", "https://songs.example/d"), cache.keys)
            // Played just now: two weeks back, nothing is that old.
            synchronized(cache) { e.dropUntouchedBefore(cache, System.currentTimeMillis() - PlaybackCache.MAX_AGE_MS) }
            assertEquals(2, cache.keys.size)
            // Two weeks later, untouched since: they go, with room left.
            synchronized(cache) { e.dropUntouchedBefore(cache, System.currentTimeMillis() + 1) }
            assertTrue(cache.keys.isEmpty())
            assertEquals(0L, e.size)
        } finally {
            cache.release()
        }
    }
}
