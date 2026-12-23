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

    /** Turns a picture music files can't hold (WebP, GIF, over 10 MB) into a JPEG; set by each app. */
    @Volatile var toJpeg: ((ByteArray) -> ByteArray?)? = null

    /**
     * Sends [items] (each with an "id") to [method] in a few lists; returns the ids not taken (refused, or a list that couldn't go);
     * [why] hears each reason once.
     */
    fun send(cfg: Subsonic.Config, method: String, items: List<JSONObject>, extra: String = "", why: (String) -> Unit = {}, onSent: (Int) -> Unit = {}): Set<String> {
        val reasons = LinkedHashSet<String>()
        val notTaken = HashSet<String>()
        items.chunked(CHUNK).forEach { part ->
            runCatching {
                val body = "items=" + Http.enc(JSONArray(part).toString()) + extra
                val r = Subsonic.unwrap(Http.post(Subsonic.url(cfg, method), body.toByteArray(), "application/x-www-form-urlencoded", 60_000))
                r.optJSONArray("ondaRefused")?.let { a -> (0 until a.length()).mapNotNull(a::optJSONObject) }.orEmpty()
                    .onEach { o -> o.optString("message").takeIf { it.isNotBlank() }?.let { reasons += "Onda Server didn't take a song: $it" } }.map { it.optString("id") }
            }.onSuccess { notTaken += it }.onFailure { e ->
                notTaken += part.map { it.optString("id") }
                reasons += "Onda Server didn't take the list: ${e.message ?: e.javaClass.simpleName}"
            }
            onSent(part.size)
        }
        reasons.forEach(why)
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
    fun writeItems(cfg: Subsonic.Config, details: List<SpotifyImport.Details>, prefix: String, why: (String) -> Unit = {}): List<JSONObject> {
        val sent = details.filter { it.cover != null }.groupBy { it.cover!! }.mapNotNull { (c, songs) ->
            runCatching { putCover(cfg, c) }.onFailure { e ->
                why("The cover of “${songs.first().title}” can't go into its file" + (if (songs.size > 1) " (nor into ${songs.size - 1} more)" else "") + ": ${e.message ?: e.javaClass.simpleName}")
            }.getOrNull()?.let { c to it }
        }.toMap()
        return details.map { d ->
            JSONObject().put("id", d.from.id.removePrefix(prefix)).put("title", Subsonic.keep(d.title)).put("artist", Subsonic.keep(d.artist))
                .put("album", Subsonic.keep(d.album)).apply { d.cover?.let { c -> sent[c]?.let { put("cover", it).put("coverFrom", c) } } }
        }
    }

    private fun putCover(cfg: Subsonic.Config, cover: String): String {
        val bytes = load(cover)
        return Subsonic.unwrap(Http.post(Subsonic.url(cfg, "ondaPutCover"), bytes, if (png(bytes)) "image/png" else "image/jpeg", 60_000)).getString("ondaCover")
    }

    /** The picture a cover edit points at (your own picture, or a link) as JPEG or PNG; null when it can't be had. */
    fun picture(cover: String): ByteArray? = runCatching { load(cover) }.getOrNull()

    /** [picture], or fails with why not. */
    private fun load(cover: String): ByteArray {
        val found = if (cover.startsWith(Overrides.OWN_COVER)) Overrides.coverFile(cover.removePrefix(Overrides.OWN_COVER))?.takeIf { it.isFile }?.readBytes()
            ?: throw java.io.IOException("your picture isn't on this device (sync it with the device you added it on)")
        else if (cover.startsWith("https://")) (Http.bytes(cover, PICTURE_MAX) ?: throw java.io.IOException("its picture can't be downloaded: $cover")) else throw java.io.IOException("it isn't a picture Onda can fetch")
        // Your own picture may be a WebP or a GIF (or big): it goes into the file as a JPEG. Before, such a song was "not done" for good.
        val bytes = if (found.size <= PICTURE_MAX && (png(found) || jpeg(found))) found else runCatching { toJpeg?.invoke(found) }.getOrNull() ?: found
        if (bytes.size > PICTURE_MAX) throw java.io.IOException("the picture is over 10 MB")
        if (!png(bytes) && !jpeg(bytes))
            throw java.io.IOException("only JPEG and PNG pictures can go into music files")
        return bytes
    }

    private fun jpeg(b: ByteArray) = b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
    private fun png(b: ByteArray) = b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()
}
