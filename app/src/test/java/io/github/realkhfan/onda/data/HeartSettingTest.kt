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
}
