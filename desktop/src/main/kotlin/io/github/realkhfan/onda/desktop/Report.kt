package io.github.realkhfan.onda.desktop

import io.github.realkhfan.onda.data.ProblemLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The PC's freeze / crash report, like the phone's (Settings → Freeze or crash report): Onda's own notes (when the window's
 * thread hung, errors in the window, songs that failed to download or come from your phone) plus this start's and the last
 * start's log, saved as one file to send.
 */
object Report {
    private const val STALL_MS = 2_500L
    private const val PAUSED_MS = 1_500L
    private const val KEEP = 12
    private const val MAX_CHARS = 60_000
    private const val LOG_CHARS = 200_000

    /** Where the notes go (tests point it elsewhere). */
    internal var file = File(Store.cache, "notes.txt")

    @Volatile private var started = false
    @Volatile private var answered = 0L
    private val stamp get() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())

    /** Watches the window's thread: a note with what it was doing when it hasn't answered for [STALL_MS] (once per hang). */
    fun start() {
        if (started) return
        started = true
        // The window system is set up here, on the main thread: Java names the app (the window's class, which the taskbar groups
        // by and the app menu's entry names) after the bottom of the thread that sets it up first. The watchdog's thread did, so
        // 0.34.0's window was "java-lang-Thread" and stood apart from the pinned Onda.
        runCatching { java.awt.Toolkit.getDefaultToolkit() }
        answered = System.nanoTime() / 1_000_000
        Thread({
            var stalled = false
            while (true) {
                java.awt.EventQueue.invokeLater { answered = System.nanoTime() / 1_000_000 }
                val before = System.nanoTime() / 1_000_000
                Thread.sleep(500)
                val now = System.nanoTime() / 1_000_000
                val stall = stalledFor(now - before, now - answered)
                if (stall == null && now - before > PAUSED_MS) answered = now // the PC slept: nothing hung
                if (stall != null && !stalled) {
                    stalled = true
                    hang(stall)
                } else if (stall == null) stalled = false
            }
        }, "Onda watchdog").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }.start()
    }

    /** How long the window's thread was stuck, or null; a much longer [slept] means the whole PC was paused (suspend). */
    internal fun stalledFor(slept: Long, waited: Long): Long? = if (slept <= PAUSED_MS && waited > STALL_MS) waited else null

    private fun hang(ms: Long) {
        val ui = Thread.getAllStackTraces().entries.firstOrNull { it.key.name.startsWith("AWT-EventQueue") }
        add(buildString {
            appendLine("$stamp: The window's thread hasn't answered for ${ms / 1000.0} s")
            appendLine(memory())
            ui?.let { (t, stack) -> appendLine("-- ${t.name} (the window's thread):"); stack.take(60).forEach { appendLine("    at $it") } }
        })
        ProblemLog.note("freeze", "The window didn't answer for a while", "${ms / 1000.0} s\n" + ui?.value.orEmpty().take(40).joinToString("\n") { "at $it" })
    }

    /** A short note: an error in the window, a failed download. */
    fun event(what: String) = add("$stamp: $what")

    /** An error with where it happened (the first lines of its stack). */
    fun error(where: String, e: Throwable) {
        add(buildString {
            appendLine("$stamp: $where: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(400)}")
            e.stackTrace.take(25).forEach { appendLine("    at $it") }
        })
        ProblemLog.note("crash", "$where: ${e.javaClass.simpleName}: ${e.message.orEmpty()}", e.stackTraceToString())
        ProblemLog.flush() // Onda may be about to end
    }

    @Synchronized private fun add(text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val old = Regex("(?m)^=== ").split(file.takeIf { it.isFile }?.readText().orEmpty()).filter { it.isNotBlank() }.map { "=== " + it.trimEnd() }
            file.writeText((old + "=== ${text.take(MAX_CHARS).trimEnd()}").takeLast(KEEP).joinToString("\n\n") + "\n")
        }
    }

    /** Onda's notes (newest last), or null. */
    fun recorded(): String? = file.takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }

    /** How many notes there are, and when the newest came. */
    fun count(): Int = recorded()?.let { Regex("(?m)^=== ").findAll(it).count() } ?: 0
    fun recordedAt(): Long = file.takeIf { it.isFile }?.lastModified() ?: 0L

    fun clear() { file.delete() }

    /** The whole report: what Onda is, its notes, then both logs (their ends, if long). */
    fun text(version: String?, logs: File = Store.cache): String = buildString {
        appendLine("Onda for Linux ${version ?: "(debug build)"} · report made $stamp")
        appendLine("Java ${System.getProperty("java.version")} · ${System.getProperty("os.name")} ${System.getProperty("os.version")} · " +
            "desktop ${System.getenv("XDG_CURRENT_DESKTOP") ?: "?"} (${System.getenv("XDG_SESSION_TYPE") ?: "?"}) · drawing: ${System.getProperty("skiko.renderApi") ?: "graphics card"}")
        appendLine(memory())
        appendLine()
        appendLine("== Onda's notes (hangs, errors, failed downloads)")
        appendLine(recorded() ?: "(none)")
        appendLine()
        appendLine("== Problems page (this PC and your phone)")
        appendLine(ProblemLog.text() ?: "(none)")
        for ((name, what) in listOf("onda.log" to "this start", "onda-previous.log" to "the last start")) {
            appendLine()
            appendLine("== $name ($what)")
            val f = File(logs, name)
            appendLine(if (f.isFile) f.readText().let { if (it.length > LOG_CHARS) "…" + it.takeLast(LOG_CHARS) else it } else "(none)")
        }
    }

    private fun memory(): String {
        val rt = Runtime.getRuntime()
        val mb = 1024 * 1024
        val resident = runCatching {
            File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLong()?.div(1024)
        }.getOrNull()
        return "Memory: ${resident ?: "?"} MB resident; Java ${(rt.totalMemory() - rt.freeMemory()) / mb} of ${rt.maxMemory() / mb} MB"
    }
}
