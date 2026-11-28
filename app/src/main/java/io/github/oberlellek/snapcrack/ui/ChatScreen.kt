package io.github.oberlellek.snapcrack.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.net.ReceiptPayload

@Composable
fun ChatScreen(messenger: Messenger, peerId: String, onBack: () -> Unit, onOpenSnaps: () -> Unit, onReplay: (String) -> Unit) {
    // Empty list = this person is no longer a friend (chat was deleted); null = still loading.
    val friendResult by rememberQuery(messenger, peerId) { listOfNotNull(messenger.db.friend(peerId)) }
    val friend = friendResult?.firstOrNull()
    LaunchedEffect(friendResult) { if (friendResult?.isEmpty() == true) onBack() }
    val items by rememberQuery(messenger, peerId) { messenger.db.items(peerId) }
    val version by messenger.version.collectAsStateWithLifecycle()
    val problem by messenger.problem.collectAsStateWithLifecycle()
    var draft by rememberSaveable(peerId) { mutableStateOf("") }
    var showDetails by rememberSaveable { mutableStateOf(false) }

    // Everything visible here counts as read.
    LaunchedEffect(peerId, version) {
        if (messenger.db.unreadCount(peerId) > messenger.db.newSnaps(peerId).size) messenger.markChatRead(peerId)
    }
    ScreenshotWatcher { messenger.sendReceipt(peerId, ReceiptPayload.SCREENSHOT, Messenger.CHAT_REF) }

    val f = friend
    Column(Modifier.fillMaxSize().background(Color.Black).imePadding()) {
        ScreenHeader(f?.username ?: "", onBack = onBack) {
            if (f?.verified == true) {
                Icon(Icons.Filled.Verified, contentDescription = "Verifiziert", tint = Color(0xFF3CC7A4), modifier = Modifier.padding(12.dp))
            }
            IconButton(onClick = { showDetails = true }) {
                Icon(Icons.Filled.Info, contentDescription = "Sicherheitsnummer", tint = Color.White)
            }
        }
        if (f?.keyChanged == true) {
            Banner("Die Sicherheitsnummer von ${f.username} hat sich geändert.", actionLabel = "Prüfen", onAction = { showDetails = true })
        }
        problem?.let { Banner(it, onDismiss = { messenger.clearProblem() }) }

        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            reverseLayout = true,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(items.orEmpty().asReversed(), key = { it.id }) { item ->
                ChatLine(item, f?.username.orEmpty(), onOpenSnaps = onOpenSnaps, onReplay = { onReplay(item.id) }, onRetry = { messenger.retry(item) })
            }
        }

        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it.take(2000) },
                placeholder = { Text("Nachricht") },
                enabled = f?.active == true,
                maxLines = 4,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(24.dp),
            )
            IconButton(
                enabled = draft.isNotBlank() && f?.active == true,
                onClick = {
                    messenger.sendText(peerId, draft)
                    draft = ""
                },
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Senden", tint = Color.White)
            }
        }
    }

    if (showDetails && f != null) {
        FriendDetailsDialog(messenger, f, onDismiss = { showDetails = false })
    }
}

@Composable
private fun ChatLine(item: Item, peerName: String, onOpenSnaps: () -> Unit, onReplay: () -> Unit, onRetry: () -> Unit) {
    when (item.kind) {
        Item.KIND_EVENT -> Text(
            item.text.orEmpty(),
            color = Color.White.copy(alpha = 0.55f),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        Item.KIND_SNAP -> {
            val (text, clickable) = if (item.outgoing) {
                val state = when (item.status) {
                    Item.STATUS_SENDING -> "wird gesendet …"
                    Item.STATUS_FAILED -> "nicht gesendet – tippen zum Wiederholen"
                    Item.STATUS_OPENED -> "geöffnet"
                    else -> "gesendet"
                }
                val extra = buildList {
                    if (ReceiptPayload.REPLAYED in item.flags) add("nochmal angesehen")
                    if (ReceiptPayload.SCREENSHOT in item.flags) add("Screenshot!")
                    if (ReceiptPayload.SAVED in item.flags) add("gespeichert")
                }.joinToString(", ").let { if (it.isEmpty()) "" else " · $it" }
                "${if (item.isVideo) "🎥" else "📷"} Du hast einen Snap geschickt · $state$extra" to (item.status == Item.STATUS_FAILED)
            } else if (item.status == Item.STATUS_NEW) {
                "${if (item.isVideo) "🎥" else "📷"} Neuer Snap von $peerName – tippen zum Ansehen" to true
            } else if (item.status == Item.STATUS_REPLAYABLE) {
                "${if (item.isVideo) "🎥" else "📷"} Snap von $peerName angesehen · ↻ tippen zum Wiederholen (einmal)" to true
            } else {
                "${if (item.isVideo) "🎥" else "📷"} Snap von $peerName angesehen" to false
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (!item.outgoing && item.status == Item.STATUS_NEW) Color(0x33FF4D6D) else Color(0xFF1C1C22))
                    .clickable(enabled = clickable) {
                        when {
                            item.outgoing -> onRetry()
                            item.status == Item.STATUS_REPLAYABLE -> onReplay()
                            else -> onOpenSnaps()
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(text, color = Color.White, fontSize = 14.sp)
            }
        }
        else -> {
            val failed = item.outgoing && item.status == Item.STATUS_FAILED
            Column(Modifier.fillMaxWidth(), horizontalAlignment = if (item.outgoing) Alignment.End else Alignment.Start) {
                Box(
                    Modifier
                        .widthIn(max = 300.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (item.outgoing) Color(0xFF6D4FE0) else Color(0xFF26262E))
                        .clickable(enabled = failed, onClick = onRetry)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                ) {
                    Text(item.text.orEmpty(), color = Color.White, fontSize = 15.sp)
                }
                val status = when {
                    failed -> "Nicht gesendet – tippen zum Wiederholen"
                    item.outgoing && item.status == Item.STATUS_SENDING -> "wird gesendet …"
                    else -> null
                }
                status?.let { Text(it, color = Color(0xFFFF8A8A), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 6.dp)) }
            }
        }
    }
}

/**
 * Calls [onScreenshot] when the user takes a screenshot while this is on screen (Android 14+).
 * The app does not get the image, only the information that a screenshot was taken.
 */
@Composable
fun ScreenshotWatcher(onScreenshot: () -> Unit) {
    if (Build.VERSION.SDK_INT < 34) return
    val activity = LocalContext.current.findActivity() ?: return
    val callback = androidx.compose.runtime.rememberUpdatedState(onScreenshot)
    DisposableEffect(activity) {
        val listener = Activity.ScreenCaptureCallback { callback.value() }
        activity.registerScreenCaptureCallback(activity.mainExecutor, listener)
        onDispose { activity.unregisterScreenCaptureCallback(listener) }
    }
}
