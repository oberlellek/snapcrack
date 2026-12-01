package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.BuildConfigInfo
import io.github.oberlellek.snapcrack.messaging.MatrixRest
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Push
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrix.rustcomponents.sdk.VerificationState

@Composable
fun SettingsScreen(messenger: Messenger, onBack: () -> Unit, onAccountDeleted: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val account by messenger.account.collectAsStateWithLifecycle()
    val security by messenger.security.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    var devices by remember { mutableStateOf<List<MatrixRest.Device>?>(null) }
    var shownKey by remember { mutableStateOf<String?>(null) }
    var keyInput by remember { mutableStateOf<Boolean>(false) }
    var removeDevice by remember { mutableStateOf<MatrixRest.Device?>(null) }
    var confirmLogout by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmNewKey by remember { mutableStateOf(false) }
    var resetIdentity by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    LaunchedEffect(refresh, account) {
        if (account != null) devices = messenger.devices().getOrNull()
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        ScreenHeader("Einstellungen", onBack = onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            SectionTitle("Konto")
            Info("Benutzername", account?.username ?: "–")
            Info("Matrix-ID", account?.userId ?: "–")
            Info("Server", account?.serverUrl ?: "–")

            NotificationSettings(refresh = refresh, onPushChanged = { messenger.pushEndpointChanged() })

            SectionTitle("Dieses Gerät")
            Info(
                "Status",
                when (security.device) {
                    VerificationState.VERIFIED -> "bestätigt ✓"
                    VerificationState.UNVERIFIED -> "nicht bestätigt"
                    VerificationState.UNKNOWN -> "wird geprüft …"
                },
            )
            if (security.identityMissing) {
                Text(
                    "Deinem Konto fehlt die Schlüssel-Identität, die Geräte und Freunde bestätigt. Richte sie ein, " +
                        "sonst funktioniert der Emoji-Vergleich nicht.",
                    color = Color(0xFFFFB74D),
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                OutlinedButton(onClick = { resetIdentity = true }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text("Identität einrichten")
                }
            } else if (security.device == VerificationState.UNVERIFIED) {
                OutlinedButton(onClick = { messenger.verifyThisDevice() }, modifier = Modifier.padding(horizontal = 16.dp)) {
                    Text("Mit anderem Gerät bestätigen")
                }
                TextButton(onClick = { keyInput = true }, modifier = Modifier.padding(horizontal = 8.dp)) { Text("Mit Wiederherstellungsschlüssel") }
                TextButton(onClick = { resetIdentity = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text("Kein Gerät und kein Schlüssel mehr? Identität zurücksetzen", color = Color(0xFFFFB74D))
                }
            }

            SectionTitle("Wiederherstellung")
            Info(
                "Wiederherstellungsschlüssel",
                when (security.recovery) {
                    RecoveryState.ENABLED -> "eingerichtet ✓"
                    RecoveryState.DISABLED -> "nicht eingerichtet"
                    RecoveryState.INCOMPLETE -> "auf diesem Gerät nicht eingegeben"
                    RecoveryState.UNKNOWN -> "wird geprüft …"
                },
            )
            Text(
                "Damit bestätigst du ein neues Gerät, wenn keins deiner anderen Geräte zur Hand ist.",
                color = Color.White.copy(alpha = 0.6f),
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            when (security.recovery) {
                RecoveryState.DISABLED -> OutlinedButton(
                    onClick = { scope.launch { messenger.enableRecovery().onSuccess { shownKey = it }.onFailure { error = messenger.describe(it) } } },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                ) { Text("Einrichten") }
                RecoveryState.INCOMPLETE -> OutlinedButton(onClick = { keyInput = true }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text("Schlüssel eingeben")
                }
                RecoveryState.ENABLED -> TextButton(onClick = { confirmNewKey = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Text("Neuen Schlüssel erzeugen")
                }
                RecoveryState.UNKNOWN -> Unit
            }

            SectionTitle("Geräte mit diesem Konto")
            val list = devices
            if (list == null) {
                EmptyHint("Wird geladen …")
            } else {
                list.forEach { device ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name, color = Color.White, fontSize = 15.sp)
                            Text(
                                (if (device.id == account?.deviceId) "dieses Gerät" else if (device.lastSeen > 0) "zuletzt ${timeAgo(device.lastSeen)}" else "") +
                                    " · ${device.id}",
                                color = Color.White.copy(alpha = 0.6f),
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        if (device.id != account?.deviceId) {
                            TextButton(onClick = { removeDevice = device }) { Text("Abmelden", color = Color(0xFFFF6B6B)) }
                        }
                    }
                }
            }

            SectionTitle("App")
            Info("Version", BuildConfigInfo.versionName)

            DiagnosticsSection()

            SectionTitle("Gefahrenzone")
            error?.let { Text(it, color = Color(0xFFFF6B6B), modifier = Modifier.padding(horizontal = 16.dp)) }
            TextButton(onClick = { confirmLogout = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text("Auf diesem Gerät abmelden", color = Color(0xFFFF6B6B))
            }
            TextButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(horizontal = 8.dp)) {
                Text("Konto löschen", color = Color(0xFFFF6B6B))
            }
        }
    }

    shownKey?.let { key -> RecoveryKeyDialog(key, onDismiss = { shownKey = null }) }

    if (keyInput) {
        var key by remember { mutableStateOf("") }
        var keyError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { keyInput = false },
            title = { Text("Wiederherstellungsschlüssel") },
            text = {
                Column {
                    OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("Schlüssel") })
                    keyError?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp) }
                }
            },
            confirmButton = {
                TextButton(enabled = key.isNotBlank(), onClick = {
                    scope.launch {
                        messenger.recover(key).onSuccess { keyInput = false }.onFailure { keyError = "Schlüssel passt nicht: ${messenger.describe(it)}" }
                    }
                }) { Text("Bestätigen") }
            },
            dismissButton = { TextButton(onClick = { keyInput = false }) { Text("Abbrechen") } },
        )
    }

    if (confirmNewKey) {
        AlertDialog(
            onDismissRequest = { confirmNewKey = false },
            title = { Text("Neuen Schlüssel erzeugen?") },
            text = { Text("Der alte Wiederherstellungsschlüssel funktioniert danach nicht mehr.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmNewKey = false
                    scope.launch { messenger.resetRecoveryKey().onSuccess { shownKey = it }.onFailure { error = messenger.describe(it) } }
                }) { Text("Erzeugen") }
            },
            dismissButton = { TextButton(onClick = { confirmNewKey = false }) { Text("Abbrechen") } },
        )
    }

    if (resetIdentity) {
        PasswordDialog(
            title = if (security.identityMissing) "Identität einrichten" else "Identität zurücksetzen?",
            text = if (security.identityMissing) {
                "Bitte gib dein Passwort ein. Danach bekommst du einen neuen Wiederherstellungsschlüssel."
            } else {
                "Nur, wenn du kein bestätigtes Gerät und keinen Wiederherstellungsschlüssel mehr hast. Deine anderen " +
                    "Geräte musst du danach neu bestätigen, und deine Freunde sehen, dass sich deine Identität geändert " +
                    "hat (sie sollten Emojis neu vergleichen). Ältere verschlüsselte Nachrichten sind auf diesem Gerät " +
                    "eventuell nicht mehr lesbar."
            },
            action = if (security.identityMissing) "Einrichten" else "Zurücksetzen",
            onDismiss = { resetIdentity = false },
        ) { password ->
            messenger.resetIdentity(password).fold(
                onSuccess = {
                    resetIdentity = false
                    // A new identity needs a new recovery key.
                    messenger.enableRecovery().onSuccess { shownKey = it }.onFailure { error = messenger.describe(it) }
                    null
                },
                onFailure = { messenger.describe(it) },
            )
        }
    }

    removeDevice?.let { device ->
        PasswordDialog(
            title = "„${device.name}“ abmelden?",
            text = "Das Gerät verliert den Zugang zu deinem Konto. Bitte gib dein Passwort ein.",
            action = "Abmelden",
            onDismiss = { removeDevice = null },
        ) { password ->
            messenger.removeDevice(device.id, password).onSuccess {
                removeDevice = null
                refresh++
            }.exceptionOrNull()?.let { messenger.describe(it) }
        }
    }

    if (confirmLogout) {
        // Needed for the warning below; the list may not have loaded when the screen opened.
        LaunchedEffect(Unit) {
            if (devices == null && account != null) devices = messenger.devices().getOrNull()
        }
        val onlyDevice = devices?.size == 1
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("Auf diesem Gerät abmelden?") },
            text = {
                Text(
                    "Chats und Snaps auf diesem Gerät werden gelöscht. Deine anderen Geräte bleiben angemeldet." +
                        if (onlyDevice) {
                            "\n\nAchtung: Das ist dein einziges angemeldetes Gerät. Nachrichten und Snaps, die ankommen, " +
                                "solange du nirgends angemeldet bist, kannst du später nicht lesen – auch nicht mit dem " +
                                "Wiederherstellungsschlüssel. Für sie bekommt kein Gerät von dir einen Schlüssel."
                        } else {
                            ""
                        } +
                        if (onlyDevice && security.recovery != RecoveryState.ENABLED) {
                            "\n\nEs gibt außerdem keinen Wiederherstellungsschlüssel: Nach dem Abmelden kann ein neues " +
                                "Gerät nicht bestätigt werden."
                        } else {
                            ""
                        },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    scope.launch {
                        messenger.logout().onSuccess {
                            Push.disable(context)
                            onAccountDeleted()
                        }.onFailure { error = "Abmelden fehlgeschlagen: ${messenger.describe(it)}" }
                    }
                }) { Text("Abmelden", color = Color(0xFFFF6B6B)) }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("Abbrechen") } },
        )
    }

    if (confirmDelete) {
        PasswordDialog(
            title = "Konto wirklich löschen?",
            text = "Dein Konto wird auf dem Server gelöscht und auf allen Geräten abgemeldet, ebenso alle Chats " +
                "auf diesem Gerät. Das lässt sich nicht rückgängig machen.",
            action = "Löschen",
            onDismiss = { confirmDelete = false },
        ) { password ->
            messenger.deleteAccount(password).onSuccess {
                confirmDelete = false
                Push.disable(context)
                onAccountDeleted()
            }.exceptionOrNull()?.let { messenger.describe(it) }
        }
    }
}

@Composable
private fun RecoveryKeyDialog(key: String, onDismiss: () -> Unit) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Dein Wiederherstellungsschlüssel") },
        text = {
            Column {
                Text("Schreib ihn auf oder speichere ihn im Passwort-Manager. Er wird nur jetzt angezeigt.")
                VSpace(12.dp)
                SelectionContainer { Text(key, fontFamily = FontFamily.Monospace, fontSize = 16.sp, lineHeight = 24.sp) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Gespeichert") } },
        dismissButton = { TextButton(onClick = { clipboard.setText(AnnotatedString(key)) }) { Text("Kopieren") } },
    )
}

/** Asks for the password; [onConfirm] returns an error message or null on success. */
@Composable
private fun PasswordDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: suspend (String) -> String?) {
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(text)
                VSpace(12.dp)
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Passwort") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                error?.let { Text(it, color = Color(0xFFFF6B6B), fontSize = 13.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = password.isNotEmpty() && !busy, onClick = {
                busy = true
                scope.launch {
                    error = onConfirm(password)
                    busy = false
                }
            }) { Text(action, color = Color(0xFFFF6B6B)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Abbrechen") } },
    )
}
