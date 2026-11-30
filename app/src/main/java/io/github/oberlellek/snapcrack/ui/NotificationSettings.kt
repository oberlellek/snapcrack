package io.github.oberlellek.snapcrack.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import io.github.oberlellek.snapcrack.messaging.Notifier
import io.github.oberlellek.snapcrack.messaging.Push

/** Notification permission, UnifiedPush status and diagnostics (shared by both app versions). */
@Composable
fun NotificationSettings(refresh: Int, onPushChanged: () -> Unit) {
    val context = LocalContext.current
    var localRefresh by remember { mutableIntStateOf(0) }
    val key = refresh + localRefresh
    val notifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { localRefresh++ }

    SectionTitle("Benachrichtigungen")
    val allowed = remember(key) { Notifier.canNotify(context) }
    Info("Erlaubt", if (allowed) "ja" else "nein")
    if (!allowed && Build.VERSION.SDK_INT >= 33) {
        OutlinedButton(
            onClick = { notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
            modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text("Benachrichtigungen erlauben") }
    }

    val distributors = remember(key) { Push.distributors(context) }
    val current = remember(key) { Push.currentDistributor(context) }
    val status = remember(key) { Push.status(context) }
    Info(
        "Push (UnifiedPush)",
        when {
            distributors.isEmpty() -> "keine Push-App installiert"
            status == Push.STATUS_ACTIVE && current != null -> "aktiv über ${Push.label(context, current)}"
            status == Push.STATUS_FAILED -> "Einrichtung fehlgeschlagen"
            else -> "aus"
        },
    )
    val lastWakeUp = remember(key) { Push.lastWakeUp(context) }
    val (lastSync, lastSyncOutcome) = remember(key) { Push.lastBackgroundSync(context) }
    Info("Letzter Weckruf", if (lastWakeUp > 0) timeAgo(lastWakeUp) else "noch keiner")
    Info(
        "Letzter Abruf im Hintergrund",
        if (lastSync > 0) "${timeAgo(lastSync)} · $lastSyncOutcome" else "noch keiner",
    )
    if (distributors.isEmpty()) {
        Text(
            "Installiere ntfy (F-Droid oder Play Store), damit neue Snaps sofort ankommen. Ohne Push-App " +
                "fragt Snapcrack etwa alle 30 Minuten nach. Wenn du einen eigenen ntfy-Server nutzt, trag ihn in " +
                "ntfy als Standard-Server ein, bevor du hier auf „Push einrichten“ tippst.",
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 13.sp,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        OutlinedButton(
            onClick = {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, "https://ntfy.sh/docs/subscribe/phone/".toUri())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) { Text("ntfy herunterladen") }
    }
    if (distributors.isNotEmpty()) {
        OutlinedButton(
            onClick = { context.findActivity()?.let { Push.setUp(it) { localRefresh++ } } },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        ) { Text(if (status == Push.STATUS_ACTIVE) "Push neu verbinden" else "Push einrichten") }
    }
    if (status == Push.STATUS_ACTIVE) {
        TextButton(
            onClick = {
                Push.disable(context)
                onPushChanged()
                localRefresh++
            },
            modifier = Modifier.padding(horizontal = 8.dp),
        ) { Text("Push ausschalten") }
    }
    OutlinedButton(
        onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    ) { Text("Benachrichtigungs-Einstellungen") }
}

@Composable
fun Info(label: String, value: String) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
        Text(value, color = Color.White, fontSize = 15.sp)
    }
}
