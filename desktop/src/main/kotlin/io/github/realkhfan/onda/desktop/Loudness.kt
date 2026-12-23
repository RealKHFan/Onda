package io.github.realkhfan.onda.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.realkhfan.onda.core.LinkSync
import io.github.realkhfan.onda.core.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.freedesktop.gstreamer.Bus
import org.freedesktop.gstreamer.Gst
import org.freedesktop.gstreamer.Pipeline
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.pow

/**
 * Volume normalisation: each song's loudness is measured once (ReplayGain analysis by GStreamer, decoding the whole
 * song faster than real time) and every song then plays at about the same level. Your files are never changed.
 */
object Loudness {
    /** [db]: ReplayGain track gain; [peak]: the loudest sample (1.0 = full scale). */
    data class Gain(val db: Double, val peak: Double)
    class State(val running: Boolean = false, val done: Int = 0, val total: Int = 0)

    // ReplayGain's 89 dB reference is about -18 LUFS; +4 dB lands at -14 LUFS, Spotify's "normal" level.
    private const val PREAMP = 4.0
    private val file = File(Store.data, "loudness.json")
    var gains by mutableStateOf(read()); private set
    var state by mutableStateOf(State()); private set
    private val failed = HashSet<String>() // unreadable this run: not tried again until Onda restarts
    private var job: Job? = null

    /**
     * The volume factor for a song: turned to about -14 LUFS, and boosted only as far as its peak allows (never clipping).
     * Songs not measured (previews, free songs) get the typical gain of your measured songs, so they fit in too.
     */
    /** Your Proton Drive songs, measured once by Onda Server (set from its song list): nothing to download to measure them. */
    @Volatile var server: Map<String, Gain> = emptyMap()

    private fun of(id: String) = gains[id] ?: server[id]

    /** What your phone measured (from the last sync), for songs that turn up here later too. */
    private val knownFile = File(Store.data, "loudness-known.json")
    private var known: Map<String, LinkSync.Loud> = runCatching { LinkSync.loudFromJson(JSONObject(knownFile.readText())) }.getOrDefault(emptyMap())

    /** This PC's measurements for the phone. [raw]: your files with their own tags. */
    fun forSync(raw: List<Track>): Map<String, LinkSync.Loud> =
        known + raw.mapNotNull { t -> gains[t.id]?.let { g -> LinkSync.loudKey(t)?.let { it to LinkSync.Loud(g.db, g.peak) } } }

    fun fromSync(loud: Map<String, LinkSync.Loud>, raw: List<Track>, drive: List<Track>) {
        if (loud != known) { known = loud; runCatching { knownFile.writeText(LinkSync.loudToJson(loud).toString()) } }
        adopt(raw, drive)
    }

    /** Songs measured elsewhere (your phone, or Onda Server's copy of the same song) aren't measured again here. */
    fun adopt(raw: List<Track>, drive: List<Track>) {
        val all = drive.mapNotNull { t -> server[t.id]?.let { g -> LinkSync.loudKey(t)?.let { it to LinkSync.Loud(g.db, g.peak) } } }.toMap() + known
        val found = raw.filter { it.id !in gains }.mapNotNull { t -> LinkSync.loudOf(all, t)?.let { t.id to Gain(it.gain, it.peak) } }
        if (found.isNotEmpty()) { gains = gains + found; save() }
    }

    fun factor(id: String, album: List<String> = emptyList()): Double {
        val g = of(id)
        val db = albumGain(album) ?: g?.db ?: typical() ?: return 1.0
        return factorFor(db, g?.peak ?: 1.0)
    }

    /** One gain for a whole album (its average loudness), so quiet and loud songs keep their difference, as the artist meant. */
    fun albumGain(ids: List<String>): Double? {
        val dbs = ids.mapNotNull { of(it)?.db }.takeIf { it.size >= 2 } ?: return null
        return -10 * kotlin.math.log10(dbs.map { 10.0.pow(-it / 10) }.average()) // averaged as loudness (power), not as numbers
    }

    fun factorFor(db: Double, peak: Double): Double = minOf(10.0.pow((db + PREAMP) / 20), 1.0 / peak.coerceAtLeast(0.05)).coerceIn(0.05, 4.0)

    private fun typical(): Double? = (gains.values + server.values).map { it.db }.sorted().takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }

    /** Measures, one at a time in the background, the songs not measured yet. [songs]: id to a URI GStreamer can open. */
    fun measure(scope: CoroutineScope, songs: List<Pair<String, String>>) {
        if (job?.isActive == true) return
        val todo = songs.filter { it.first !in gains && it.first !in server && it.first !in failed }.distinctBy { it.first }
        if (todo.isEmpty()) return
        state = State(true, 0, todo.size)
        job = scope.launch {
            val found = HashMap<String, Gain>()
            try {
                for ((i, s) in todo.withIndex()) {
                    if (s.first in gains) continue // came from the phone meanwhile
                    val g = withContext(Dispatchers.IO) { runCatching { analyse(s.second) }.getOrNull() }
                    if (g != null) found[s.first] = g else failed += s.first
                    state = State(true, i + 1, todo.size)
                    if (found.size >= 25) { gains = gains + found; found.clear(); save() }
                }
            } finally {
                gains = gains + found
                save()
                state = State()
            }
        }
    }

    fun stop() { job?.cancel() }

    /** Decodes [uri] and returns its ReplayGain track gain and peak; null if it can't be read. */
    fun analyse(uri: String): Gain? {
        if (!Gst.isInitialized()) Gst.init(org.freedesktop.gstreamer.Version.of(1, 16), "Onda")
        val p = Gst.parseLaunch("uridecodebin name=src ! audioconvert ! audioresample ! rganalysis ! fakesink sync=false") as Pipeline
        try {
            p.getElementByName("src").set("uri", uri)
            var gain: Double? = null
            var peak: Double? = null
            val done = CountDownLatch(1)
            // The analysis is posted at the end, after any ReplayGain tags the file had: the last value wins.
            p.bus.connect(Bus.TAG { _, tags ->
                tags.getValues("replaygain-track-gain").lastOrNull()?.let { gain = (it as Number).toDouble() }
                tags.getValues("replaygain-track-peak").lastOrNull()?.let { peak = (it as Number).toDouble() }
            })
            p.bus.connect(Bus.EOS { done.countDown() })
            p.bus.connect(Bus.ERROR { _, _, _ -> gain = null; done.countDown() })
            p.play()
            if (!done.await(180, TimeUnit.SECONDS)) return null
            return gain?.takeIf { !it.isNaN() }?.let { Gain(it, peak?.takeIf { x -> x > 0 && !x.isNaN() } ?: 1.0) }
        } finally {
            p.stop()
            p.dispose()
        }
    }

    private fun read(): Map<String, Gain> = runCatching {
        val o = JSONObject(file.readText())
        o.keySet().associateWith { k -> o.getJSONArray(k).let { Gain(it.getDouble(0), it.getDouble(1)) } }
    }.getOrDefault(emptyMap())

    private fun save() {
        runCatching {
            val o = JSONObject()
            gains.forEach { (k, g) -> o.put(k, org.json.JSONArray().put(g.db).put(g.peak)) }
            File(file.path + ".tmp").apply { writeText(o.toString()) }.renameTo(file)
        }
    }
}
