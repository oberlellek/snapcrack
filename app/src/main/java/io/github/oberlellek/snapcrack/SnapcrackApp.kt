package io.github.oberlellek.snapcrack

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Notifier
import io.github.oberlellek.snapcrack.messaging.SyncWorker
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SnapcrackApp : Application() {
    val messenger: Messenger by lazy { Messenger(this) }

    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        CrashLog.install(this)
        Notifier.createChannels(this)
        SyncWorker.schedulePeriodic(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = messenger.onForeground()
            override fun onStop(owner: LifecycleOwner) = messenger.onBackground()
        })
    }

    companion object {
        fun messenger(context: Context): Messenger = (context.applicationContext as SnapcrackApp).messenger
    }
}

/**
 * Writes uncaught crashes to a file and shows them on the next start, so testers can copy the
 * report without needing adb.
 */
object CrashLog {
    private const val FILE = "last_crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { File(appContext.filesDir, FILE).writeText(report(thread, error)) }
            previous?.uncaughtException(thread, error)
        }
    }

    /**
     * Returns and deletes the last crash report, if any. Also reports crashes the app could not
     * catch itself (native code, e.g. the Matrix SDK, or the system killing a frozen app), which
     * Android records as the reason the process ended.
     */
    fun consume(context: Context): String? {
        val file = File(context.filesDir, FILE)
        val own = if (file.exists()) runCatching { file.readText() }.getOrNull().also { file.delete() } else null
        val system = newExitReports(context)
        return listOfNotNull(own, system).joinToString("\n\n").ifEmpty { null }
    }

    private const val EXIT_PREFS = "crash"
    private const val LAST_EXIT = "last_exit_seen"

    private fun newExitReports(context: Context): String? =
        if (Build.VERSION.SDK_INT >= 30) newExitReportsApi30(context) else null

    @RequiresApi(30)
    private fun newExitReportsApi30(context: Context): String? {
        val prefs = context.getSharedPreferences(EXIT_PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getLong(LAST_EXIT, 0)
        val exits = exitReasons(context).filter { it.timestamp > seen }
        exits.maxOfOrNull { it.timestamp }?.let { newest -> prefs.edit { putLong(LAST_EXIT, newest) } }
        if (seen == 0L) return null // first start with this check: older history is not news
        val crashes = exits.filter {
            it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_ANR ||
                (it.reason == ApplicationExitInfo.REASON_CRASH && !File(context.filesDir, FILE).exists())
        }
        if (crashes.isEmpty()) return null
        return buildString {
            appendLine("Snapcrack ${BuildConfigInfo.versionName} (${BuildConfigInfo.versionCode})")
            appendLine("Gerät: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            crashes.forEach { appendLine(); append(describe(it, withTrace = true)) }
            appendLine()
            appendLine("--- Protokoll vor dem Absturz ---")
            append(AppLog.tail(80))
        }
    }

    @RequiresApi(30)
    private fun exitReasons(context: Context): List<ApplicationExitInfo> =
        runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getHistoricalProcessExitReasons(null, 0, 10)
        }.getOrDefault(emptyList())

    /** The last few times the app ended, for the diagnostics report (with details of the latest crash). */
    fun recentExits(context: Context): String =
        if (Build.VERSION.SDK_INT >= 30) recentExitsApi30(context) else ""

    @RequiresApi(30)
    private fun recentExitsApi30(context: Context): String {
        val exits = exitReasons(context).take(5)
        val latestCrash = exits.firstOrNull { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_ANR }
        return exits.joinToString("\n") { describe(it, withTrace = it === latestCrash) }
    }

    @RequiresApi(30)
    private fun describe(exit: ApplicationExitInfo, withTrace: Boolean): String {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(exit.timestamp))
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Absturz in nativem Code"
            ApplicationExitInfo.REASON_CRASH -> "Absturz (Java/Kotlin)"
            ApplicationExitInfo.REASON_ANR -> "App reagierte nicht (ANR)"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "Speicher knapp"
            ApplicationExitInfo.REASON_SIGNALED -> "vom System beendet (Signal ${exit.status})"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "vom Nutzer beendet"
            ApplicationExitInfo.REASON_EXIT_SELF -> "normal beendet"
            else -> "Grund ${exit.reason}"
        }
        return buildString {
            append("$time · $reason")
            exit.description?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
            if (withTrace && (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || exit.reason == ApplicationExitInfo.REASON_ANR)) {
                val trace = runCatching { exit.traceInputStream?.use { it.readBytes() } }.getOrNull()
                if (trace != null) {
                    appendLine()
                    // Native crashes come as a binary tombstone; its readable parts (abort message,
                    // function names of the backtrace) are enough to find the cause.
                    append((Tombstone.summarize(trace) ?: readableParts(trace)).take(20_000))
                }
            }
        }
    }

    private fun readableParts(bytes: ByteArray): String {
        val text = bytes.decodeToString()
        if (text.count { it == '\n' } > 10 && !text.contains('\u0000')) return text
        return Regex("[\\x20-\\x7e]{6,}").findAll(String(bytes, Charsets.ISO_8859_1)).map { it.value }.distinct().joinToString("\n")
    }

    private fun report(thread: Thread, error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
        return buildString {
            appendLine("Snapcrack ${BuildConfigInfo.versionName} (${BuildConfigInfo.versionCode})")
            appendLine("Gerät: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Zeit: $time, Thread: ${thread.name}")
            appendLine()
            append(trace)
        }
    }
}

/** Version info filled in by [MainActivity] at startup (avoids enabling BuildConfig). */
object BuildConfigInfo {
    var versionName: String = "?"
    var versionCode: Long = 0
}
