package io.github.realkhfan.onda.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Onda's last freeze or crash as Android kept it (Android 11+): when, why, and for a freeze the state of every thread of
 * Onda's at that moment. Only ever saved where you choose (Settings → Freeze or crash report); nothing is sent anywhere.
 */
object ExitReports {
    data class Report(val reason: String, val at: Long, val text: () -> String)

    /** The newest freeze or crash in the last [days] days (Android's, or a hang Onda noted itself), or null. */
    fun last(ctx: Context, days: Int = 7): Report? {
        val since = System.currentTimeMillis() - days * 86_400_000L
        val info = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) null
        else runCatching { ctx.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(ctx.packageName, 0, 16) }
            .getOrNull().orEmpty().filter { it.timestamp >= since && reasonName(it.reason) != null }.maxByOrNull { it.timestamp }
        val hung = Watchdog.recordedAt().takeIf { it >= since && Watchdog.recorded() != null }
        return when {
            info != null && (hung == null || info.timestamp >= hung) -> Report(reasonName(info.reason)!!, info.timestamp) { text(ctx, info) }
            hung != null -> Report("Hung", hung) { text(ctx, info) }
            else -> null
        }
    }

    /** Freezes and crashes Android ended Onda for, into the Problems page (each once: they're known by their moment). */
    fun noteProblems(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching { ctx.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(ctx.packageName, 0, 16) }.getOrNull().orEmpty()
            .sortedBy { it.timestamp }.forEach { i -> problem(i.reason)?.let { (where, what) -> ProblemLog.note(where, what, i.description.orEmpty(), i.timestamp) } }
    }

    /** Where and what for the page; null for what's no problem (Android closing Onda in the background for memory). */
    internal fun problem(reason: Int): Pair<String, String>? = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "freeze" to "Onda froze and Android closed it"
        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash" to "Onda crashed"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "crash" to "Android closed Onda for using too much"
        else -> null
    }

    fun write(report: Report, out: OutputStream) = out.write(report.text().toByteArray())

    private fun reasonName(reason: Int): String? = when (reason) {
        ApplicationExitInfo.REASON_ANR -> "Froze (not responding)"
        ApplicationExitInfo.REASON_CRASH -> "Crashed"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crashed (native)"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Closed for lack of memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Closed for using too much"
        else -> null
    }

    private fun text(ctx: Context, info: ApplicationExitInfo?): String = buildString {
        val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        appendLine("Onda ${version ?: "?"} on Android ${Build.VERSION.RELEASE} (${Build.MODEL})")
        // What Onda noted itself: the screen's thread when it hung, every thread when memory ran high.
        Watchdog.recorded()?.let { appendLine(); appendLine("Noted by Onda:"); appendLine(it) }
        ProblemLog.text()?.let { appendLine(); appendLine("Problems page:"); appendLine(it) }
        if (info == null) return@buildString
        appendLine()
        appendLine("Android's record: ${reasonName(info.reason)} at ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(info.timestamp))}")
        appendLine("Android's note: ${info.description ?: "-"}")
        appendLine("Memory: ${info.pss / 1024} MB in use, ${info.rss / 1024} MB resident")
        appendLine()
        // For a freeze: every thread's stack at that moment (the main one shows what held the screen).
        val trace = runCatching { info.traceInputStream?.use { it.readBytes().decodeToString() } }.getOrNull()
        append(trace ?: "(Android kept no thread list for this one.)")
    }
}
