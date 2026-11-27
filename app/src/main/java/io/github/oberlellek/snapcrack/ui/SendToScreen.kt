package io.github.oberlellek.snapcrack.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.oberlellek.snapcrack.messaging.Messenger

@Composable
fun SendToScreen(messenger: Messenger, onBack: () -> Unit, onOpenFriends: () -> Unit, onSend: (List<String>) -> Unit) {
    val friends by rememberQuery(messenger) { messenger.db.friends() }
    var selected by rememberSaveable { mutableStateOf(emptyList<String>()) }

    fun toggle(id: String) {
        selected = if (id in selected) selected - id else selected + id
    }

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        ScreenHeader("Senden an …", onBack = onBack)
        val list = friends
        if (list != null && list.isEmpty()) {
            Column(Modifier.padding(24.dp)) {
                Text("Du hast noch keine Freunde hinzugefügt.", color = Color.White)
                VSpace(12.dp)
                Button(onClick = onOpenFriends) { Text("Freunde hinzufügen") }
            }
        }
        LazyColumn(Modifier.weight(1f)) {
            items(list.orEmpty(), key = { it.userId }) { friend ->
                val checked = friend.userId in selected
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { toggle(friend.userId) }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(friend.username, friend.userId, 40.dp)
                    HSpace(12.dp)
                    Column(Modifier.weight(1f)) {
                        Text(friend.username, color = Color.White, fontSize = 16.sp)
                        if (friend.keyChanged) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Filled.Warning, contentDescription = null, tint = Color(0xFFFFB74D))
                                HSpace(4.dp)
                                Text("Sicherheitsnummer geändert", color = Color(0xFFFFB74D), fontSize = 12.sp)
                            }
                        }
                    }
                    Checkbox(checked = checked, onCheckedChange = { toggle(friend.userId) })
                }
            }
        }
        Button(
            enabled = selected.isNotEmpty(),
            onClick = { onSend(selected) },
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(16.dp)
                .height(52.dp),
        ) {
            Text(if (selected.isEmpty()) "Wähle Empfänger" else "Senden an ${selected.size}")
            HSpace(8.dp)
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null)
        }
    }
}
