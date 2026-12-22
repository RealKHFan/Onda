package io.github.realkhfan.onda.scan

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.ExitReports
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowActivityManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CoverCacheTest {
    private fun song(id: String, art: String?) = Track(id, id, "Tides", "Lumen Trio", "Sea", "Lumen Trio", 0, 200_000, "Music", art, "$id.mp3")

    /** Before 0.38.3 covers were kept by artist and album: every song of an album showed the first one, and a new one never came. */
    @Test fun eachSongShowsItsOwnCoverEvenInOneAlbum() {
        val dir = Files.createTempDirectory("covers").toFile()
        val red = byteArrayOf(1, 2, 3) + ByteArray(100) { 7 }
        val blue = byteArrayOf(4, 5, 6) + ByteArray(100) { 9 }
        val a = LocalScanner.cacheArt(red, dir)!!
        val b = LocalScanner.cacheArt(blue, dir)!!
        assertNotEquals("same album, different pictures", a, b)
        assertEquals("the same picture is kept once", a, LocalScanner.cacheArt(red, dir))
        assertTrue(File(Uri.parse(b).path!!).readBytes().contentEquals(blue))
        // After a scan, pictures no song has any more go.
        LocalScanner.tidyArt(dir, listOf(song("x", a), song("y", null)))
        assertTrue(File(Uri.parse(a).path!!).exists())
        assertFalse(File(Uri.parse(b).path!!).exists())
    }

    @Test fun aHangOndaNotedItselfIsInTheReport() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val f = File(ctx.filesDir, "hangs.txt")
        io.github.realkhfan.onda.data.Watchdog.at(f)
        assertNull(ExitReports.last(ctx))
        for (i in 1..9) io.github.realkhfan.onda.data.Watchdog.note("hang $i", everyThread = i == 9)
        // A playback note (0.41.0): short, kept with the rest.
        io.github.realkhfan.onda.data.Watchdog.event(ctx, "Playback stopped: ERROR_CODE_IO_UNSPECIFIED in \"Song\" at 92 s · even loudness on")
        val noted = io.github.realkhfan.onda.data.Watchdog.recorded()!!
        assertEquals("the last eight", 8, Regex("(?m)^=== ").findAll(noted).count())
        assertTrue(noted.contains("hang 3") && noted.contains("hang 9") && !noted.contains("hang 2") && noted.trimEnd().endsWith("even loudness on"))
        assertTrue("the screen's thread, where it was", noted.contains("(the screen's thread):") && noted.contains("    at "))
        assertTrue(noted.contains("Memory: ") && noted.contains("MB resident"))
        val r = ExitReports.last(ctx)!!
        assertEquals("Hung", r.reason)
        val out = ByteArrayOutputStream().also { ExitReports.write(r, it) }.toString()
        assertTrue(out.contains("Noted by Onda:") && out.contains("hang 9") && out.contains("Playback stopped"))
        io.github.realkhfan.onda.data.Watchdog.clear()
        assertNull(ExitReports.last(ctx))
    }

    @Test fun theLastFreezeCanBeSavedWithEveryThread() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val am = shadowOf(ctx.getSystemService(ActivityManager::class.java))
        io.github.realkhfan.onda.data.Watchdog.clear() // notes another test left
        assertNull(ExitReports.last(ctx))
        val now = System.currentTimeMillis()
        am.addApplicationExitInfo(ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setReason(ApplicationExitInfo.REASON_USER_REQUESTED).setTimestamp(now).build())
        assertNull("closed by you isn't a problem", ExitReports.last(ctx))
        am.addApplicationExitInfo(ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setReason(ApplicationExitInfo.REASON_ANR).setTimestamp(now - 8 * 86_400_000L).build())
        assertNull("older than a week", ExitReports.last(ctx))
        val trace = "\"main\" prio=5 tid=1 Runnable\n  at io.github.realkhfan.onda.Example.work(Example.kt:1)\n"
        am.addApplicationExitInfo(ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
            .setReason(ApplicationExitInfo.REASON_ANR).setTimestamp(now - 60_000).setDescription("user request after error")
            .setPss(400_000).setRss(1_200_000).setTraceInputStream(trace.byteInputStream()).build())
        val r = ExitReports.last(ctx)!!
        assertEquals("Froze (not responding)", r.reason)
        val out = ByteArrayOutputStream().also { ExitReports.write(r, it) }.toString()
        assertTrue(out, out.contains("Froze (not responding)") && out.contains("1171 MB resident") && out.contains(trace))
    }
}
