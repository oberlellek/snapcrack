package io.github.oberlellek.snapcrack

import android.app.Application
import android.content.Context
import android.os.Build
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

    /** Returns and deletes the last crash report, if any. */
    fun consume(context: Context): String? {
        val file = File(context.filesDir, FILE)
        if (!file.exists()) return null
        return runCatching { file.readText() }.getOrNull().also { file.delete() }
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
