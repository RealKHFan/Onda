package io.github.realkhfan.onda.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Backlog 24 and 23: New playlist and New folder side by side in the Library's header; "Import a playlist file" only in Settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LibraryHeaderTest {
    @get:Rule val rule = createComposeRule()

    @Test fun newPlaylistAndNewFolderAreTogether() {
        var made = ""
        rule.setContent {
            LibraryScreen(emptyList(), { null }, likedCount = 0, wantCount = 0, albums = emptyList(), artists = emptyList(), folders = emptyList(),
                songs = emptyList(), currentId = null, onAvatar = {}, onCreate = { made += "playlist " }, onOpenLiked = {}, onOpenWant = {},
                onOpenSmart = {}, onOpenPlaylist = {}, onOpenAlbum = {}, onOpenArtist = {}, onOpenFolder = {}, savedAlbums = emptyList(),
                followed = emptyList(), serverPlaylists = emptyList(), onOpenServerPlaylist = {}, onOpenRemoteAlbum = {}, onOpenRemoteArtist = {},
                onPlaySongs = { _, _ -> }, onMenu = {}, onQueue = {}, onNewPlaylistFolder = { made += "folder" })
        }
        val folder = rule.onNodeWithContentDescription("New folder").fetchSemanticsNode().boundsInRoot
        val playlist = rule.onNodeWithContentDescription("Create playlist").fetchSemanticsNode().boundsInRoot
        assertEquals(folder.top, playlist.top, 1f) // one row, side by side
        assertTrue(playlist.left - folder.right < 24f)
        rule.onNodeWithContentDescription("New folder").performClick()
        rule.onNodeWithContentDescription("Create playlist").performClick()
        assertEquals("folderplaylist ", made)
        assertEquals(0, rule.onAllNodesWithText("Import a playlist file").fetchSemanticsNodes().size)
    }
}
