package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.Lrc
import io.github.realkhfan.onda.core.LyricLine
import org.json.JSONObject

/**
 * Lyrics a song brings itself: an .lrc file next to it, or lyrics kept in the file (both apps; Proton Drive songs through Onda
 * Server). Shown before LRCLIB's; "Other lyrics" still picks one from LRCLIB.
 */
object OwnLyrics {
    const val MAX_BYTES = 512 * 1024

    /** Timed lines when the text has LRC time stamps, else the text as it is; null when it's empty. */
    fun from(text: String?): Lrclib.Lyrics? {
        val t = text?.removePrefix("﻿")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lines = Lrc.parse(t)
        return if (lines.isNotEmpty()) Lrclib.Lyrics(lines, null, false) else Lrclib.Lyrics(emptyList(), t, false)
    }

    /** OpenSubsonic getLyricsBySongId: the first structured lyrics, timed or plain; null when there are none. */
    fun fromServer(r: JSONObject): Lrclib.Lyrics? {
        val first = r.optJSONObject("lyricsList")?.optJSONArray("structuredLyrics")?.optJSONObject(0) ?: return null
        val arr = first.optJSONArray("line") ?: return null
        val lines = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        if (lines.isEmpty()) return null
        return if (first.optBoolean("synced")) Lrclib.Lyrics(lines.map { LyricLine(it.optLong("start"), it.optString("value")) }, null, false)
        else Lrclib.Lyrics(emptyList(), lines.joinToString("\n") { it.optString("value") }, false)
    }

    /** The .lrc next to a file: same name, the other extension ("Song.mp3" -> "Song.lrc"). */
    fun lrcName(fileName: String): String = fileName.substringBeforeLast('.') + ".lrc"
}
