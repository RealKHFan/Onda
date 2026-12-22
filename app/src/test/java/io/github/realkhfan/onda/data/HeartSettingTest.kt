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

    /** The heart is filled when the song is liked or in a chosen playlist (the heart itself now always opens the picker). */
    @Test fun theHeartShowsWhenTheSongIsInAChosenPlace() {
        PlaylistStore.load(ctx)
        val gym = PlaylistStore.createPlaylist("Gym")
        val id = "content://music/77"
        if (id in PlaylistStore.liked.value) PlaylistStore.toggleLike(id)
        try {
            assertEquals(false, PlaylistStore.hearted(id, listOf("liked", gym)))
            PlaylistStore.addToPlaylist(gym, listOf(id))
            assertTrue(PlaylistStore.hearted(id, listOf(gym)))
            assertEquals(false, PlaylistStore.hearted(id, emptyList()))
            PlaylistStore.toggleLike(id)
            assertTrue(PlaylistStore.hearted(id, emptyList()))
        } finally {
            PlaylistStore.playlists.value.firstOrNull { it.id == gym }?.let { PlaylistStore.deletePlaylist(gym) }
            if (id in PlaylistStore.liked.value) PlaylistStore.toggleLike(id)
        }
    }
}
