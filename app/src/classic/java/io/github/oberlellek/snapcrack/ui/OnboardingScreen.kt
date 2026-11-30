package io.github.oberlellek.snapcrack.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Push
import kotlinx.coroutines.launch

@Composable
fun OnboardingScreen(messenger: Messenger, onBack: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var server by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var invite by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        context.findActivity()?.let { Push.setUp(it) }
        onDone()
    }

    val usernameOk = Regex("^[a-z0-9_.]{3,24}$").matches(username.trim().lowercase())
    val canSubmit = server.isNotBlank() && usernameOk && invite.isNotBlank() && !busy

    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        ScreenHeader("Konto erstellen", onBack = onBack)
        NetworkAccessBanner()
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Text(
                "Snaps und Nachrichten sind Ende-zu-Ende-verschlüsselt. Deine Schlüssel werden auf diesem " +
                    "Handy erzeugt und verlassen es nie. Der Server sieht nur verschlüsselte Daten und löscht sie, " +
                    "sobald sie zugestellt sind.",
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 14.sp,
            )
            VSpace(20.dp)
            OutlinedTextField(
                value = server,
                onValueChange = { server = it.trim() },
                label = { Text("Server") },
                placeholder = { Text("snap.example.org") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            VSpace(12.dp)
            OutlinedTextField(
                value = username,
                onValueChange = { username = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' || c == '.' }.take(24) },
                label = { Text("Benutzername") },
                supportingText = { Text("3–24 Zeichen: a–z, 0–9, _ und .") },
                isError = username.isNotEmpty() && !usernameOk,
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth(),
            )
            VSpace(4.dp)
            OutlinedTextField(
                value = invite,
                onValueChange = { invite = it },
                label = { Text("Einladungscode") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                modifier = Modifier.fillMaxWidth(),
            )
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
                        val result = messenger.register(server, username, invite)
                        busy = false
                        result
                            .onSuccess {
                                if (android.os.Build.VERSION.SDK_INT >= 33) {
                                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    context.findActivity()?.let { Push.setUp(it) }
                                    onDone()
                                }
                            }
                            .onFailure { error = messenger.describe(it) }
                    }
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
                } else {
                    Text("Konto erstellen")
                }
            }
            VSpace(24.dp)
            Text(
                "Für Benachrichtigungen wird eine UnifiedPush-App wie ntfy benötigt. Ohne sie kommen neue Snaps " +
                    "beim Öffnen der App und etwa alle 30 Minuten im Hintergrund.",
                color = Color.White.copy(alpha = 0.5f),
                fontSize = 12.sp,
            )
            VSpace(24.dp)
        }
    }
}
