package io.github.realkhfan.onda.ui

import androidx.compose.material.icons.rounded.Edit
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.realkhfan.onda.core.Discovery
import io.github.realkhfan.onda.core.Grouping
import io.github.realkhfan.onda.core.RemoteAlbum
import io.github.realkhfan.onda.core.RemoteArtist
import io.github.realkhfan.onda.core.RemoteResults
import io.github.realkhfan.onda.core.RemoteTrack
import io.github.realkhfan.onda.core.Source
import io.github.realkhfan.onda.core.Track
import io.github.realkhfan.onda.data.Mixes
import io.github.realkhfan.onda.data.PlaylistStore
import io.github.realkhfan.onda.data.Subsonic
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pictures of the main screens with invented data, to look at before a build goes out (no emulator here). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {

    private fun t(n: Int, title: String, artist: String, album: String = "Tides") =
        Track("content://x/document/$n", "u$n", title, artist, album, artist, n, 201_000, "Music", null, fileName = "$title.m4a")
    private val tracks = listOf(t(1, "Paper Moon", "Velvet Hours"), t(2, "Night Drive", "Velvet Hours"), t(3, "Open Fields", "Lumen Trio", "Meadows"))
    private fun r(id: Long, title: String, artist: String, src: Source = Source.DEEZER) =
        RemoteTrack(id, title, artist, "Low Tide", null, if (src.full) null else "https://cdn/p.mp3", 200, src, ref = if (src.full) "r$id" else "")
    private val row = RemoteRowContext({ null }, setOf("dz:2"), "dz:1") {}
    private val playlists = listOf(PlaylistStore.Playlist("p1", "Road trip", tracks.map { it.id }), PlaylistStore.Playlist("p2", "Focus", emptyList()))
    private val mix = Mixes.Mix(Discovery.Kind.DAILY, "2026-11-15", listOf(r(9, "Free Song", "Coastline Kids", Source.JAMENDO), r(1, "Big Hit", "Band One"), r(2, "Other Hit", "Band Two")), listOf("Velvet Hours"))
    private val release = RemoteAlbum(5, "Never Meant to Understand", "Velvet Hours", null, "2026-11-14", "album")

    private fun shot(name: String, content: @Composable () -> Unit) =
        captureRoboImage("screenshots/$name.png") { OndaTheme { Box(Modifier.fillMaxSize().background(Bg)) { content() } } }

    @Test fun home() = shot("home") {
        HomeScreen(playlists, { null }, scanning = false, noFolders = false, onAvatar = {}, onAddFolder = {}, onOpenLiked = {}, onOpenWant = {},
            onOpenPlaylist = {}, onShuffleAll = {}, mixes = mapOf(Discovery.Kind.DAILY to mix), building = setOf(Discovery.Kind.WEEKLY),
            onOpenMix = {}, releases = listOf(release), onOpenRelease = {},
            topMixes = listOf("Velvet Hours" to null, "Coastline Kids" to null, "Lumen Trio" to null))
    }

    @Test fun library() = shot("library") {
        LibraryScreen(playlists, { null }, likedCount = 12, wantCount = 3, albums = Grouping.albums(tracks), artists = Grouping.artists(tracks),
            folders = Grouping.folders(tracks), songs = tracks, currentId = tracks[0].id, onAvatar = {}, onCreate = {}, onOpenLiked = {},
            onOpenWant = {}, onOpenSmart = {}, onOpenPlaylist = {}, onOpenAlbum = {}, onOpenArtist = {}, onOpenFolder = {},
            savedAlbums = listOf(release), followed = listOf(RemoteArtist(7, "Coastline Kids", null)),
            serverPlaylists = listOf(Subsonic.Playlist("s1", "Gym", listOf("a", "b"))), onOpenServerPlaylist = {},
            onOpenRemoteAlbum = {}, onOpenRemoteArtist = {}, onPlaySongs = { _, _ -> }, onMenu = {}, onQueue = {},
            pinned = setOf(playlists[0].id), playlistFolders = listOf(PlaylistStore.Folder("f1", "Workouts")))
    }

    @Test fun problems() {
        val now = System.currentTimeMillis()
        val log = io.github.realkhfan.onda.data.ProblemLog
        log.load(java.nio.file.Files.createTempDirectory("shot").toFile(), log.PHONE)
        log.note("download", "“Glass Harbour” by Coastline Kids couldn't be downloaded from Onda Server: HTTP 500", "x", at = now - 12 * 60_000)
        log.note("play", "“Paper Moon” stopped playing: decoding failed", "at 49 s", at = now - 5 * 3_600_000)
        log.take(io.github.realkhfan.onda.core.LinkSync.Problems(listOf(
            Subsonic.Problem(now - 3 * 60_000, "write", "Your edits couldn't be written into 1 file", null, 2, "“Low Tide”: the file looks damaged", "pc"))))
        shot("problems") { ProblemsScreen(onBack = {}, onMessage = {}) }
    }

    @Test fun stats() = shot("stats") {
        val now = System.currentTimeMillis()
        val plays = tracks.flatMapIndexed { i, t -> List(5 - i.coerceAtMost(4)) { k -> io.github.realkhfan.onda.core.Discovery.Play(t.id, t.artist, t.title, now - (i * 7 + k) * 3_600_000L) } }
        StatsScreen(plays, tracks, { id -> tracks.firstOrNull { it.id == id } }, { null }, null, onBack = {}, onOpenAlbum = { _, _, _, _ -> }, pc = "Bazzite PC")
    }

    @Test fun artist() = shot("artist") {
        RemoteArtistScreen(io.github.realkhfan.onda.core.RemoteArtist(0, "Velvet Hours", null), row, onBack = {}, onPlayList = { _, _, _ -> }, onOpenAlbum = {},
            yours = Triple(2, null) {})
    }

    @Test fun playlist() = shot("playlist") {
        TrackListScreen("Road trip", "Playlist · 5 songs", null, tracks + io.github.realkhfan.onda.core.LinkSync.missingTrack("~song:Coastline Kids\u001FOnly on the PC")!!, "Playlist", "p1", null, onBack = {}, onMenu = {}, onQueue = {},
            description = "Songs for the long drive north", previews = listOf(r(1, "Big Hit", "Band One"), r(3, "Free Song", "Coastline Kids", Source.AUDIUS)), row = row,
            onDownload = {}, onMove = { _, _ -> }, more = listOf(MenuAction("Edit details", androidx.compose.material.icons.Icons.Rounded.Edit) {}),
            onAddTo = {}, onRemove = {},
            below = { recommended(listOf(r(5, "Similar Song", "Band Two")), row, onRefresh = {}, onAdd = {}, onPlay = { _, _ -> }) })
    }

    @Test fun duplicates() = shot("duplicates") {
        DuplicatesScreen(listOf(listOf(tracks[0], tracks[0].copy(id = "srv:9"))), mapOf(tracks[0].id to 4), hiddenCount = 2, currentId = null,
            onBack = {}, onPlay = {}, onHide = {}, onShowHidden = {})
    }

    @Test fun recentSearches() = shot("search_recent") {
        SearchScreen("", {}, SearchState.Idle, RemoteResults(), row, null, {}, {}, {}, {}, recent = listOf("velvet hours", "paper moon"))
    }

    @Test fun searchTab() = shot("search_artists") {
        SearchScreen("velvet", {}, SearchState.Done, RemoteResults(tracks = listOf(r(1, "Paper Moon", "Velvet Hours")),
            artists = listOf(RemoteArtist(3, "Velvet Hours", null), RemoteArtist(4, "Velvet Underground Tribute", null))),
            row, null, {}, {}, {}, {})
    }

    @Test fun mix() = shot("mix") {
        MixScreen(Discovery.Kind.DAILY, mix, building = false, problem = null, noTaste = false, row = row, onBack = {}, onPlayList = { _, _ -> }, onRetry = {})
    }

    @Test fun search() = shot("search") {
        SearchScreen("velvet", {}, SearchState.Done,
            RemoteResults(tracks = listOf(r(1, "Paper Moon", "Velvet Hours"), r(2, "Night Drive", "Velvet Hours")),
                artists = listOf(RemoteArtist(3, "Velvet Hours", null)), albums = listOf(release),
                free = listOf(r(4, "Velvet Sky", "Coastline Kids", Source.OPENVERSE)), freeAlbums = listOf(release.copy(source = Source.ARCHIVE, ref = "np"))),
            row, null, {}, {}, {}, {})
    }

    @Test fun settings() = shot("settings") {
        SettingsScreen(listOf("content://com.android.externalstorage.documents/tree/primary%3AMusic"), scanning = false, appleOn = true,
            onAppleChange = {}, freeOn = true, onFreeChange = {}, jamendoId = "", onJamendoChange = {}, matchRunning = false,
            onMatch = {}, onViewMatch = {}, onRename = {}, onImport = {}, onBack = {})
    }

    @Test fun history() = shot("history") {
        val now = System.currentTimeMillis()
        HistoryScreen(listOf(
            io.github.realkhfan.onda.core.Discovery.Play(tracks[0].id, tracks[0].artist, tracks[0].title, now - 3_600_000),
            io.github.realkhfan.onda.core.Discovery.Play("", "Coastline Kids", "Only on the PC", now - 600_000),
        ), { id -> tracks.firstOrNull { it.id == id } }, null) {}
    }

    @Test fun want() = shot("want") {
        // As after the first export: the file is remembered.
        io.github.realkhfan.onda.data.Prefs.setWantFile(androidx.test.core.app.ApplicationProvider.getApplicationContext(), "content://x/document/want.txt")
        WantScreen(listOf(r(1, "Big Hit", "Band One"), r(2, "Other Hit", "Band Two")), row, onBack = {}, onPlay = {})
    }

    @Test fun detailsFromSpotify() = shot("details_from_spotify") {
        val d = io.github.realkhfan.onda.core.SpotifyImport.Details(t(3, "Intro", "Unknown artist"), "Intro", "Alpha", "First")
        io.github.realkhfan.onda.data.SpotifyMatch.show(io.github.realkhfan.onda.core.SpotifyImport.Matching(listOf(
            io.github.realkhfan.onda.core.SpotifyImport.Details(t(1, "All Humans Are Menhera", "Takayan", "Unknown album"), "All humans are Menhera", "takayan", "Menhera EP"),
            io.github.realkhfan.onda.core.SpotifyImport.Details(t(2, "THE FLOOR IS LAVA", "DAEGHO"), "THE FLOOR IS LAVA!", "Daegho", "LAVA"),
        ), 4, listOf(io.github.realkhfan.onda.core.SpotifyImport.Unsure(d.from, listOf(d, d.copy(artist = "Beta", album = "Second")))),
            listOf(t(4, "Track 07", "Unknown artist")), listOf(io.github.realkhfan.onda.core.SpotifyImport.Song("Far Away", "Coastline Kids", "Shore"))))
        SpotifyDetailsScreen(onBack = {}, onRename = {}, onWrite = {}, onExport = { _, _ -> })
    }

    @Test fun protonDriveWithSearch() = shot("proton_drive_search") {
        ProtonScreen(tracks, fromServer = true, pc = null, player = null, onBack = {}, onMenu = {}, onQueue = {}, onGetAll = {})
    }

    @Test fun playlistWithSongsYouDontOwn() = shot("playlist_not_owned") {
        TrackListScreen("Every song", "Playlist · 5 songs", null, tracks, "Playlist", "p1", null, onBack = {}, onMenu = {}, onQueue = {},
            previews = listOf(r(1, "Big Hit", "Band One"), r(2, "Other Hit", "Band Two")), row = row, onExportPreviews = {})
    }
}
