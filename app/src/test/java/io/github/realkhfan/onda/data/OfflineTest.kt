package io.github.realkhfan.onda.data

import androidx.test.core.app.ApplicationProvider
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A playlist kept offline: its Drive songs downloaded into Onda's own storage, played from there, dropped when not wanted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OfflineTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun t(id: String) = Track("srv:$id", "", "Song $id", "Dunes", "Sand", "Dunes", 0, 0, "", null)

    @Test fun aKeptSongIsDownloadedAgainWhenItsFileIsWrittenOnTheServer() {
        var song = ByteArray(4000) { 1 }
        MockOndaServer("0.1.14").use { s ->
            s.file = { method, _ -> if (method == "download") song else null }
            val cfg = Subsonic.Config(s.url, "tim", "t", "s")
            Offline.load(ctx)
            Offline.clear(ctx)
            Prefs.setMobileDownloads(ctx, true)
            assertNull(Offline.sync(ctx, setOf("srv:a"), listOf(t("a")), cfg, { "aaaaaaaa" }) { "mp3" })
            runBlocking { Downloads.run(Robolectric.buildService(DownloadService::class.java).create().get()) }
            assertTrue(Offline.files.value.getValue("a").readBytes().contentEquals(song))
            // The same version: nothing to do.
            val asked = s.called("download").size
            assertNull(Offline.sync(ctx, setOf("srv:a"), listOf(t("a")), cfg, { "aaaaaaaa" }) { "mp3" })
            runBlocking { Downloads.run(Robolectric.buildService(DownloadService::class.java).create().get()) }
            assertEquals(asked, s.called("download").size)
            assertFalse(Offline.stale("a", "aaaaaaaa"))
            // Written since (new details, a cover): fetched again; the old copy played until then.
            song = ByteArray(6000) { 2 }
            assertTrue(Offline.stale("a", "bbbbbbbb"))
            assertNull(Offline.sync(ctx, setOf("srv:a"), listOf(t("a")), cfg, { "bbbbbbbb" }) { "mp3" })
            runBlocking { Downloads.run(Robolectric.buildService(DownloadService::class.java).create().get()) }
            assertTrue(Offline.files.value.getValue("a").readBytes().contentEquals(song))
            assertFalse(Offline.stale("a", "bbbbbbbb"))
            assertTrue("kept across a restart", Offline.load(ctx).let { !Offline.stale("a", "bbbbbbbb") && Offline.stale("a", "cccccccc") })
            Offline.clear(ctx)
        }
    }

    @Test fun driveSongsOfAKeptListArePlayedFromThePhoneAndGoWhenNotWanted() {
        val song = ByteArray(5000) { (it % 251).toByte() }
        MockOndaServer("0.1.7").use { s ->
            s.file = { method, q -> if (method == "download" && q["id"] != "gone") song else null }
            s.answer = { method, _ -> if (method == "download") s.failed("Not found.") else null }
            val cfg = Subsonic.Config(s.url, "tim", "t", "s")
            Offline.load(ctx)
            Prefs.setMobileDownloads(ctx, true)
            Offline.set(ctx, "pl1", true)
            assertEquals(setOf("pl1"), Offline.lists.value)
            // Two songs wanted, one the server can't give.
            assertNull(Offline.sync(ctx, setOf("srv:a", "srv:gone"), listOf(t("a"), t("gone")), cfg) { "mp3" })
            runBlocking { Downloads.run(Robolectric.buildService(DownloadService::class.java).create().get()) }
            assertEquals(setOf("a"), Offline.files.value.keys)
            val f = Offline.files.value.getValue("a")
            assertTrue(f.readBytes().contentEquals(song) && f.name == "a.mp3")
            assertFalse(File(f.path + ".part").exists())
            // Played from the file, also without the server.
            assertEquals(android.net.Uri.fromFile(f).toString(), Server.toTracks(listOf(Subsonic.Song("a", "Song a", "Dunes", "Sand", "Dunes", 0, 0, null)), cfg, 0).single().uri)
            // Taken out of the list (or the list turned off): the file goes.
            Offline.sync(ctx, emptySet(), emptyList(), cfg) { "mp3" }
            assertTrue(Offline.files.value.isEmpty())
            assertFalse(f.exists())
            Offline.clear(ctx)
            assertTrue(Offline.lists.value.isEmpty())
        }
    }

    @Test fun aSongFileThatStoppedMidwayIsCleanedUpAtStart() {
        val dir = File(ctx.filesDir, "offline").apply { mkdirs() }
        File(dir, "b.flac.part").writeText("half")
        File(dir, "c.flac").writeText("whole")
        Offline.load(ctx)
        assertEquals(setOf("c"), Offline.files.value.keys)
        assertFalse(File(dir, "b.flac.part").exists())
        Offline.clear(ctx)
    }
}
