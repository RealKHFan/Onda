package io.github.realkhfan.onda.data

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

/** Plain GETs for the catalog APIs. Call from Dispatchers.IO. */
internal object Http {
    fun get(url: String, readTimeoutMs: Int = 8000, agent: String = "Onda"): String =
        getOrNull(url, readTimeoutMs, agent) ?: throw IOException("HTTP 404")

    /** Like [get], but "not found" (404) is null instead of an error. */
    fun getOrNull(url: String, readTimeoutMs: Int = 8000, agent: String = "Onda"): String? {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = readTimeoutMs
        c.setRequestProperty("User-Agent", agent) // the default agent would send the phone model
        try {
            val code = c.responseCode
            if (code == 404) return null
            if (code != 200) throw IOException("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** A POST of [body] (a form, or a picture); the answer as text. */
    fun post(url: String, body: ByteArray, type: String, readTimeoutMs: Int = 30_000): String {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = readTimeoutMs
        c.requestMethod = "POST"
        c.doOutput = true
        c.setFixedLengthStreamingMode(body.size)
        c.setRequestProperty("Content-Type", type)
        c.setRequestProperty("User-Agent", "Onda")
        try {
            c.outputStream.use { it.write(body) }
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** A file at [url] (a picture), at most [max] bytes; null when it's bigger or can't be had. */
    fun bytes(url: String, max: Int): ByteArray? {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "Onda")
        return try {
            if (c.responseCode != 200 || c.contentLengthLong > max) null
            else c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > max) return null
                }
                out.toByteArray()
            }
        } catch (_: IOException) {
            null
        } finally {
            c.disconnect()
        }
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}

/** A non-blank string, or null for missing / JSON null / "". */
internal fun JSONObject.str(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key).takeIf { it.isNotBlank() }
