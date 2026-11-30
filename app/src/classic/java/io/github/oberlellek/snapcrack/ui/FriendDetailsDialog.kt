package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.crypto.Crypto
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.messaging.Messenger

/** Safety number, verification and removing a friend. */
@Composable
fun FriendDetailsDialog(messenger: Messenger, initial: Friend, onDismiss: () -> Unit) {
    val account by messenger.account.collectAsStateWithLifecycle()
    // Re-read from the database so the checkbox reflects changes immediately.
    val live by rememberQuery(messenger, initial.userId) { messenger.db.friend(initial.userId) }
    val friend = live ?: initial
    var confirmRemove by remember { mutableStateOf(false) }
    val number = account?.let {
        Crypto.safetyNumber(it.identity.fingerprint, Crypto.fingerprint(friend.boxKey, friend.signKey))
    } ?: "–"

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(friend.username) },
        text = {
            Column {
                Text("Sicherheitsnummer", fontWeight = FontWeight.SemiBold)
                VSpace(6.dp)
                Text(number, fontFamily = FontFamily.Monospace, fontSize = 18.sp, lineHeight = 26.sp)
                VSpace(10.dp)
                Text(
                    "Vergleicht diese Nummer persönlich oder per Anruf. Ist sie auf beiden Handys gleich, kann niemand " +
                        "mitlesen, auch nicht der Server.",
                    fontSize = 13.sp,
                )
                if (friend.keyChanged) {
                    VSpace(8.dp)
                    Text("Achtung: Die Nummer hat sich geändert (neues Handy oder App neu installiert?).", color = Color(0xFFFFB74D), fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = friend.verified, onCheckedChange = { messenger.setVerified(friend.userId, it) })
                    Text("Nummer verglichen und gleich")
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

