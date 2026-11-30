package io.github.oberlellek.snapcrack.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Push
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.VerificationState

private enum class Step { Account, RecoveryKey, ConfirmDevice }

/**
 * Matrix version: log in (also on a second device) or create an account with the registration
 * token. A new account gets a recovery key; a further device is confirmed by comparing emojis
 * on a device that is already logged in, or with the recovery key.
 */
@Composable
fun OnboardingScreen(messenger: Messenger, onBack: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by rememberSaveable { mutableStateOf(Step.Account) }
    var recoveryKey by rememberSaveable { mutableStateOf<String?>(null) }
    val account by messenger.account.collectAsStateWithLifecycle()
    val restoring by messenger.restoring.collectAsStateWithLifecycle()
    val restoreError by messenger.restoreError.collectAsStateWithLifecycle()
    // Came here because the stored login was still loading (or failed): continue once it is there.
    val waitingForRestore = remember { messenger.restoring.value || messenger.restoreError.value != null }
    LaunchedEffect(account) { if (waitingForRestore && account != null) onDone() }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        context.findActivity()?.let { Push.setUp(it) }
        onDone()
    }
    fun finish() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.findActivity()?.let { Push.setUp(it) }
            onDone()
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        ScreenHeader(
            when (step) {
                Step.Account -> "Snapcrack Matrix"
                Step.RecoveryKey -> "Wiederherstellungsschlüssel"
                Step.ConfirmDevice -> "Neues Gerät bestätigen"
            },
            onBack = onBack,
        )
        NetworkAccessBanner()
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        ) {
            when (step) {
                Step.Account -> if (restoring) {
                    VSpace(24.dp)
                    Row {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        HSpace(12.dp)
                        Text("Deine Anmeldung wird geladen …", color = Color.White)
                    }
                    Text(
                        "Nach einem Absturz kann das einen Moment dauern.",
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else {
                    restoreError?.let { error ->
                        VSpace(8.dp)
                        Text("Deine Anmeldung konnte nicht geladen werden: $error", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
                        OutlinedButton(onClick = { messenger.retryRestore() }, modifier = Modifier.padding(vertical = 6.dp)) { Text("Erneut versuchen") }
                        Text(
                            "Oder melde dich neu an (das wird ein neues Gerät, das du bestätigen musst).",
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 13.sp,
                        )
                        VSpace(12.dp)
                    }
                    AccountStep(messenger) { created ->
                    if (created) {
                        step = Step.RecoveryKey
                        scope.launch { recoveryKey = messenger.enableRecovery().getOrNull() }
                    } else if (messenger.security.value.device == VerificationState.UNVERIFIED) {
                        step = Step.ConfirmDevice
                    } else {
                        finish()
                    }
                    }
                    DiagnosticsSection()
                }
                Step.RecoveryKey -> RecoveryKeyStep(recoveryKey, onRetry = {
                    scope.launch { recoveryKey = messenger.enableRecovery().getOrNull() }
                }, onDone = ::finish)
                Step.ConfirmDevice -> ConfirmDeviceStep(messenger, onDone = ::finish)
            }
            VSpace(24.dp)
        }
    }
}

@Composable
private fun AccountStep(messenger: Messenger, onSuccess: (created: Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var register by rememberSaveable { mutableStateOf(false) }
    var server by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var token by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val usernameOk = Regex("^[a-z0-9_.]{3,24}$").matches(username.trim().lowercase())
    val canSubmit = server.isNotBlank() && usernameOk && password.length >= (if (register) 8 else 1) &&
        (!register || token.isNotBlank()) && !busy

    Text(
        "Testversion auf Matrix: ein Konto mit Passwort, das du auf mehreren Geräten nutzen kannst. Snaps und " +
            "Nachrichten sind Ende-zu-Ende-verschlüsselt; neue Geräte bestätigst du durch einen Emoji-Vergleich.",
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 14.sp,
    )
    VSpace(16.dp)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(selected = !register, onClick = { register = false }, shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text("Anmelden") }
        SegmentedButton(selected = register, onClick = { register = true }, shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text("Konto erstellen") }
    }
    VSpace(16.dp)
    OutlinedTextField(
        value = server,
        onValueChange = { server = it.trim() },
        label = { Text("Matrix-Server") },
        placeholder = { Text("matrix.example.org") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    VSpace(12.dp)
    OutlinedTextField(
        value = username,
        onValueChange = { username = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' || c == '.' }.take(24) },
        label = { Text("Benutzername") },
        supportingText = { if (register) Text("3–24 Zeichen: a–z, 0–9, _ und .") },
        isError = username.isNotEmpty() && !usernameOk,
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    VSpace(4.dp)
    OutlinedTextField(
        value = password,
        onValueChange = { password = it },
        label = { Text("Passwort") },
        supportingText = { if (register) Text("Mindestens 8 Zeichen. Damit meldest du weitere Geräte an.") },
        visualTransformation = PasswordVisualTransformation(),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = if (register) ImeAction.Next else ImeAction.Done),
        modifier = Modifier.fillMaxWidth(),
    )
    if (register) {
        VSpace(4.dp)
        OutlinedTextField(
            value = token,
            onValueChange = { token = it.trim() },
            label = { Text("Registrierungs-Token") },
            supportingText = { Text("Bekommst du vom Betreiber des Servers") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    error?.let {
        VSpace(12.dp)
        Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
    }
    VSpace(20.dp)
    Button(
        enabled = canSubmit,
        onClick = {
            busy = true
            error = null
            scope.launch {
                val result = if (register) messenger.register(server, username, password, token) else messenger.login(server, username, password)
                busy = false
                result.onSuccess { onSuccess(register) }.onFailure { error = messenger.describe(it) }
            }
        },
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
        } else {
            Text(if (register) "Konto erstellen" else "Anmelden")
        }
    }
    VSpace(24.dp)
    Text(
        "Für Benachrichtigungen wird eine UnifiedPush-App wie ntfy benötigt.",
        color = Color.White.copy(alpha = 0.5f),
        fontSize = 12.sp,
    )
}

@Composable
private fun RecoveryKeyStep(key: String?, onRetry: () -> Unit, onDone: () -> Unit) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var confirmed by remember { mutableStateOf(false) }
    Text(
        "Mit diesem Schlüssel bestätigst du ein neues Gerät, wenn gerade keins deiner anderen Geräte zur Hand ist " +
            "(z. B. nach Verlust des Handys). Schreib ihn auf oder speichere ihn in deinem Passwort-Manager. " +
            "Er wird nur jetzt angezeigt.",
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 14.sp,
    )
    VSpace(20.dp)
    if (key == null) {
        Row {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            HSpace(12.dp)
            Text("Wird erstellt …", color = Color.White)
        }
        VSpace(12.dp)
        TextButton(onClick = onRetry) { Text("Nochmal versuchen") }
        TextButton(onClick = onDone) { Text("Später in den Einstellungen") }
        return
    }
    SelectionContainer {
        Text(key, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 18.sp, lineHeight = 28.sp)
    }
    VSpace(12.dp)
    OutlinedButton(onClick = { clipboard.setText(AnnotatedString(key)); confirmed = true }) { Text("Kopieren") }
    VSpace(20.dp)
    Button(onClick = onDone, modifier = Modifier.fillMaxWidth().height(52.dp)) {
        Text(if (confirmed) "Gespeichert, weiter" else "Ich habe ihn aufgeschrieben")
    }
}

@Composable
private fun ConfirmDeviceStep(messenger: Messenger, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    val security by messenger.security.collectAsStateWithLifecycle()
    var showKeyInput by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // Confirmed by the other device (emojis) or the key: continue on its own.
    LaunchedEffect(security.device) {
        if (security.device == VerificationState.VERIFIED) onDone()
    }

    Text(
        "Dein Konto ist schon auf einem anderen Gerät angemeldet. Bestätige dieses neue Gerät, damit es " +
            "verschlüsselte Snaps lesen kann und deine Freunde ihm vertrauen.",
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 14.sp,
    )
    VSpace(20.dp)
    Button(onClick = { messenger.verifyThisDevice() }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
        Text("Mit anderem Gerät bestätigen")
    }
    Text(
        "Auf dem anderen Gerät erscheint eine Anfrage; dann vergleicht ihr 7 Emojis.",
        color = Color.White.copy(alpha = 0.5f),
        fontSize = 12.sp,
        modifier = Modifier.padding(top = 6.dp),
    )
    VSpace(20.dp)
    if (!showKeyInput) {
        OutlinedButton(onClick = { showKeyInput = true }, modifier = Modifier.fillMaxWidth()) { Text("Mit Wiederherstellungsschlüssel") }
    } else {
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            label = { Text("Wiederherstellungsschlüssel") },
            modifier = Modifier.fillMaxWidth(),
        )
        VSpace(8.dp)
        OutlinedButton(
            enabled = key.isNotBlank() && !busy,
            onClick = {
                busy = true
                error = null
                scope.launch {
                    messenger.recover(key).onFailure { error = "Schlüssel passt nicht: ${messenger.describe(it)}" }
                    busy = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (busy) "Prüfe …" else "Bestätigen") }
    }
    error?.let {
        VSpace(8.dp)
        Text(it, color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
    }
    VSpace(20.dp)
    TextButton(onClick = onDone) { Text("Später") }
    Text(
        "Ein unbestätigtes Gerät kann Snaps von Freunden eventuell nicht entschlüsseln.",
        color = Color.White.copy(alpha = 0.5f),
        fontSize = 12.sp,
    )
}
