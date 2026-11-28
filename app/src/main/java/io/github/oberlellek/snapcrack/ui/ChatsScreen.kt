package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.coroutines.launch

private data class ChatRow(val friend: Friend, val last: Item?, val newSnaps: Int, val unread: Int)

private val SnapColor = Color(0xFFFF4D6D)
private val ChatColor = Color(0xFF4DA3FF)

@Composable
fun ChatsScreen(
    messenger: Messenger,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
    onOpenSnaps: (String) -> Unit,
    onOpenFriends: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val rows by rememberQuery(messenger) {
        messenger.db.friends().map { f ->
            ChatRow(f, messenger.db.lastItem(f.userId), messenger.db.newSnaps(f.userId).size, messenger.db.unreadCount(f.userId))
        }
    }
    val requests by messenger.requests.collectAsStateWithLifecycle()
    val problem by messenger.problem.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        messenger.syncNow()
        messenger.refreshFriendsNow()
    }

    fun act(block: suspend () -> Result<*>) {
        scope.launch {
            busy = true
            block()
            busy = false
        }
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        ScreenHeader("Chats", onBack = onBack) {
            IconButton(onClick = { messenger.syncNow() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "Aktualisieren", tint = Color.White)
            }
            IconButton(onClick = onOpenFriends) {
                Icon(Icons.Filled.PersonAdd, contentDescription = "Freunde verwalten", tint = Color.White)
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Filled.Settings, contentDescription = "Einstellungen", tint = Color.White)
            }
        }
        NetworkAccessBanner()
        problem?.let { Banner(it, actionLabel = "Nochmal", onAction = { messenger.syncNow() }, onDismiss = { messenger.clearProblem() }) }

        // New friend requests are answered right here, no need to go to "Freunde verwalten".
        val incoming = requests?.incoming.orEmpty()
        if (incoming.isNotEmpty()) {
            SectionTitle("Freundschaftsanfragen")
            incoming.forEach { request ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(request.user.username, request.user.userId, 40.dp)
                    HSpace(12.dp)
                    Text(request.user.username, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    IconButton(enabled = !busy, onClick = { act { messenger.acceptRequest(request.id) } }) {
                        Icon(Icons.Filled.Check, contentDescription = "Annehmen", tint = Color(0xFF3CC7A4))
                    }
                    IconButton(enabled = !busy, onClick = { act { messenger.deleteRequest(request.id) } }) {
                        Icon(Icons.Filled.Close, contentDescription = "Ablehnen", tint = Color(0xFFFF6B6B))
                    }
                }
            }
            SectionTitle("Chats")
        }

        val list = rows
        when {
            list == null -> Unit
            list.isEmpty() && incoming.isEmpty() -> Column(Modifier.padding(24.dp)) {
                Text("Noch keine Freunde", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                VSpace(8.dp)
                Text(
                    "Füge Freunde über ihren Benutzernamen hinzu. Sobald sie zustimmen, könnt ihr euch Snaps schicken.",
                    color = Color.White.copy(alpha = 0.7f),
                )
                VSpace(16.dp)
                Button(onClick = onOpenFriends) { Text("Freunde hinzufügen") }
            }
            else -> LazyColumn(Modifier.fillMaxSize()) {
                items(list, key = { it.friend.userId }) { row ->
                    ChatRowView(
                        row,
                        onClick = { if (row.newSnaps > 0) onOpenSnaps(row.friend.userId) else onOpenChat(row.friend.userId) },
                        onChat = { onOpenChat(row.friend.userId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatRowView(row: ChatRow, onClick: () -> Unit, onChat: () -> Unit) {
    val (status, color) = describe(row)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(row.friend.username, row.friend.userId)
        HSpace(12.dp)
        Column(Modifier.weight(1f)) {
            Text(row.friend.username, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (row.newSnaps > 0 || row.unread > 0) {
                    Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(color))
                    HSpace(6.dp)
                }
                Text(
                    status + (row.last?.let { " · " + timeAgo(it.createdAt) } ?: ""),
                    color = if (row.newSnaps > 0 || row.unread > 0) color else Color.White.copy(alpha = 0.6f),
                    fontSize = 13.sp,
                    fontWeight = if (row.newSnaps > 0 || row.unread > 0) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onChat) {
            Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Chat öffnen", tint = Color.White.copy(alpha = 0.7f))
        }
    }
}

private fun describe(row: ChatRow): Pair<String, Color> {
    if (row.newSnaps > 0) return (if (row.newSnaps == 1) "Neuer Snap" else "${row.newSnaps} neue Snaps") to SnapColor
    if (row.unread > 0) return (if (row.unread == 1) "Neue Nachricht" else "${row.unread} neue Nachrichten") to ChatColor
    val last = row.last ?: return "Tippe, um zu chatten" to Color.White
    return when (last.kind) {
        Item.KIND_SNAP -> if (last.outgoing) {
            when {
                ReceiptPayload.SCREENSHOT in last.flags -> "Screenshot gemacht!"
                ReceiptPayload.REPLAYED in last.flags -> "Nochmal angesehen"
                ReceiptPayload.SAVED in last.flags -> "Gespeichert"
                last.status == Item.STATUS_SENDING -> "Wird gesendet …"
                last.status == Item.STATUS_FAILED -> "Nicht gesendet"
                last.status == Item.STATUS_OPENED -> "Geöffnet"
                else -> "Gesendet"
            }
        } else if (last.status == Item.STATUS_REPLAYABLE) {
            "Angesehen · im Chat einmal wiederholbar"
        } else {
            "Snap angesehen"
        }
        Item.KIND_TEXT -> (if (last.outgoing) "Du: " else "") + last.text.orEmpty()
        else -> last.text.orEmpty()
    } to Color.White
}
