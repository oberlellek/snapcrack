package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.messaging.Messenger

/** Matrix ID, verification by emoji comparison, and removing a friend. */
@Composable
fun FriendDetailsDialog(messenger: Messenger, initial: Friend, onDismiss: () -> Unit) {
    val live by rememberQuery(messenger, initial.userId) { messenger.db.friend(initial.userId) }
    val friend = live ?: initial
    var confirmRemove by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(friend.username) },
        text = {
            Column {
                Text(friend.userId, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                VSpace(12.dp)
                when {
                    friend.keyChanged -> Text(
                        "Achtung: Die Identität von ${friend.username} hat sich geändert, seit ihr euch verifiziert habt " +
                            "(Konto zurückgesetzt?). Vergleicht die Emojis neu.",
                        color = Color(0xFFFFB74D),
                        fontSize = 13.sp,
                    )
                    friend.verified -> Text("Verifiziert ✓ Ihr habt Emojis verglichen; neue Geräte von ${friend.username} sind nur vertrauenswürdig, wenn ${friend.username} sie selbst bestätigt.", fontSize = 13.sp)
                    else -> Text(
                        "Noch nicht verifiziert. Vergleicht einmal Emojis (beide Handys mit Snapcrack Matrix offen), " +
                            "dann merkt die App, falls sich jemand dazwischenschaltet.",
                        fontSize = 13.sp,
                    )
                }
                if (!friend.verified || friend.keyChanged) {
                    TextButton(onClick = {
                        messenger.verifyFriend(friend.userId)
                        onDismiss()
                    }) { Text("Emojis vergleichen") }
                }
                if (friend.active) {
                    TextButton(onClick = { confirmRemove = true }) { Text("Freund entfernen", color = Color(0xFFFF6B6B)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Fertig") } },
    )

    if (confirmRemove) {
        RemoveFriendDialog(messenger, friend, onDone = {
            confirmRemove = false
            onDismiss()
        })
    }
}
