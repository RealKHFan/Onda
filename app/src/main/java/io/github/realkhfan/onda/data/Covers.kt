package io.github.realkhfan.onda.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Album covers for a song no catalog song matches (Edit details → Find a cover): Deezer's albums, Apple's (when Apple search
 * is on) and MusicBrainz's Cover Art Archive, a free community catalog that also knows small and old releases.
 */
object Covers {
    /** [thumb] for the list, [full] to keep (as the edited cover). */
    data class Cover(val thumb: String, val full: String, val label: String, val source: String)

    // MusicBrainz asks every app to say who it is.
    private const val AGENT = "Onda/1 ( https://github.com/RealKHFan/Onda )"

    suspend fun find(artist: String, album: String, apple: Boolean): List<Cover> = coroutineScope {
        val q = "$artist $album".trim()
        if (q.isEmpty()) return@coroutineScope emptyList()
        val dz = async { runCatching { Deezer.searchAlbums(q) }.getOrDefault(emptyList()).mapNotNull { a ->
            a.cover?.let { Cover(it, it.replace("/500x500-", "/1000x1000-"), "${a.title} · ${a.artist}", "Deezer") }
        } }
        val ap = async {
            if (!apple) emptyList()
            else runCatching { withContext(Dispatchers.IO) { parseApple(Http.get("https://itunes.apple.com/search?term=${Http.enc(q)}&media=music&entity=album&limit=12")) } }
                .getOrDefault(emptyList())
        }
        val mb = async {
            runCatching { withContext(Dispatchers.IO) { parseMusicBrainz(Http.get(musicBrainzUrl(artist, album), readTimeoutMs = 10_000, agent = AGENT)) } }
                .getOrDefault(emptyList())
        }
        (dz.await() + ap.await() + mb.await()).distinctBy { it.full }
    }

    internal fun musicBrainzUrl(artist: String, album: String): String {
        fun phrase(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val q = listOfNotNull(album.takeIf { it.isNotBlank() }?.let { "releasegroup:" + phrase(it) }, artist.takeIf { it.isNotBlank() }?.let { "artist:" + phrase(it) })
            .joinToString(" AND ")
        return "https://musicbrainz.org/ws/2/release-group/?query=${Http.enc(q)}&fmt=json&limit=8"
    }

    /** Release groups that match well; Cover Art Archive has a picture for many of them (one that hasn't simply doesn't load). */
    internal fun parseMusicBrainz(json: String): List<Cover> {
        val arr = JSONObject(json).optJSONArray("release-groups") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.filter { it.optInt("score") >= 80 }.mapNotNull { o ->
            val id = o.optString("id").takeIf { it.matches(Regex("[0-9a-f-]{36}")) } ?: return@mapNotNull null
            val who = o.optJSONArray("artist-credit")?.optJSONObject(0)?.optString("name").orEmpty()
            Cover("https://coverartarchive.org/release-group/$id/front-250", "https://coverartarchive.org/release-group/$id/front-500",
                listOf(o.optString("title"), who).filter { it.isNotBlank() }.joinToString(" · "), "MusicBrainz")
        }
    }

    internal fun parseApple(json: String): List<Cover> {
        val arr = JSONObject(json).optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { o ->
            val art = o.optString("artworkUrl100").takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            Cover(art.replace("100x100bb", "250x250bb"), art.replace("100x100bb", "600x600bb"),
                "${o.optString("collectionName")} · ${o.optString("artistName")}", "Apple")
        }
    }

    /** A picture link you paste: https only (a page served over plain http could be changed on its way). */
    fun pasted(link: String): String? = link.trim().takeIf { it.startsWith("https://") && it.length < 2000 && ' ' !in it }
}
