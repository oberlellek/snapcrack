package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.messaging.Emoji
import io.github.oberlellek.snapcrack.messaging.MatrixAccount
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.Verification

/** The emoji comparison, wherever the user is in the app (it can be started from another device). */
@Composable
fun FlavorOverlay(messenger: Messenger) {
    val state by messenger.verification.collectAsStateWithLifecycle()
    val verification = state ?: return
    val keepOpen = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)

    when (verification) {
        is Verification.Incoming -> AlertDialog(
            onDismissRequest = {},
            properties = keepOpen,
            title = { Text(if (verification.ownDevice) "Neues Gerät bestätigen?" else "${MatrixAccount.localpart(verification.userId)} möchte euch verifizieren") },
            text = {
                Text(
                    if (verification.ownDevice) {
                        "„${verification.deviceName}“ möchte sich mit deinem Konto verbinden. Nimm nur an, wenn du das " +
                            "gerade selbst bist. Danach vergleicht ihr Emojis auf beiden Geräten."
                    } else {
                        "Ihr vergleicht gleich Emojis auf beiden Handys. Stimmen sie überein, kann sich niemand " +
                            "unbemerkt dazwischenschalten."
                    },
                )
            },
            confirmButton = { TextButton(onClick = { messenger.acceptVerification() }) { Text("Annehmen") } },
            dismissButton = { TextButton(onClick = { messenger.declineVerification() }) { Text("Ablehnen") } },
        )

        is Verification.Waiting -> AlertDialog(
            onDismissRequest = {},
            properties = keepOpen,
            title = { Text(if (verification.ownDevice) "Bestätigung angefragt" else "Verifizierung angefragt") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    HSpace(16.dp)
                    Text(
                        if (verification.ownDevice) {
                            "Öffne Snapcrack Matrix auf einem Gerät, auf dem du schon angemeldet bist, und nimm die Anfrage dort an."
                        } else {
                            "Dein Freund muss die Anfrage in Snapcrack Matrix annehmen."
                        },
                    )
                }
            },
            confirmButton = { TextButton(onClick = { messenger.cancelVerification() }) { Text("Abbrechen") } },
        )

        Verification.Starting, Verification.Confirmed -> AlertDialog(
            onDismissRequest = {},
            properties = keepOpen,
            title = { Text(if (verification == Verification.Confirmed) "Warte auf das andere Gerät" else "Verbinde …") },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    HSpace(16.dp)
                    Text(if (verification == Verification.Confirmed) "Bestätige dort ebenfalls, dass die Emojis gleich sind." else "Die Emojis werden berechnet.")
                }
            },
            confirmButton = { TextButton(onClick = { messenger.cancelVerification() }) { Text("Abbrechen") } },
        )

        is Verification.Compare -> AlertDialog(
            onDismissRequest = {},
            properties = keepOpen,
            title = { Text("Emojis vergleichen") },
            text = {
                Column {
                    Text("Siehst du auf beiden Geräten dieselben Emojis in derselben Reihenfolge?")
                    VSpace(16.dp)
                    EmojiGrid(verification.emojis)
                }
            },
            confirmButton = { TextButton(onClick = { messenger.confirmEmojis() }) { Text("Stimmen überein") } },
            dismissButton = { TextButton(onClick = { messenger.emojisDiffer() }) { Text("Sind verschieden", color = Color(0xFFFF6B6B)) } },
        )

        Verification.Done -> AlertDialog(
            onDismissRequest = { messenger.dismissVerification() },
            title = { Text("Bestätigt ✓") },
            text = { Text("Die Verbindung ist geprüft. Deine Freunde vertrauen jetzt auch diesem Gerät.") },
            confirmButton = { TextButton(onClick = { messenger.dismissVerification() }) { Text("Fertig") } },
        )

        is Verification.Failed -> AlertDialog(
            onDismissRequest = { messenger.dismissVerification() },
            title = { Text("Nicht bestätigt") },
            text = { Text(verification.message) },
            confirmButton = { TextButton(onClick = { messenger.dismissVerification() }) { Text("OK") } },
        )
    }
}

@Composable
private fun EmojiGrid(emojis: List<Emoji>) {
    // 7 emojis: 4 in the first row, 3 in the second.
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        emojis.chunked(4).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { emoji ->
                    Column(Modifier.width(64.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(emoji.symbol, fontSize = 34.sp)
                        Text(emoji.name, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            }
        }
    }
}
