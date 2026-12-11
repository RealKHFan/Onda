package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.core.Track
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File
import java.security.MessageDigest
import java.util.logging.Level
import java.util.logging.Logger

/** Finds music files in your folders and reads their tags and covers. */
object Scanner {
    /** What the player bar and "Song info" show about a file. */
    data class AudioInfo(val format: String, val bitrateKbps: Long, val sampleRate: Int, val bits: Int, val channels: String, val bytes: Long, val modified: Long) {
        /** "FLAC · 24-bit · 96 kHz", "MP3 · 320 kbps". */
        val badge: String get() = io.github.realkhfan.onda.core.Quality.badge(format, bitrateKbps, sampleRate, bits)
    }

    fun audioInfo(f: File): AudioInfo? = runCatching {
        val h = org.jaudiotagger.audio.AudioFileIO.read(f).audioHeader
        AudioInfo(h.format.substringBefore(' ').ifBlank { f.extension }, h.bitRateAsNumber, h.sampleRateAsNumber, h.bitsPerSample, h.channels.orEmpty(), f.length(), f.lastModified())
    }.getOrNull()

    private val exts = setOf("mp3", "m4a", "flac", "ogg", "oga", "opus", "wav", "aac")
    fun isAudio(f: File) = f.isFile && f.extension.lowercase() in exts
    // Covers by their picture (before 0.28.3 by album: songs of one album shared the first cover found, and a new cover in a file
    // never replaced it). Those old ones go, so files with a cover are read again once.
    private val artDir = File(Store.cache, "covers").apply { mkdirs(); File(Store.cache, "art").takeIf { it.isDirectory }?.deleteRecursively() }

    init {
        Logger.getLogger("org.jaudiotagger").level = Level.OFF // it logs every file it reads
    }

    /** Files that didn't change since [known] are not read again. */
    fun scan(folders: List<String>, known: Map<String, Pair<Long, Track>>): Map<String, Pair<Long, Track>> {
        val out = LinkedHashMap<String, Pair<Long, Track>>()
        for (root in folders.map(::File).filter { it.isDirectory }) {
            root.walkTopDown().onEnter { !it.name.startsWith(".") }
                .filter { it.isFile && it.extension.lowercase() in exts }
                .forEach { f ->
                    val m = f.lastModified()
                    out[f.absolutePath] = known[f.absolutePath]?.takeIf { (d, t) -> d == m && t.artUri?.let { File(it).isFile } != false }
                        ?: (m to read(f, root.name))
                }
        }
        if (folders.all { File(it).isDirectory }) tidyArt(out.values.map { it.second })
        return out
    }

    /** Covers no song uses any more go (after a scan that read every folder). */
    internal fun tidyArt(songs: List<Track>) {
        val used = songs.mapNotNullTo(HashSet()) { t -> t.artUri?.let { File(it).name } }
        artDir.listFiles()?.filter { it.name !in used && !it.name.endsWith(".part") }?.forEach { it.delete() }
    }

    fun read(f: File, folderName: String): Track {
        var title = ""; var artist = ""; var album = ""; var albumArtist = ""; var trackNo = 0; var durMs = 0L
        var art: ByteArray? = null
        runCatching {
            val af = AudioFileIO.read(f)
            durMs = af.audioHeader.trackLength * 1000L
            af.tag?.let { tag ->
                title = tag.getFirst(FieldKey.TITLE).trim()
                artist = tag.getFirst(FieldKey.ARTIST).trim()
                album = tag.getFirst(FieldKey.ALBUM).trim()
                albumArtist = tag.getFirst(FieldKey.ALBUM_ARTIST).trim()
                trackNo = tag.getFirst(FieldKey.TRACK).substringBefore('/').trim().toIntOrNull() ?: 0
                art = tag.firstArtwork?.binaryData
            }
        } // unreadable tags: the file still counts, named from its file name
        if (title.isEmpty()) {
            val base = f.nameWithoutExtension
            if (" - " in base && artist.isEmpty()) { artist = base.substringBefore(" - ").trim(); title = base.substringAfter(" - ").trim() } else title = base
        }
        val a = artist.ifEmpty { "Unknown artist" }
        val alb = album.ifEmpty { "Unknown album" }
        val aa = albumArtist.ifEmpty { a }
        val uri = f.toURI().toString()
        return Track(uri, uri, title, a, alb, aa, trackNo, durMs, folderName, art?.let { cover(it) }, f.name)
    }

    /** A file's cover, kept by its picture: songs with the same picture share one file, each song shows its own. */
    internal fun cover(bytes: ByteArray): String? = runCatching {
        val file = File(artDir, MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) })
        if (!file.exists()) File(artDir, file.name + ".part").apply { writeBytes(bytes) }.renameTo(file)
        file.absolutePath.takeIf { file.isFile }
    }.getOrNull()
}
