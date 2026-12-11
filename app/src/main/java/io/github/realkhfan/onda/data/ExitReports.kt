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

    /** The newest freeze or crash in the last [days] days, or null. */
    fun last(ctx: Context, days: Int = 7): Report? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return null
        val since = System.currentTimeMillis() - days * 86_400_000L
        val info = runCatching { am.getHistoricalProcessExitReasons(ctx.packageName, 0, 16) }.getOrNull().orEmpty()
            .filter { it.timestamp >= since && reasonName(it.reason) != null }.maxByOrNull { it.timestamp } ?: return null
        return Report(reasonName(info.reason)!!, info.timestamp) { text(ctx, info) }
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

    private fun text(ctx: Context, info: ApplicationExitInfo): String = buildString {
        val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        appendLine("Onda ${version ?: "?"} on Android ${Build.VERSION.RELEASE} (${Build.MODEL})")
        appendLine("What happened: ${reasonName(info.reason)} at ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(info.timestamp))}")
        appendLine("Android's note: ${info.description ?: "-"}")
        appendLine("Memory: ${info.pss / 1024} MB in use, ${info.rss / 1024} MB resident")
        appendLine()
        // For a freeze: every thread's stack at that moment (the main one shows what held the screen).
        val trace = runCatching { info.traceInputStream?.use { it.readBytes().decodeToString() } }.getOrNull()
        append(trace ?: "(Android kept no thread list for this one.)")
    }
}
