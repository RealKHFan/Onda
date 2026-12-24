package io.github.realkhfan.onda.data

import io.github.realkhfan.onda.core.LinkSync
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What went wrong on this device (downloads, playback, writes, syncs, freezes, crashes), and on the linked one, for the Problems page,
 * which shows Onda Server's own list with it. Kept for [KEEP_MS]; the same problem again within a day counts up. Each device keeps its own
 * and gets the other's with a sync; clearing on one clears both. Nothing leaves your devices.
 */
object ProblemLog {
    const val KEEP_MS = 14L * 24 * 3_600_000
    const val KEEP = 300
    private const val AGAIN_MS = 24L * 3_600_000
    private const val DETAIL = 4_000

    const val PHONE = "phone"
    const val PC = "pc"

    private var file: File? = null
    /** Which one this is: [PHONE] or [PC]. */
    var device = PHONE; private set
    private var own = listOf<Subsonic.Problem>()
    private var other = listOf<Subsonic.Problem>()
    /** Everything up to here was cleared, on either device. */
    private var cleared = 0L
    /** When the other's list last came, and what your last look here covers of both: what came later stays new there. */
    private var received = 0L
    private var seen = 0L

    private val _problems = MutableStateFlow<List<Subsonic.Problem>>(emptyList())
    /** This device's and the linked one's, newest first. */
    val problems: StateFlow<List<Subsonic.Problem>> = _problems.asStateFlow()

    /** One at a time and off the caller's thread: a note can come from the screen's thread or the player's. */
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "onda-problems").apply { isDaemon = true } }

    @Synchronized fun load(dir: File, device: String) {
        flush()
        this.device = device
        val early = if (file == null) own.map { it.copy(from = device) } else emptyList() // noted before this was loaded
        file = File(dir, "problems.json")
        val o = runCatching { JSONObject(file!!.readText()) }.getOrNull()
        own = LinkSync.problems(o?.optJSONArray("own")) + early; other = LinkSync.problems(o?.optJSONArray("other"))
        cleared = o?.optLong("cleared") ?: 0; received = o?.optLong("received") ?: 0; seen = o?.optLong("seen") ?: 0
        if (early.isEmpty()) show() else changed()
    }

    /** [load], unless it was: for work that runs without the app's screen. */
    fun ensure(dir: File, device: String) { if (file == null) load(dir, device) }

    /**
     * Keeps a problem: [what] in plain words and the same each time (so repeats count up), [where] it happened ([Subsonic.problemPlace]),
     * and what differs from time to time or only helps to find the cause ([detail]).
     */
    @Synchronized fun note(where: String, what: String, detail: String = "", at: Long = System.currentTimeMillis()) {
        if (at <= cleared) return
        val w = safe(what).take(500); val d = safe(detail).trim().take(DETAIL)
        val last = own.firstOrNull { it.where == where && it.what == w }
        if (last != null && last.at == at) return // told before (a crash Android reports at every start)
        own = if (last != null && kotlin.math.abs(at - last.at) < AGAIN_MS)
            own.map { if (it === last) it.copy(at = maxOf(at, it.at), times = it.times + 1, detail = d.ifEmpty { it.detail }) else it }
        else own + Subsonic.Problem(at, where, w, null, 1, d, device)
        changed()
    }

    /** A login token in an address (a failed request's) never gets into the list. */
    private fun safe(s: String) = s.replace(SECRET, "$1…")
    private val SECRET = Regex("([?&][tsp]=)[^&\\s\"]+")

    /** Clears both devices' (the other one's at the next sync). */
    @Synchronized fun clear(at: Long = System.currentTimeMillis()) { cleared = maxOf(cleared, at); changed() }

    /** You looked at the page: what the other device had sent by then isn't new there either. */
    @Synchronized fun see(at: Long = System.currentTimeMillis()) {
        val s = minOf(at, received)
        if (s > seen) { seen = s; changed() }
    }

    @Synchronized fun forSync() = LinkSync.Problems(own, cleared, seen)

    /** What a sync brought; returns up to when you've seen them on the other device. */
    @Synchronized fun take(p: LinkSync.Problems, at: Long = System.currentTimeMillis()): Long {
        // shortcut: one linked device's list at a time, keep one per device if several phones link to one PC
        other = p.items.filter { it.from != device }
        cleared = maxOf(cleared, p.cleared)
        received = at
        changed()
        return p.seen
    }

    /** Changes when the other device should hear of something: a new kind of problem, cleared, seen. Repeats and the sync's own don't count, or a failing sync would start the next one. */
    @Synchronized fun mark(): Int = listOf(own.filter { it.where != "link" }.map { it.where + it.what }.toSet(), cleared, seen).hashCode()

    /** This device's, the linked one's and the [server]'s in one list, newest first, none older than two weeks. */
    fun all(server: List<Subsonic.Problem>, devices: List<Subsonic.Problem>, now: Long = System.currentTimeMillis()): List<Subsonic.Problem> =
        (server + devices).filter { it.at > now - KEEP_MS }.sortedByDescending { it.at }

    /** The list as text, for the freeze or crash report. */
    fun text(): String? = problems.value.takeIf { it.isNotEmpty() }?.joinToString("\n\n") { Subsonic.problemText(it) }

    private fun changed() { show(); save() }

    private fun show() {
        val from = maxOf(cleared, System.currentTimeMillis() - KEEP_MS)
        own = own.filter { it.at > from }.sortedBy { it.at }.takeLast(KEEP)
        other = other.filter { it.at > from }
        _problems.value = (own + other).sortedByDescending { it.at }
    }

    private fun save() {
        val f = file ?: return
        val o = JSONObject().put("own", LinkSync.problemsToJson(own)).put("other", LinkSync.problemsToJson(other))
            .put("cleared", cleared).put("received", received).put("seen", seen)
        writer.execute { runCatching { f.parentFile?.mkdirs(); File(f.path + ".tmp").apply { writeText(o.toString()) }.renameTo(f) } }
    }

    /** Waits until everything is on disk: before Onda ends after a crash. */
    fun flush() { runCatching { writer.submit {}.get(2, TimeUnit.SECONDS) } }
}
