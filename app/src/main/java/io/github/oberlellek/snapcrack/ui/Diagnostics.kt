package io.github.oberlellek.snapcrack.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oberlellek.snapcrack.AppLog
import io.github.oberlellek.snapcrack.BuildConfigInfo
import io.github.oberlellek.snapcrack.CrashLog
import java.io.File

/** "Fehlerprotokoll": everything needed to find a problem, to send to the developer. */
@Composable
fun DiagnosticsSection() {
    val context = LocalContext.current
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    SectionTitle("Fehlersuche")
    Text(
        "Das Protokoll enthält Geräte-, Benutzer- und Chat-Kennungen und technische Abläufe, aber keine " +
            "Nachrichten oder Bilder. Es verlässt das Handy nur, wenn du es selbst weitergibst.",
        color = Color.White.copy(alpha = 0.6f),
        fontSize = 13.sp,
        modifier = Modifier.padding(horizontal = 16.dp),
    )
    OutlinedButton(
        onClick = {
            val report = Diagnostics.report(context)
            clipboard.setText(AnnotatedString(report))
            copied = true
            context.startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Snapcrack Fehlerprotokoll")
                        .putExtra(Intent.EXTRA_TEXT, report),
                    "Fehlerprotokoll teilen",
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    ) { Text(if (copied) "Kopiert – nochmal teilen" else "Fehlerprotokoll teilen") }
}

object Diagnostics {
    private const val MAX_CHARS = 150_000

    fun report(context: Context): String = buildString {
        appendLine("Snapcrack ${BuildConfigInfo.versionName} (${BuildConfigInfo.versionCode}), ${context.packageName}")
        appendLine("Gerät: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine()
        appendLine("--- Letzte Beendigungen der App ---")
        appendLine(CrashLog.recentExits(context))
        appendLine()
        appendLine("--- App-Protokoll ---")
        appendLine(AppLog.tail(300))
        val sdk = File(AppLog.directory(context), "sdk").listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }.orEmpty()
        if (sdk.isNotEmpty()) {
            appendLine()
            appendLine("--- Matrix-SDK-Protokoll ---")
            // Newest lines last; long reports are cut at the front.
            val lines = sdk.takeLast(2).flatMap { runCatching { it.readLines() }.getOrDefault(emptyList()) }
            append(lines.joinToString("\n").takeLast(MAX_CHARS - length.coerceAtMost(MAX_CHARS / 2)))
        }
    }.takeLast(MAX_CHARS)
}
