package io.github.oberlellek.snapcrack

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Warnings and errors of the app, also written to a small file on the phone (logcat is not
 * readable without a computer). Shared with the developer only when the user copies the
 * diagnostics report from the settings.
 */
object AppLog {
    private const val MAX_BYTES = 512 * 1024
    @Volatile private var dir: File? = null
    private val format = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT)

    fun init(context: Context) {
        dir = File(context.filesDir, "logs").apply { mkdirs() }
    }

    /** Directory for log files (also used by the Matrix SDK's own log). */
    fun directory(context: Context): File = dir ?: File(context.filesDir, "logs").apply { mkdirs() }

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        write("I", tag, message, null)
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        Log.w(tag, message, error)
        write("W", tag, message, error)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        Log.e(tag, message, error)
        write("E", tag, message, error)
    }

    @Synchronized
    private fun write(level: String, tag: String, message: String, error: Throwable?) {
        val directory = dir ?: return
        runCatching {
            val file = File(directory, "app.log")
            if (file.length() > MAX_BYTES) file.renameTo(File(directory, "app.log.1"))
            val cause = error?.let { e ->
                " | " + e.toString() + (e.stackTrace.take(6).joinToString("") { "\n    at $it" })
            }.orEmpty()
            file.appendText("${format.format(Date())} $level/$tag: $message$cause\n")
        }
    }

    /** The last [lines] lines of the app log. */
    @Synchronized
    fun tail(lines: Int): String {
        val directory = dir ?: return ""
        return runCatching {
            listOf(File(directory, "app.log.1"), File(directory, "app.log"))
                .filter { it.exists() }
                .flatMap { it.readLines() }
                .takeLast(lines)
                .joinToString("\n")
        }.getOrDefault("")
    }
}
