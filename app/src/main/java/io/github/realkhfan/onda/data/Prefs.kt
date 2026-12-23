package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.HeartTo
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Small user settings, in the same "onda" prefs file the library uses for its folders. */
object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("onda", Context.MODE_PRIVATE)

    private val _changed = MutableStateFlow(0)
    /** Goes up whenever a setting changes (here or by a sync), so open screens read them again. */
    val changed: StateFlow<Int> = _changed.asStateFlow()
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null // kept here: preferences hold it weakly

    fun watch(ctx: Context) {
        if (listener != null) return
        listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> _changed.value++ }.also { p(ctx).registerOnSharedPreferenceChangeListener(it) }
    }

    /** The settings both apps share ([io.github.realkhfan.onda.core.LinkSync.SETTINGS]) as text; "server" only when logged in. */
    fun shared(ctx: Context): Map<String, String> = mapOfNotNull(
        "accent" to accent(ctx).toString(), "crossfade" to crossfade(ctx).toString(),
        "normalize" to normalize(ctx).toString(), "albumGain" to albumGain(ctx).toString(),
        "eq" to eq(ctx).joinToString(","), "eqPreset" to eqPreset(ctx), "lyricsScale" to lyricsScale(ctx).toString(),
        "playlistOrder" to playlistOrder(ctx), "autoplay" to autoplay(ctx).toString(), "releaseAlerts" to releaseAlerts(ctx).toString(),
        "apple" to appleSearch(ctx).toString(), "listenBrainz" to listenBrainz(ctx).toString(), "kbps" to streamKbps(ctx).toString(),
        "heartTo" to HeartTo.text(heartTo(ctx)), "serverPage" to serverPage(ctx),
        server(ctx)?.let { "server" to JSONObject().put("url", it.url).put("user", it.user).put("salt", it.salt).put("token", it.token).toString() },
    )

    private fun mapOfNotNull(vararg pairs: Pair<String, String>?) = pairs.filterNotNull().toMap()

    /** Settings from a sync (anything unreadable stays as it is; no "server": logged out). Returns the keys that changed. */
    fun applyShared(ctx: Context, m: Map<String, String>): Set<String> {
        val before = shared(ctx)
        val e = p(ctx).edit()
        fun bool(k: String, key: String) = m[k]?.toBooleanStrictOrNull()?.let { e.putBoolean(key, it) }
        m["accent"]?.toLongOrNull()?.let { e.putLong("accent", it) }
        m["crossfade"]?.toIntOrNull()?.let { e.putInt("crossfade", it.coerceIn(0, 12)) }
        bool("normalize", "normalize"); bool("albumGain", "album_gain"); bool("autoplay", "autoplay")
        bool("releaseAlerts", "release_alerts"); bool("apple", "apple_search"); bool("listenBrainz", "listenbrainz")
        m["eq"]?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 10 }?.let { e.putString("eq", it.joinToString(",")) }
        m["eqPreset"]?.takeIf { it.isNotBlank() }?.let { e.putString("eq_preset", it) }
        m["lyricsScale"]?.toFloatOrNull()?.let { e.putFloat("lyrics_scale", it.coerceIn(0.6f, 1.8f)) }
        m["playlistOrder"]?.takeIf { it.isNotBlank() }?.let { e.putString("playlist_order", it) }
        m["kbps"]?.toIntOrNull()?.let { e.putInt("stream_kbps", it.coerceAtLeast(0)) }
        m["heartTo"]?.let { e.putString("heart_to", HeartTo.text(HeartTo.parse(it))) }
        m["serverPage"]?.let { e.putString("server_page", it) }
        m["server"].orEmpty().let { v ->
            if (v.isBlank()) e.remove("srv_url").remove("srv_user").remove("srv_salt").remove("srv_token")
            else runCatching { JSONObject(v) }.getOrNull()?.takeIf { it.optString("url").isNotBlank() && it.optString("token").isNotBlank() }?.let {
                e.putString("srv_url", it.optString("url")).putString("srv_user", it.optString("user"))
                    .putString("srv_salt", it.optString("salt")).putString("srv_token", it.optString("token"))
            }
        }
        e.commit()
        val after = shared(ctx)
        return after.keys.filterTo(HashSet()) { after[it] != before[it] }
    }

    /** Where the heart adds songs ([HeartTo]); empty: it opens Add to playlist. */
    /** Where "Open the server page" goes ([Subsonic.pageUrl]); empty: the connection's address. */
    fun serverPage(ctx: Context): String = p(ctx).getString("server_page", "").orEmpty()
    fun setServerPage(ctx: Context, address: String) = p(ctx).edit().putString("server_page", address.trim()).apply()

    fun heartTo(ctx: Context): List<String> = HeartTo.parse(p(ctx).getString("heart_to", ""))
    fun setHeartTo(ctx: Context, ids: List<String>) = p(ctx).edit().putString("heart_to", HeartTo.text(ids)).apply()

    fun appleSearch(ctx: Context): Boolean = p(ctx).getBoolean("apple_search", true)
    fun setAppleSearch(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("apple_search", on).apply()

    /** Audius + Internet Archive full songs in search. */
    fun freeSearch(ctx: Context): Boolean = p(ctx).getBoolean("free_search", true)
    fun setFreeSearch(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("free_search", on).apply()

    /** Jamendo needs a free client ID from its developer portal; blank = Jamendo off. */
    fun jamendoId(ctx: Context): String = p(ctx).getString("jamendo_id", "") ?: ""
    fun setJamendoId(ctx: Context, id: String) = p(ctx).edit().putString("jamendo_id", id.trim()).apply()

    /** Music server login: address, user and token (never the password). Private app storage. */
    fun server(ctx: Context): Subsonic.Config? {
        val p = p(ctx)
        return Subsonic.Config(
            url = p.getString("srv_url", null) ?: return null,
            user = p.getString("srv_user", null) ?: return null,
            salt = p.getString("srv_salt", null) ?: return null,
            token = p.getString("srv_token", null) ?: return null,
        )
    }

    fun saveServer(ctx: Context, c: Subsonic.Config) = p(ctx).edit()
        .putString("srv_url", c.url).putString("srv_user", c.user).putString("srv_salt", c.salt).putString("srv_token", c.token)
        .apply()

    fun clearServer(ctx: Context) = p(ctx).edit().remove("srv_url").remove("srv_user").remove("srv_salt").remove("srv_token").apply()

    /** Playlists pinned to the top (newest pin first), and how the rest are ordered: "Custom", "A–Z" or "Most songs". */
    fun pinned(ctx: Context): List<String> = p(ctx).getString("pinned", "")!!.split('\n').filter { it.isNotBlank() }
    fun setPinned(ctx: Context, ids: List<String>) = p(ctx).edit().putString("pinned", ids.joinToString("\n")).apply()
    fun playlistOrder(ctx: Context): String = p(ctx).getString("playlist_order", "Custom") ?: "Custom"
    fun setPlaylistOrder(ctx: Context, order: String) = p(ctx).edit().putString("playlist_order", order).apply()

    /** Crossfade between songs, in seconds (0 = off). */
    fun crossfade(ctx: Context): Int = p(ctx).getInt("crossfade", 0)
    fun setCrossfade(ctx: Context, s: Int) = p(ctx).edit().putInt("crossfade", s.coerceIn(0, 12)).apply()

    /** Even out loudness (measured on the phone), and keep an album's own dynamics when playing it. */
    fun normalize(ctx: Context): Boolean = p(ctx).getBoolean("normalize", false)
    fun setNormalize(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("normalize", on).apply()
    fun albumGain(ctx: Context): Boolean = p(ctx).getBoolean("album_gain", false)
    fun setAlbumGain(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("album_gain", on).apply()

    /** Lyrics you picked for a song (LRCLIB id, 0 = the one found) and their shift in ms (+ = shown earlier). */
    fun lyricsPick(ctx: Context, id: String): Pair<Long, Long> =
        runCatching { org.json.JSONObject(p(ctx).getString("lyrics_picks", "{}")!!).optJSONArray(id)?.let { it.getLong(0) to it.getLong(1) } }.getOrNull() ?: (0L to 0L)
    fun setLyricsPick(ctx: Context, id: String, lrclibId: Long, shiftMs: Long) {
        val o = runCatching { org.json.JSONObject(p(ctx).getString("lyrics_picks", "{}")!!) }.getOrDefault(org.json.JSONObject())
        if (lrclibId == 0L && shiftMs == 0L) o.remove(id) else o.put(id, org.json.JSONArray().put(lrclibId).put(shiftMs))
        p(ctx).edit().putString("lyrics_picks", o.toString()).apply()
    }
    /** Every pick, by song id. */
    fun lyricsPicks(ctx: Context): Map<String, Pair<Long, Long>> = runCatching {
        val o = org.json.JSONObject(p(ctx).getString("lyrics_picks", "{}")!!)
        o.keys().asSequence().mapNotNull { k -> o.optJSONArray(k)?.let { k to (it.getLong(0) to it.getLong(1)) } }.toMap()
    }.getOrDefault(emptyMap())
    fun setLyricsPicks(ctx: Context, picks: Map<String, Pair<Long, Long>>) = p(ctx).edit().putString("lyrics_picks",
        org.json.JSONObject().apply { picks.forEach { (k, v) -> put(k, org.json.JSONArray().put(v.first).put(v.second)) } }.toString()).apply()
    fun lyricsScale(ctx: Context): Float = p(ctx).getFloat("lyrics_scale", 1f)
    fun setLyricsScale(ctx: Context, scale: Float) = p(ctx).edit().putFloat("lyrics_scale", (Math.round(scale * 10) / 10f).coerceIn(0.6f, 1.8f)).apply()

    /** Your last 10 searches, newest first (synced with a linked PC). */
    fun searches(ctx: Context): List<String> = p(ctx).getString("searches", "")!!.split('\n').filter { it.isNotBlank() }
    fun setSearches(ctx: Context, list: List<String>) = p(ctx).edit().putString("searches", list.filter { it.isNotBlank() }.take(10).joinToString("\n")).apply()
    fun rememberSearch(ctx: Context, q: String) {
        val t = q.trim().takeIf { it.length >= 2 } ?: return
        p(ctx).edit().putString("searches", (listOf(t) + searches(ctx).filterNot { it.equals(t, true) }).take(10).joinToString("\n")).apply()
    }
    fun forgetSearch(ctx: Context, q: String?) =
        p(ctx).edit().putString("searches", if (q == null) "" else (searches(ctx) - q).joinToString("\n")).apply()

    /** Highlight colour (ARGB). */
    fun accent(ctx: Context): Long = p(ctx).getLong("accent", 0xFF9D7BFF)
    fun setAccent(ctx: Context, argb: Long) = p(ctx).edit().putLong("accent", argb).apply()

    /** Equalizer: 10 gains in dB (30 Hz … 15 kHz, like the desktop) and the preset they came from. */
    fun eq(ctx: Context): List<Double> = p(ctx).getString("eq", null)?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 10 } ?: List(10) { 0.0 }
    fun eqPreset(ctx: Context): String = p(ctx).getString("eq_preset", "Flat") ?: "Flat"
    fun setEq(ctx: Context, gains: List<Double>, preset: String) = p(ctx).edit().putString("eq", gains.joinToString(",")).putString("eq_preset", preset).apply()

    /** Max streaming bitrate in kbps; 0 = the original file. */
    fun streamKbps(ctx: Context): Int = p(ctx).getInt("stream_kbps", 0)
    fun setStreamKbps(ctx: Context, kbps: Int) = p(ctx).edit().putInt("stream_kbps", kbps).apply()

    /** On by default: a notification when an artist you listen to releases something. */
    fun releaseAlerts(ctx: Context): Boolean = p(ctx).getBoolean("release_alerts", true)
    fun setReleaseAlerts(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("release_alerts", on).apply()

    /** Off by default: downloads wait for Wi-Fi (or any unmetered network). */
    /** Playlists (and "liked") kept on this phone for listening offline; not synced: each device keeps its own. */
    fun offlineLists(ctx: Context): Set<String> = p(ctx).getStringSet("offline_lists", emptySet())!!.toSet()
    fun setOfflineLists(ctx: Context, ids: Set<String>) = p(ctx).edit().putStringSet("offline_lists", ids).apply()

    /** Possible duplicates you said aren't the same ([Smart.groupKey]s), on this phone. */
    fun notDuplicates(ctx: Context): Set<String> = p(ctx).getStringSet("not_duplicates", emptySet())!!.toSet()
    fun addNotDuplicate(ctx: Context, key: String) = p(ctx).edit().putStringSet("not_duplicates", notDuplicates(ctx) + key).apply()
    fun removeNotDuplicate(ctx: Context, key: String) = p(ctx).edit().putStringSet("not_duplicates", notDuplicates(ctx) - key).apply()

    /** The playback cache's size (Settings: 256 MB to 2 GB). */
    fun cacheMb(ctx: Context): Int = p(ctx).getInt("cache_mb", 512)
    fun setCacheMb(ctx: Context, mb: Int) = p(ctx).edit().putInt("cache_mb", mb).apply()

    fun mobileDownloads(ctx: Context): Boolean = p(ctx).getBoolean("mobile_downloads", false)
    fun setMobileDownloads(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("mobile_downloads", on).apply()

    /** On by default: ListenBrainz adds similar artists to Deezer's for mixes and autoplay. */
    fun listenBrainz(ctx: Context): Boolean = p(ctx).getBoolean("listenbrainz", true)
    fun setListenBrainz(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("listenbrainz", on).apply()

    /** On by default: when the queue runs out, similar songs keep playing. */
    fun autoplay(ctx: Context): Boolean = p(ctx).getBoolean("autoplay", true)
    fun setAutoplay(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("autoplay", on).apply()

    /** The folder "Copy new songs to a folder" copies into (a tree URI; see [SongCopy]). */
    fun copyTree(ctx: Context): String? = p(ctx).getString("copy_tree", null)
    fun setCopyTree(ctx: Context, uri: String?) = p(ctx).edit().putString("copy_tree", uri).apply()

    /** Your profile picture's file in Onda's storage (see [Profile]). */
    fun profilePicture(ctx: Context): String? = p(ctx).getString("profile_picture", null)
    fun setProfilePicture(ctx: Context, path: String?) = p(ctx).edit().putString("profile_picture", path).apply()

    /** The file Want to listen is exported to as text (a document URI you picked); asked again when it's gone. */
    fun wantFile(ctx: Context): String? = p(ctx).getString("want_file", null)
    fun setWantFile(ctx: Context, uri: String?) = p(ctx).edit().putString("want_file", uri).apply()

    /** Folder for the daily automatic backup (a tree URI), and when it last ran. */
    fun backupTree(ctx: Context): String? = p(ctx).getString("backup_tree", null)
    fun setBackupTree(ctx: Context, uri: String?) = p(ctx).edit().putString("backup_tree", uri).apply()
    fun lastBackup(ctx: Context): Long = p(ctx).getLong("last_backup", 0)
    fun setLastBackup(ctx: Context, at: Long) = p(ctx).edit().putLong("last_backup", at).apply()

    // Settings that go into a backup. Not the server login (it's a credential) and not folders (their access is per phone).
    private val bools = listOf("apple_search", "free_search", "release_alerts", "keep_playing", "mobile_downloads", "autoplay", "listenbrainz")

    fun export(ctx: Context): JSONObject = JSONObject().also { o ->
        val p = p(ctx)
        bools.forEach { k -> if (p.contains(k)) o.put(k, p.getBoolean(k, false)) }
        p.getString("jamendo_id", null)?.let { o.put("jamendo_id", it) }
        if (p.contains("stream_kbps")) o.put("stream_kbps", p.getInt("stream_kbps", 0))
        p.getString("heart_to", null)?.let { o.put("heart_to", it) }
    }

    fun import(ctx: Context, o: JSONObject) {
        val e = p(ctx).edit()
        bools.forEach { k -> if (o.has(k)) e.putBoolean(k, o.optBoolean(k)) }
        if (o.has("jamendo_id")) e.putString("jamendo_id", o.optString("jamendo_id").trim())
        if (o.has("stream_kbps")) e.putInt("stream_kbps", o.optInt("stream_kbps"))
        if (o.has("heart_to")) e.putString("heart_to", HeartTo.text(HeartTo.parse(o.optString("heart_to"))))
        e.apply()
    }

    /** Off by default: closing Onda from Recents pauses it and ends background playback. */
    fun keepPlaying(ctx: Context): Boolean = p(ctx).getBoolean("keep_playing", false)
    fun setKeepPlaying(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("keep_playing", on).apply()
}
