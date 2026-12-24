package io.github.realkhfan.onda.data

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Onda's own record of a hang, for the freeze report: Android's report of a freeze can come without Onda's threads (the phone
 * was too busy to take them). A thread here notes what the screen's thread was doing when it hasn't answered for [STALL_MS],
 * and what every thread was doing when Onda's memory passes [MEMORY_MB] (once per start). Kept in Onda's own storage (the last few), shown
 * and saved only through Settings → Freeze or crash report.
 */
object Watchdog {
    private const val STALL_MS = 2_500L
    private const val MEMORY_MB = 1_024L
    private const val PAUSED_MS = 1_500L
    private const val KEEP = 8
    private const val MAX_CHARS = 60_000

    @Volatile private var started = false
    @Volatile private var answered = 0L
    private var file: File? = null

    fun start(ctx: Context) {
        if (started) return
        started = true
        file = File(ctx.filesDir, "hangs.txt")
        val main = Handler(Looper.getMainLooper())
        answered = SystemClock.uptimeMillis()
        Thread({
            var stalled = false
            var memoryNoted = false
            while (true) {
                main.post { answered = SystemClock.uptimeMillis() }
                val before = SystemClock.uptimeMillis()
                Thread.sleep(500)
                val now = SystemClock.uptimeMillis()
                val waited = now - answered
                val stall = stalledFor(now - before, waited)
                if (stall == null && now - before > PAUSED_MS) answered = now
                if (stall != null && !stalled) {
                    stalled = true // once per hang
                    note("The screen's thread hasn't answered for ${stall / 1000.0} s", everyThread = false)
                } else if (stall == null) stalled = false
                if (!memoryNoted && residentMb() > MEMORY_MB) {
                    memoryNoted = true // once per start
                    note("Onda's memory passed $MEMORY_MB MB", everyThread = true)
                }
            }
        }, "Onda watchdog").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
    }

    /**
     * How long the screen's thread was stuck, or null. [slept] is how long the watcher's own half-second sleep really took:
     * much longer means Android paused all of Onda (it was in the background), so the screen's thread wasn't stuck.
     */
    internal fun stalledFor(slept: Long, waited: Long): Long? = if (slept <= PAUSED_MS && waited > STALL_MS) waited else null

    /** Where notes go, without the watching thread (tests). */
    internal fun at(f: File) { file = f }

    /** What was recorded (newest last), or null. */
    fun recorded(): String? = file?.takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }

    /** When the newest record was made (0: none). */
    fun recordedAt(): Long = file?.takeIf { it.isFile }?.lastModified() ?: 0L

    fun clear() { file?.delete() }

    /** A playback note (a song that stopped, what was done about it, the volume then): short, no thread lists. */
    fun event(ctx: Context, what: String) {
        file = File(ctx.filesDir, "hangs.txt") // the playback service can run without the screen
        event(what)
    }

    /** The same, from work that has no context at hand (renames, writes): into the file Onda already uses. */
    fun event(what: String) {
        val f = file ?: return
        val text = "=== ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())}: $what"
        runCatching {
            val old = Regex("(?m)^=== ").split(f.takeIf { it.isFile }?.readText().orEmpty()).filter { it.isNotBlank() }.map { "=== " + it.trimEnd() }
            f.writeText((old + text).takeLast(KEEP).joinToString("\n\n") + "\n")
        }
    }

    internal fun note(what: String, everyThread: Boolean) {
        val f = file ?: return
        val text = buildString {
            appendLine("=== ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())}: $what")
            appendLine(memory())
            val main = Looper.getMainLooper().thread
            appendLine("-- ${main.name} (the screen's thread):")
            main.stackTrace.take(60).forEach { appendLine("    at $it") }
            if (everyThread) Thread.getAllStackTraces().filterKeys { it != main && it.name != "Onda watchdog" }.entries
                .sortedByDescending { it.value.size }.take(40).forEach { (t, stack) ->
                    if (stack.isEmpty()) return@forEach
                    appendLine("-- ${t.name} (${t.state}):")
                    stack.take(25).forEach { appendLine("    at $it") }
                }
        }.take(MAX_CHARS)
        runCatching {
            // The last few only.
            val old = Regex("(?m)^=== ").split(f.takeIf { it.isFile }?.readText().orEmpty()).filter { it.isNotBlank() }.map { "=== " + it.trimEnd() }
            f.writeText((old + text.trimEnd()).takeLast(KEEP).joinToString("\n\n") + "\n")
        }
        problem(what, text)
    }

    /** What Onda itself noted as a problem, for the Problems page: the hang or the memory, with what it was doing. */
    private fun problem(what: String, text: String) = if (what.startsWith("The screen")) ProblemLog.note("freeze", "The screen didn't answer for a while", text)
        else ProblemLog.note("app", what, text)

    private fun memory(): String {
        val rt = Runtime.getRuntime()
        val mb = 1024 * 1024
        return "Memory: ${residentMb()} MB resident; Java ${(rt.totalMemory() - rt.freeMemory()) / mb} of ${rt.maxMemory() / mb} MB; " +
            "native ${Debug.getNativeHeapAllocatedSize() / mb} MB; Android ${Build.VERSION.RELEASE}"
    }

    /** VmRSS from /proc (cheap; no memory info call that could itself stall). */
    private fun residentMb(): Long = runCatching {
        File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.div(1024) ?: 0L
    }.getOrDefault(0L)
}
