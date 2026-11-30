package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.net.FriendRequestJson
import kotlinx.coroutines.launch

@Composable
fun FriendsScreen(messenger: Messenger, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val account by messenger.account.collectAsStateWithLifecycle()
    val requests by messenger.requests.collectAsStateWithLifecycle()
    val friends by rememberQuery(messenger) { messenger.db.friends() }
    var username by rememberSaveable { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Friend?>(null) }
    var removing by remember { mutableStateOf<Friend?>(null) }

    LaunchedEffect(Unit) { messenger.refreshFriendsNow() }

    fun act(block: suspend () -> Result<*>) {
        scope.launch {
            busy = true
            val result = block()
            busy = false
            result.exceptionOrNull()?.let { message = messenger.describe(it) }
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        ScreenHeader("Freunde verwalten", onBack = onBack)
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Text(
                    "Du bist ${account?.username ?: "–"}",
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                SectionTitle("Freund hinzufügen")
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it.lowercase().filter { c -> c.isLetterOrDigit() || c == '_' || c == '.' }.take(24) },
                        placeholder = { Text("Benutzername") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        modifier = Modifier.weight(1f),
                    )
                    HSpace(8.dp)
                    Button(
                        enabled = username.length >= 3 && !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                messenger.requestFriend(username)
                                    .onSuccess { message = it; username = "" }
                                    .onFailure { message = messenger.describe(it) }
                                busy = false
                            }
                        },
                    ) { Text("Anfragen") }
                }
                message?.let {
                    Text(it, color = Color(0xFFFFD58A), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }

            val incoming = requests?.incoming.orEmpty()
            if (incoming.isNotEmpty()) {
                item { SectionTitle("Anfragen an dich") }
                items(incoming, key = { "in" + it.id }) { request ->
                    RequestRow(request) {
                        IconButton(enabled = !busy, onClick = { act { messenger.acceptRequest(request.id) } }) {
                            Icon(Icons.Filled.Check, contentDescription = "Annehmen", tint = Color(0xFF3CC7A4))
                        }
                        IconButton(enabled = !busy, onClick = { act { messenger.deleteRequest(request.id) } }) {
                            Icon(Icons.Filled.Close, contentDescription = "Ablehnen", tint = Color(0xFFFF6B6B))
                        }
                    }
                }
            }

            val outgoing = requests?.outgoing.orEmpty()
            if (outgoing.isNotEmpty()) {
                item { SectionTitle("Gesendete Anfragen") }
                items(outgoing, key = { "out" + it.id }) { request ->
                    RequestRow(request) {
                        TextButton(enabled = !busy, onClick = { act { messenger.deleteRequest(request.id) } }) { Text("Zurückziehen") }
                    }
                }
            }

            item { SectionTitle("Freunde") }
            val list = friends.orEmpty()
            if (list.isEmpty()) item { EmptyHint("Noch niemand. Frag deine Freunde nach ihrem Benutzernamen.") }
            items(list, key = { it.userId }) { friend ->
                Row(
                    Modifier.fillMaxWidth().clickable { details = friend }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(friend.username, friend.userId, 40.dp)
                    HSpace(12.dp)
                    Text(friend.username, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    // Shield: safety number. Green = compared, orange = changed, white = not yet compared.
                    IconButton(onClick = { details = friend }) {
                        when {
                            friend.keyChanged -> Icon(Icons.Filled.Warning, contentDescription = "Sicherheitsnummer geändert", tint = Color(0xFFFFB74D))
                            friend.verified -> Icon(Icons.Filled.VerifiedUser, contentDescription = "Sicherheitsnummer verglichen", tint = Color(0xFF3CC7A4))
                            else -> Icon(Icons.Outlined.Shield, contentDescription = "Sicherheitsnummer vergleichen", tint = Color.White)
                        }
                    }
                    IconButton(onClick = { removing = friend }) {
                        Icon(Icons.Filled.PersonRemove, contentDescription = "Freund entfernen", tint = Color(0xFFFF6B6B))
                    }
                }
            }
            item { VSpace(32.dp) }
        }
    }

    details?.let { friend ->
        FriendDetailsDialog(messenger, friend, onDismiss = { details = null })
    }
    removing?.let { friend ->
        RemoveFriendDialog(messenger, friend, onDone = { removing = null })
    }
}

@Composable
private fun RequestRow(request: FriendRequestJson, actions: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(request.user.username, request.user.userId, 40.dp)
        HSpace(12.dp)
        Text(request.user.username, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
        actions()
    }
}

/** Asks before ending a friendship; that deletes the whole chat on both sides. */
@Composable
fun RemoveFriendDialog(messenger: Messenger, friend: Friend, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("${friend.username} entfernen?") },
        text = {
            Text(
                "Euer kompletter Chat wird gelöscht: alle Nachrichten und noch nicht angesehenen Snaps, auf diesem " +
                    "Handy und auch bei ${friend.username}. Das lässt sich nicht rückgängig machen. Wenn ihr euch " +
                    "wieder befreundet, beginnt der Chat von vorn.",
            )
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch { messenger.removeFriend(friend.userId) }
                onDone()
            }) { Text("Entfernen und Chat löschen", color = Color(0xFFFF6B6B)) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("Abbrechen") } },
    )
}
