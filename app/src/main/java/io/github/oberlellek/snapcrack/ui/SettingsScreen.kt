package io.github.oberlellek.snapcrack.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.BuildConfigInfo
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Notifier
import io.github.oberlellek.snapcrack.messaging.Push
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(messenger: Messenger, onBack: () -> Unit, onAccountDeleted: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by messenger.account.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    var confirmDelete by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }

    val notifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        ScreenHeader("Einstellungen", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            SectionTitle("Konto")
            Info("Benutzername", account?.username ?: "–")
            Info("Server", account?.serverUrl ?: "–")

            SectionTitle("Benachrichtigungen")
            val allowed = remember(refresh) { Notifier.canNotify(context) }
            Info("Erlaubt", if (allowed) "ja" else "nein")
            if (!allowed && Build.VERSION.SDK_INT >= 33) {
                OutlinedButton(
                    onClick = { notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) { Text("Benachrichtigungen erlauben") }
            }

            val distributors = remember(refresh) { Push.distributors(context) }
            val current = remember(refresh) { Push.currentDistributor(context) }
            val status = remember(refresh) { Push.status(context) }
            Info(
                "Push (UnifiedPush)",
                when {
                    distributors.isEmpty() -> "keine Push-App installiert"
                    status == Push.STATUS_ACTIVE && current != null -> "aktiv über ${Push.label(context, current)}"
                    status == Push.STATUS_FAILED -> "Einrichtung fehlgeschlagen"
                    else -> "aus"
                },
            )
            val lastWakeUp = remember(refresh) { Push.lastWakeUp(context) }
            val (lastSync, lastSyncOutcome) = remember(refresh) { Push.lastBackgroundSync(context) }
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
                    onClick = { context.findActivity()?.let { Push.setUp(it) { refresh++ } } },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                ) { Text(if (status == Push.STATUS_ACTIVE) "Push neu verbinden" else "Push einrichten") }
            }
            if (status == Push.STATUS_ACTIVE) {
                TextButton(
                    onClick = {
                        Push.disable(context)
                        messenger.pushEndpointChanged()
                        refresh++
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

            SectionTitle("Sicherheit")
            Text(
                "Dein Schlüssel-Fingerabdruck",
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Text(
                account?.identity?.fingerprint?.take(16)
                    ?.joinToString("") { Integer.toHexString((it.toInt() and 0xff) or 0x100).substring(1) }
                    ?.chunked(4)?.joinToString(" ") ?: "–",
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            Text(
                "Die Sicherheitsnummer für einen Freund findest du im Chat über das ⓘ-Symbol.",
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )

            SectionTitle("App")
            Info("Version", BuildConfigInfo.versionName)

            SectionTitle("Gefahrenzone")
            error?.let { Text(it, color = Color(0xFFFF6B6B), modifier = Modifier.padding(horizontal = 16.dp)) }
            TextButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text("Konto löschen", color = Color(0xFFFF6B6B))
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Konto wirklich löschen?") },
            text = { Text("Dein Konto wird auf dem Server gelöscht, ebenso alle Chats und Schlüssel auf diesem Handy. Das lässt sich nicht rückgängig machen.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch {
                        messenger.deleteAccount()
                            .onSuccess {
                                Push.disable(context)
                                onAccountDeleted()
                            }
                            .onFailure { error = "Löschen fehlgeschlagen: ${it.message}" }
                    }
                }) { Text("Löschen", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun Info(label: String, value: String) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
        Text(value, color = Color.White, fontSize = 15.sp)
    }
}
