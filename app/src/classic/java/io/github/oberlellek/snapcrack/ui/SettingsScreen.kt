package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.BuildConfigInfo
import io.github.oberlellek.snapcrack.messaging.Messenger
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

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        ScreenHeader("Einstellungen", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            SectionTitle("Konto")
            Info("Benutzername", account?.username ?: "–")
            Info("Server", account?.serverUrl ?: "–")

            NotificationSettings(refresh = refresh, onPushChanged = { messenger.pushEndpointChanged() })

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

            DiagnosticsSection()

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
