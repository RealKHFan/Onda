package io.github.realkhfan.onda.data

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "Heart button" in Settings: kept, synced with the PC as a shared setting, and in backups. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HeartSettingTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun keptSyncedAndBackedUp() {
        assertEquals(emptyList<String>(), Prefs.heartTo(ctx)) // nothing chosen: the heart opens Add to playlist
        Prefs.setHeartTo(ctx, listOf("liked", "gym"))
        assertEquals("liked,gym", Prefs.shared(ctx)["heartTo"])
        // From the PC: a change, and "none" (empty) is a choice too.
        assertTrue("heartTo" in Prefs.applyShared(ctx, Prefs.shared(ctx) + ("heartTo" to "car")))
        assertEquals(listOf("car"), Prefs.heartTo(ctx))
        Prefs.applyShared(ctx, Prefs.shared(ctx) + ("heartTo" to ""))
        assertEquals(emptyList<String>(), Prefs.heartTo(ctx))
        // A PC before this setting sends none: yours stays.
        Prefs.setHeartTo(ctx, listOf("liked"))
        Prefs.applyShared(ctx, Prefs.shared(ctx) - "heartTo")
        assertEquals(listOf("liked"), Prefs.heartTo(ctx))
        val backup = Prefs.export(ctx)
        Prefs.setHeartTo(ctx, emptyList())
        Prefs.import(ctx, backup)
        assertEquals(listOf("liked"), Prefs.heartTo(ctx))
    }

    /** The full player's heart on the phone: adds where Settings says, Undo takes it out, and in all of them it opens the picker. */
    @Test fun theHeartAddsWhereSettingsSays() {
        PlaylistStore.load(ctx)
        val gym = PlaylistStore.createPlaylist("Gym")
        val id = "content://music/77"
        if (id in PlaylistStore.liked.value) PlaylistStore.toggleLike(id)
        try {
            assertEquals(null, PlaylistStore.heart(id, emptyList())) // nothing chosen: the picker
            assertEquals(false, PlaylistStore.hearted(id, listOf("liked", gym)))
            val (note, undo) = PlaylistStore.heart(id, listOf("liked", gym))!!
            assertEquals("Added to Liked Songs, Gym", note)
            assertTrue(id in PlaylistStore.liked.value && id in PlaylistStore.playlists.value.first { it.id == gym }.trackIds)
            assertTrue(PlaylistStore.hearted(id, listOf(gym)))
            assertEquals(null, PlaylistStore.heart(id, listOf("liked", gym))) // in all of them: the picker, to take it out
            undo()
            assertTrue(id !in PlaylistStore.liked.value && id !in PlaylistStore.playlists.value.first { it.id == gym }.trackIds)
            // Already liked: only the playlist is added, and Undo leaves the like alone.
            PlaylistStore.toggleLike(id)
            val (note2, undo2) = PlaylistStore.heart(id, listOf("liked", gym))!!
            assertEquals("Added to Gym", note2)
            undo2()
            assertTrue(id in PlaylistStore.liked.value)
            // A chosen playlist that was deleted is skipped.
            PlaylistStore.deletePlaylist(gym)
            assertEquals(null, PlaylistStore.heart(id, listOf(gym)))
        } finally {
            PlaylistStore.playlists.value.firstOrNull { it.id == gym }?.let { PlaylistStore.deletePlaylist(gym) }
            if (id in PlaylistStore.liked.value) PlaylistStore.toggleLike(id)
        }
    }
}
