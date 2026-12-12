package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.SpotifyImport
import org.json.JSONArray
import org.json.JSONObject

/**
 * Renames, writes and songs to identify sent to Onda Server as whole lists (0.1.7): a few requests instead of one per file, so
 * handing over 900 files takes seconds. Covers to write into files go first, each picture once. Call from Dispatchers.IO.
 */
object DriveLists {
    private const val CHUNK = 250
    private const val PICTURE_MAX = 10 * 1024 * 1024

    /** Sends [items] (each with an "id") to [method] in a few lists; returns the ids not taken (refused, or a list that couldn't go). */
    fun send(cfg: Subsonic.Config, method: String, items: List<JSONObject>, extra: String = "", onSent: (Int) -> Unit = {}): Set<String> {
        val notTaken = HashSet<String>()
        items.chunked(CHUNK).forEach { part ->
            runCatching {
                val body = "items=" + Http.enc(JSONArray(part).toString()) + extra
                val r = Subsonic.unwrap(Http.post(Subsonic.url(cfg, method), body.toByteArray(), "application/x-www-form-urlencoded", 60_000))
                r.optJSONArray("ondaRefused")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("id") } }.orEmpty()
            }.onSuccess { notTaken += it }.onFailure { notTaken += part.map { it.optString("id") } }
            onSent(part.size)
        }
        return notTaken
    }

    /**
     * Asks the server to tell [ids] (its own ids) by their sound with your AcoustID [key]; [forget] drops answers; [stop] ends the
     * round (0.1.11). Null, or why not.
     */
    fun identify(cfg: Subsonic.Config, ids: List<String>, key: String?, forget: Boolean = false, stop: Boolean = false): String? = runCatching {
        val items = JSONArray(ids.map { JSONObject().put("id", it) })
        val body = "items=" + Http.enc(items.toString()) + (key?.let { "&key=" + Http.enc(it) } ?: "") + (if (forget) "&forget=1" else "") +
            if (stop) "&stop=1" else ""
        Subsonic.unwrap(Http.post(Subsonic.url(cfg, "ondaIdentify"), body.toByteArray(), "application/x-www-form-urlencoded", 60_000))
        null
    }.getOrElse { (it as? Subsonic.ApiError)?.message ?: "Onda Server isn't reachable." }

    /** The write items for [details] (ids without the app's prefix), their covers sent to the server first (each once). */
    fun writeItems(cfg: Subsonic.Config, details: List<SpotifyImport.Details>, prefix: String): List<JSONObject> {
        val sent = details.mapNotNull { it.cover }.distinct().mapNotNull { c -> putCover(cfg, c)?.let { c to it } }.toMap()
        return details.map { d ->
            JSONObject().put("id", d.from.id.removePrefix(prefix)).put("title", Subsonic.keep(d.title)).put("artist", Subsonic.keep(d.artist))
                .put("album", Subsonic.keep(d.album)).apply { d.cover?.let { c -> sent[c]?.let { put("cover", it).put("coverFrom", c) } } }
        }
    }

    private fun putCover(cfg: Subsonic.Config, cover: String): String? {
        val bytes = picture(cover) ?: return null
        return runCatching {
            Subsonic.unwrap(Http.post(Subsonic.url(cfg, "ondaPutCover"), bytes, if (png(bytes)) "image/png" else "image/jpeg", 60_000)).getString("ondaCover")
        }.getOrNull()
    }

    /** The picture a cover edit points at (your own picture, or a link) as JPEG or PNG; null when it can't be had or is another kind. */
    fun picture(cover: String): ByteArray? = runCatching {
        val bytes = if (cover.startsWith(Overrides.OWN_COVER)) Overrides.coverFile(cover.removePrefix(Overrides.OWN_COVER))?.readBytes()
        else if (cover.startsWith("https://")) Http.bytes(cover, PICTURE_MAX) else null
        bytes?.takeIf { it.size <= PICTURE_MAX && (png(it) || (it.size > 3 && it[0] == 0xFF.toByte() && it[1] == 0xD8.toByte() && it[2] == 0xFF.toByte())) }
    }.getOrNull()

    private fun png(b: ByteArray) = b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
}
