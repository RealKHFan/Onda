package io.github.realkhfan.onda.player

import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import io.github.realkhfan.onda.scan.MusicLibrary
import io.github.realkhfan.onda.data.Overrides
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.common.Player
import androidx.media3.common.MediaItem
import android.content.Intent
import androidx.media3.common.AudioAttributes
import io.github.realkhfan.onda.data.PlayLog
import io.github.realkhfan.onda.data.Prefs
import androidx.media3.common.C
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.common.PlaybackException
import io.github.realkhfan.onda.data.Watchdog
import io.github.realkhfan.onda.data.Server
import io.github.realkhfan.onda.data.Subsonic
import io.github.realkhfan.onda.data.Http
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import io.github.realkhfan.onda.data.AppData
import io.github.realkhfan.onda.data.Loudness
import io.github.realkhfan.onda.data.Resume
import io.github.realkhfan.onda.data.Link
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject

/** Background playback with a media-style notification, lock-screen, Bluetooth and Android Auto. */
class PlaybackService : MediaLibraryService() {

    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // The service can start without the Activity (e.g. Bluetooth resume), so set this here too.
        System.setProperty("http.agent", "Onda") // default would send the phone model to preview/art servers
        AppData.load(this) // a car can start Onda without its screen
        PreviewResolver.freeSources = { Prefs.freeSearch(this) to Prefs.jamendoId(this) }
        // Previews queued as "dzpreview:<id>" get a fresh link right before they load.
        // Streams (http/https) go through the playback cache; your files are read directly.
        PlaybackCache.clearOldOnce(this)
        kotlin.concurrent.thread(name = "Onda cache tidy") { runCatching { PlaybackCache.tidy(applicationContext) } } // songs unplayed for 2 weeks go
        Reach.whole = { PlaybackCache.whole(this, it) }
        val cached = CacheDataSource.Factory()
            .setCache(PlaybackCache.get(this))
            .setUpstreamDataSourceFactory(DefaultHttpDataSource.Factory())
            .setCacheKeyFactory { spec -> PlaybackCache.key(spec.uri.toString()) }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        // Songs from your PC ("ondalink:") are read over the link.
        val sources = ResolvingDataSource.Factory(RoutingDataSource.Factory(DefaultDataSource.Factory(this, cached)), PreviewResolver)
        val music = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(sources))
            .setAudioAttributes(music, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exo = player
        // Crossfade's second player: the next song's first seconds (audio focus stays with the main player).
        val helper = ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(sources)).setAudioAttributes(music, false).build()
        crossfade = Crossfade(player, helper, scope, { Prefs.crossfade(this) }) { item ->
            if (!Prefs.normalize(this)) 1f else Math.pow(10.0, Loudness.gainDb(item.mediaId, emptyList()) / 20).coerceAtMost(1.0).toFloat()
        }.also { it.start() }
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // Leaving a long song: remember where (a song that ended by itself starts over next time).
                lastId?.let { id -> if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) Resume.left(id, 0, lastDur) else Resume.left(id, lastPos, lastDur) }
                lastId = mediaItem?.mediaId; lastPos = 0; lastDur = 0
                mediaItem?.mediaId?.let { id -> Resume.at(id).takeIf { it > 0 }?.let { player.seekTo(it) } }
                levelFor(mediaItem?.mediaId)
                Effects.check()
                extendIfEnding(player)
            }
            override fun onAudioSessionIdChanged(audioSessionId: Int) = Effects.attach(audioSessionId)
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) remember(player) else failedInRow = 0
            }
            override fun onPlayerError(error: PlaybackException) = recover(player, error)
        })
        // A new audio output (another format, after an error): the loudness boost is looked at again.
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, config: AudioSink.AudioTrackConfig) {
                Effects.check()
                if (config.offload) Watchdog.event(this@PlaybackService, "Audio went to the phone's offload path (effects don't apply there) · ${Effects.describe()}")
            }
            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                Watchdog.event(this@PlaybackService, "Audio output error: ${audioSinkError.message} · ${Effects.describe()}")
                io.github.realkhfan.onda.data.ProblemLog.note("play", "The phone's audio output had an error", "${audioSinkError.message} · ${Effects.describe()}")
            }
        })
        player.addListener(PlayCounter(player) { item -> // counts with the screen closed too
            PlayLog.add(item.mediaId, item.mediaMetadata.artist?.toString().orEmpty(), item.mediaMetadata.title?.toString().orEmpty())
        })
        Effects.setVolume = { v -> player.volume = v }
        Effects.normalize = Prefs.normalize(this)
        Effects.apply(io.github.realkhfan.onda.data.Prefs.eq(this))
        Effects.attach(player.audioSessionId)
        // Every control goes through this one: Previous goes back to what actually played.
        val back = HistoryPlayer(player).also { this.back = it }
        session = MediaLibrarySession.Builder(this, back, AutoLibrary(this, scope)).setBitmapLoader(androidx.media3.session.CacheBitmapLoader(CoverLoader(this, scope))).build()
        // Playing on your PC: the session (player bar, notification, lock screen) controls the PC instead.
        val remote = RemotePlayer(mainLooper, scope).also { remotePlayer = it }
        scope.launch {
            Remote.on.collect { on ->
                val s = session ?: return@collect
                if (on && s.player !== remote) {
                    crossfade?.cancel(); player.pause(); s.player = remote; remote.startPolling()
                    launch { remote.own = ownSongs() }
                    reporting?.cancel()
                    launch { Link.reportNow(this@PlaybackService, JSONObject().put("has", false)) } // the PC plays, not this phone
                } else if (!on && s.player !== back) { remote.stopPolling(); s.player = back; reportSoon() }
            }
        }
        // What the PC sends ("Play on… your phone", a sync, a song it wants), while this service runs.
        Link.onPlay = { q ->
            Remote.stop()
            val lib = AppData.library(MusicLibrary.tracks.value, AppData.serverTracks(), Overrides.meta.value)
            val r = Link.resolve(q, lib)
            if (r.items.isNotEmpty()) {
                // The PC's order, shuffle and repeat carry on here.
                player.repeatMode = RemotePlayer.exoRepeat(q.repeat)
                Shuffle.play(back, r.items, r.start, q.shuffle, if (q.positionMs > 3000) q.positionMs else 0, keepOrder = true)
            }
            android.widget.Toast.makeText(this, when {
                r.items.isEmpty() -> "None of those songs are on this phone"
                r.missing > 0 -> "Playing from your PC here · ${r.missing} not on this phone"
                else -> "Playing here (from your PC)"
            }, android.widget.Toast.LENGTH_SHORT).show()
        }
        // The PC as this phone's remote, and the PC starting to play.
        Link.onMessage = { m -> onPcMessage(m, back) }
        scope.launch { Link.listen(this@PlaybackService) }
        // What plays here reaches the PC (it shows it and can control it): on every change, and every 10 s while playing.
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_TIMELINE_CHANGED)) reportSoon()
            }
        })
        scope.launch { androidx.compose.runtime.snapshotFlow { Shuffle.on }.collect { reportSoon() } }
        // Edits (yours, or synced from your PC) and new covers reach songs already queued, so the mini player, notification,
        // lock screen and what the PC is told show them, not what the song had when it was queued (or restored at start).
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        scope.launch {
            combine(Overrides.meta, Overrides.coversHere, MusicLibrary.tracks, io.github.realkhfan.onda.data.Server.songs) { _, _, _, _ -> }
                .debounce(1_000).collect {
                    if (session?.player === remotePlayer) { remotePlayer?.own = ownSongs(); return@collect }
                    if (session?.player !== back || player.mediaItemCount == 0) return@collect
                    val byId = AppData.everyTrack(MusicLibrary.tracks.value, AppData.serverTracks(), Overrides.meta.value).associateBy { it.id }
                    refreshedItems((0 until player.mediaItemCount).map(player::getMediaItemAt), byId, player.currentMediaItemIndex)
                        .forEach { (i, item) -> player.replaceMediaItem(i, item) }
                }
        }
        scope.launch { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) reportSoon() } }
        Effects.refresh = { levelFor(player.currentMediaItem?.mediaId) }
        // Where a long song is, every 10 s, so it's known even if Onda is closed while playing.
        scope.launch { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) remember(player) } }
        // What plays is kept, so it's back (paused) when Onda starts again.
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_POSITION_DISCONTINUITY)) saveSoon()
            }
        })
        scope.launch { androidx.compose.runtime.snapshotFlow { Shuffle.on }.collect { saveSoon() } }
        scope.launch { while (true) { kotlinx.coroutines.delay(10_000); if (player.isPlaying) saveSoon() } }
        if (player.mediaItemCount == 0) LastSession.load(sessionFile)?.let(::putBack)
        // What played last on your PC, when it's newer and nothing plays here (a sync brings it).
        LastSession.adopt = { s -> if (player.isPlaying || player.playWhenReady) false else { putBack(s); saveSoon(); true } }
    }

    private var exo: ExoPlayer? = null
    private var back: HistoryPlayer? = null
    private var reporting: kotlinx.coroutines.Job? = null

    /** Tells the PC what plays here, once things settle (a skip fires several events). */
    /** Your songs by artist and title for the PC's queue while this phone is its remote (off the main thread: thousands of names). */
    private suspend fun ownSongs(): Map<String, io.github.realkhfan.onda.core.Track> {
        val local = MusicLibrary.tracks.value
        val server = AppData.serverTracks()
        val meta = Overrides.meta.value
        return kotlinx.coroutines.withContext(Dispatchers.Default) {
            RemotePlayer.ownIndex(AppData.library(local, server, meta), AppData.everyTrack(local, server, meta))
        }
    }

    private fun reportSoon() {
        if (Remote.on.value) return
        reporting?.cancel()
        reporting = scope.launch {
            kotlinx.coroutines.delay(300)
            val answer = exo?.takeIf { !Remote.on.value }?.let { Link.reportNow(this@PlaybackService, nowOf(it)) }
            if (answer?.optBoolean("handover") == true) back?.let { onPcMessage(answer, it) }
        }
    }

    private fun nowOf(p: Player): JSONObject {
        val m = p.currentMediaItem ?: return JSONObject().put("has", false)
        val meta = p.mediaMetadata
        return JSONObject().put("has", true).put("playing", p.isPlaying).put("key", m.mediaId)
            .put("title", meta.title?.toString().orEmpty()).put("artist", meta.artist?.toString().orEmpty()).put("album", meta.albumTitle?.toString().orEmpty())
            .put("art", meta.artworkUri?.toString()?.takeIf { it.startsWith("http") }).put("pos", p.currentPosition.coerceAtLeast(0))
            .put("dur", p.duration.coerceAtLeast(0)).put("shuffle", Shuffle.on).put("repeat", RemotePlayer.pcRepeat(p.repeatMode))
            // What's next too, for the PC's queue panel while it controls this phone.
            .put("next", org.json.JSONArray(upcoming(p, 50).map { i ->
                val it = p.getMediaItemAt(i).mediaMetadata
                JSONObject().put("key", p.getMediaItemAt(i).mediaId).put("title", it.title?.toString().orEmpty()).put("artist", it.artist?.toString().orEmpty())
                    .put("album", it.albumTitle?.toString().orEmpty()).put("art", it.artworkUri?.toString()?.takeIf { a -> a.startsWith("http") }).put("dur", it.durationMs ?: 0L)
            }))
    }

    private fun upcoming(p: Player, max: Int = Int.MAX_VALUE) = PcTakeover.upcoming(p, max)

    /** The PC controls this phone, hands over, or started playing itself. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun onPcMessage(m: JSONObject, p: Player) {
        val player = exo ?: return
        if (m.optBoolean("handover") && m.optBoolean("started")) {
            // The PC already plays what this phone played: pause here, be its remote; a longer queue's rest goes after it there.
            val rest = PcTakeover.take(m.optLong("id"), player) ?: return
            if (!Remote.on.value) Remote.start()
            if (rest.isNotEmpty()) scope.launch { Link.addThere(RemotePlayer.queueOf(rest, 0), next = false) }
            return
        }
        if (m.optBoolean("pcPlaying")) {
            // Your PC plays and this phone doesn't: show it here (this phone becomes the remote), as with Spotify's devices.
            if (!player.isPlaying && !Remote.on.value) Remote.start()
            return
        }
        if (Remote.on.value) return // the PC plays; it controls itself
        m.optJSONObject("add")?.let { a ->
            val lib = AppData.library(MusicLibrary.tracks.value, AppData.serverTracks(), Overrides.meta.value)
            p.enqueue(Link.resolve(io.github.realkhfan.onda.core.LinkSync.queueFromJson(a), lib).items, next = m.optBoolean("next"))
        }
        when (m.optString("cmd")) {
            "toggle" -> if (player.isPlaying) p.pause() else { p.prepare(); p.play() }
            "next" -> p.seekToNext()
            "prev" -> p.seekToPrevious()
            "seek" -> p.seekTo(m.optLong("ms").coerceAtLeast(0))
            "shuffle" -> Shuffle.set(p, m.optBoolean("on"))
            "repeat" -> p.repeatMode = RemotePlayer.exoRepeat(m.optInt("mode"))
            // The PC's queue panel ([i], [from], [to] count from the first song still to come).
            "jump" -> upcoming(player).getOrNull(m.optInt("i", -1))?.let { p.seekTo(it, 0) }
            "remove" -> upcoming(player).drop(m.optInt("i", -1).coerceAtLeast(0)).take(m.optInt("n", 1).coerceIn(1, 50))
                .takeIf { m.optInt("i", -1) >= 0 }?.sortedDescending()?.forEach(p::removeMediaItem)
            "move" -> upcoming(player).let { up ->
                val f = m.optInt("from", -1); val t = m.optInt("to", -1)
                if (f in up.indices && t in up.indices) p.moveMediaItem(up[f], up[t])
            }
            "clear" -> upcoming(player).sortedDescending().forEach(p::removeMediaItem)
        }
        if (m.optBoolean("handover")) {
            // "This PC" on the PC: what plays here carries on there, from the same place.
            val cur = player.currentMediaItemIndex.takeIf { it >= 0 } ?: return
            val q = RemotePlayer.queueOf((cur until player.mediaItemCount).map(player::getMediaItemAt), player.currentPosition)
                .copy(shuffle = Shuffle.on, repeat = RemotePlayer.pcRepeat(player.repeatMode))
            p.pause()
            scope.launch { if (Link.playThere(q) != null) Remote.start() }
        }
        reportSoon()
    }
    private var crossfade: Crossfade? = null
    private var remotePlayer: RemotePlayer? = null
    private var lastId: String? = null
    private var lastPos = 0L
    private var lastDur = 0L

    private val sessionFile by lazy { java.io.File(filesDir, "session.json") }
    private var saving: kotlinx.coroutines.Job? = null

    private fun saveSoon() {
        saving?.cancel()
        saving = scope.launch { kotlinx.coroutines.delay(1_000); saveNow() }
    }

    /** A kept session in the player, paused: it plays when you press play. */
    private fun putBack(s: LastSession.Saved) {
        val p = exo ?: return
        LastSession.source = s.source
        LastSession.current = s
        Shuffle.restore(s.context, s.shuffle)
        p.repeatMode = RemotePlayer.exoRepeat(s.repeat)
        p.setMediaItems(s.items, s.index, s.positionMs)
        p.prepare()
    }

    /** What plays now, to keep; null when nothing is queued. While it plays, "last played" is now. */
    private fun session(): LastSession.Saved? = exo?.takeIf { it.mediaItemCount > 0 }?.let { p ->
        LastSession.Saved(
            (0 until p.mediaItemCount).map(p::getMediaItemAt), p.currentMediaItemIndex, p.currentPosition.coerceAtLeast(0),
            RemotePlayer.pcRepeat(p.repeatMode), Shuffle.on, Shuffle.context, LastSession.source,
            if (p.isPlaying) System.currentTimeMillis() else LastSession.current?.at ?: 0L,
        )
    }

    private fun saveNow() {
        val s = session()
        LastSession.current = s
        LastSession.state.value = when { s == null -> ""; exo?.isPlaying == true -> "playing"; else -> "paused:" + s.items[s.index].mediaId }
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { if (s == null) sessionFile.delete() else LastSession.save(sessionFile, s) }
    }

    private fun remember(p: Player) {
        if (p.duration < 20 * 60_000) return
        lastPos = p.currentPosition; lastDur = p.duration
        p.currentMediaItem?.mediaId?.let { Resume.left(it, lastPos, lastDur) }
    }

    /** The song's loudness level (or its album's, if that setting is on). */
    private fun levelFor(id: String?) {
        Effects.normalize = Prefs.normalize(this)
        if (!Effects.normalize) return
        val album = if (id == null || !Prefs.albumGain(this)) emptyList() else {
            val lib = AppData.library(MusicLibrary.tracks.value, AppData.serverTracks(), Overrides.meta.value)
            lib.firstOrNull { it.id == id }?.let { t -> lib.filter { it.albumKey == t.albumKey }.map { it.id } }.orEmpty()
        }
        Effects.songGainDb = Loudness.gainDb(id, album)
    }

    /** Songs whose kept copy was dropped after an error, and when (each gets that once in a while, not in a loop). */
    private val retried = HashMap<String, Long>()
    /** Songs that failed one after another without any playing in between: after 3 the music stops instead of skipping on. */
    private var failedInRow = 0

    /**
     * A song that stopped with an error: its kept copy (which may be broken) is dropped and it's read again from the server, once;
     * otherwise the next song plays, like Spotify. The loudness boost is made again (it could stay off after an error) and what
     * happened goes into the freeze and crash report.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    /** The server didn't answer at all: try it again every minute, and on a new network, until it does. */
    private var watching: kotlinx.coroutines.Job? = null
    private fun watchServer() {
        if (watching?.isActive == true) return
        watching = scope.launch {
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val changed = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) { changed.trySend(Unit) }
            }
            runCatching { cm.registerDefaultNetworkCallback(callback) }
            try {
                while (Reach.away.value) {
                    kotlinx.coroutines.withTimeoutOrNull(60_000) { changed.receive() }
                    val cfg = Server.config.value ?: run { Reach.back(); break }
                    val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching { Subsonic.unwrap(Http.get(Subsonic.url(cfg, "ping"), readTimeoutMs = 5_000)) }.isSuccess
                    }
                    if (ok) Reach.back()
                }
            } finally {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        }
    }

    private fun recover(player: ExoPlayer, e: PlaybackException) {
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri?.toString().orEmpty()
        Effects.attach(player.audioSessionId)
        if (item.mediaId.startsWith(Server.PREFIX) && uri.startsWith("http") &&
            (e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED || e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            // No answer at all (off, or away from home without a VPN): on to what's on this phone, no retry of each Drive song.
            Reach.lost()
            watchServer()
            val next = Reach.nextPlayable(player.mediaItemCount, player.currentMediaItemIndex) { i ->
                player.getMediaItemAt(i).let { Reach.playable(it.mediaId, it.localConfiguration?.uri?.toString().orEmpty()) }
            }
            Watchdog.event(this, "Playback stopped: ${e.errorCodeName} in \"${item.mediaMetadata.title}\" · Onda Server can't be reached · " +
                if (next >= 0) "on to the next song on this phone" else "nothing on this phone to play next")
            if (next >= 0) { player.seekTo(next, 0); player.prepare() }
            return
        }
        val now = System.currentTimeMillis()
        val retry = uri.startsWith("http") && (retried[item.mediaId] ?: 0L) < now - 10 * 60_000L
        val skip = !retry && ++failedInRow <= 3 && player.hasNextMediaItem()
        Watchdog.event(this, "Playback stopped: ${e.errorCodeName} (${e.message}) in \"${item.mediaMetadata.title}\" at ${player.currentPosition / 1000} s · " +
            (if (retry) "read again from the server" else if (skip) "skipped to the next song" else "stopped") + " · ${Effects.describe()}")
        // (The server out of reach, above, is no problem of the song's: that's being away from home.)
        io.github.realkhfan.onda.data.ProblemLog.note("play", "“${item.mediaMetadata.title}” stopped playing: ${e.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' ')}",
            "${e.message} · at ${player.currentPosition / 1000} s · " + if (retry) "read again from the server" else if (skip) "skipped to the next song" else "stopped")
        if (retry) {
            retried[item.mediaId] = now
            runCatching { PlaybackCache.get(this).removeResource(PlaybackCache.key(uri)) }
            player.prepare() // the same spot, fresh from the server
        } else if (skip) {
            player.seekToNextMediaItem()
            player.prepare()
        }
    }

    private var extending = false

    /** On the last song (repeat off), add similar songs so the music doesn't stop, if Settings allows. */
    private fun extendIfEnding(p: Player) {
        if (extending || !Prefs.autoplay(this) || p.repeatMode != Player.REPEAT_MODE_OFF) return
        if (p.mediaItemCount == 0 || p.currentMediaItemIndex != p.mediaItemCount - 1) return
        val items = (0 until p.mediaItemCount).map { p.getMediaItemAt(it) }
        val artists = items.takeLast(5).reversed().mapNotNull { it.mediaMetadata.artist?.toString() }
        extending = true
        scope.launch {
            try {
                val lib = AppData.library(MusicLibrary.tracks.value, AppData.serverTracks(), Overrides.meta.value)
                val more = Autoplay.similar(artists, items.map { it.mediaId }.toSet(), lib, listenBrainz = Prefs.listenBrainz(this@PlaybackService))
                // Still on the last song (nothing was added meanwhile)?
                if (more.isNotEmpty() && p.currentMediaItemIndex == p.mediaItemCount - 1) p.addMediaItems(more)
            } catch (_: Exception) {
            } finally {
                extending = false
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    /** Swiping Onda away from Recents pauses and stops it, unless Settings says to keep playing. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onTaskRemoved(rootIntent: Intent?) {
        // As your PC's remote: closing Onda here stops being the remote, and the PC keeps playing.
        if (!Prefs.keepPlaying(this) && Remote.on.value) { remotePlayer?.stopPolling(); back?.let { session?.player = it }; Remote.stop() }
        saving?.cancel(); saveNow()
        if (Prefs.keepPlaying(this)) super.onTaskRemoved(rootIntent) else pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        saving?.cancel()
        LastSession.adopt = null
        session()?.let { LastSession.save(sessionFile, it) } // right away: the scope ends below
        Effects.release()
        Link.onPlay = null
        Link.onMessage = null
        crossfade?.release()
        remotePlayer?.release()
        exo?.release()
        session?.release()
        session = null
        scope.cancel()
        super.onDestroy()
    }
}
