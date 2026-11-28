package io.github.oberlellek.snapcrack.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.media.Capture
import io.github.oberlellek.snapcrack.media.Gallery
import io.github.oberlellek.snapcrack.messaging.Messenger
import io.github.oberlellek.snapcrack.messaging.senderMessageId
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Shows a friend's new snaps one after another. A snap counts as opened once it was shown;
 * then its file is deleted and the sender gets an "opened" receipt.
 */
@Composable
fun SnapViewer(messenger: Messenger, peerId: String, replayId: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Snapshot of the queue when the viewer opens; new snaps arriving meanwhile wait for next time.
    val snaps = remember(peerId, replayId) {
        if (replayId != null) {
            listOfNotNull(messenger.db.item(replayId)?.takeIf { it.status == Item.STATUS_REPLAYABLE })
        } else {
            messenger.db.newSnaps(peerId)
        }
    }
    val friendName = remember(peerId) { messenger.db.friend(peerId)?.username.orEmpty() }
    var index by remember { mutableIntStateOf(0) }
    val opened = remember { mutableSetOf<String>() }
    var savedIds by remember { mutableStateOf(setOf<String>()) }
    var toast by remember { mutableStateOf<String?>(null) }

    if (snaps.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val current = snaps[index.coerceAtMost(snaps.lastIndex)]

    fun markOpened(item: Item) {
        if (opened.add(item.id)) messenger.markSnapViewed(item)
    }

    fun next() {
        markOpened(current)
        if (index < snaps.lastIndex) index++ else onClose()
    }

    val latestCurrent by rememberUpdatedState(current)
    DisposableEffect(Unit) {
        // Leaving early still counts the snap on screen as opened (like other snap apps).
        onDispose { markOpened(latestCurrent) }
    }
    ScreenshotWatcher {
        messenger.sendReceipt(peerId, ReceiptPayload.SCREENSHOT, latestCurrent.senderMessageId)
        toast = "$friendName wird über den Screenshot informiert"
    }
    LaunchedEffect(toast) {
        if (toast != null) {
            kotlinx.coroutines.delay(2500)
            toast = null
        }
    }

    val progress = remember(current.id) { Animatable(0f) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { next() },
    ) {
        val file = current.mediaPath?.let(::File)
        when {
            file == null || !file.exists() -> Text("Snap nicht mehr vorhanden", color = Color.White, modifier = Modifier.align(Alignment.Center))
            current.isVideo -> SnapVideo(
                file, current.id,
                loop = Messenger.FLAG_LOOP in current.flags,
                onEnded = { next() },
                onProgress = { scope.launch { progress.snapTo(it) } },
            )
            else -> {
                SnapPhoto(file)
                LaunchedEffect(current.id) {
                    val seconds = current.seconds
                    if (seconds != null) {
                        progress.animateTo(1f, tween(seconds * 1000, easing = LinearEasing))
                        next()
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 8.dp, vertical = 6.dp)) {
            if (replayId != null) {
                Text("Wiederholung – danach ist der Snap weg", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                VSpace(4.dp)
            }
            // One progress segment per snap in the queue.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                snaps.forEachIndexed { i, _ ->
                    val fraction = when {
                        i < index -> 1f
                        i == index -> if (current.isVideo || current.seconds != null) progress.value else 1f
                        else -> 0f
                    }
                    Box(Modifier.weight(1f).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.3f))) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(Color.White))
                    }
                }
            }
            VSpace(10.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(friendName, peerId, 32.dp)
                HSpace(8.dp)
                Text(friendName, color = Color.White, fontWeight = FontWeight.SemiBold)
                HSpace(8.dp)
                Text(timeAgo(current.createdAt), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
            }
        }

        val saved = current.id in savedIds
        Box(
            Modifier
                .align(Alignment.BottomStart)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(20.dp)
                .size(52.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(enabled = !saved && file?.exists() == true) {
                    val target = file ?: return@clickable
                    scope.launch {
                        val capture = if (current.isVideo) Capture.Video(target) else Capture.Photo(target)
                        val result = withContext(Dispatchers.IO) { Gallery.save(context, capture) }
                        result.onSuccess {
                            savedIds = savedIds + current.id
                            messenger.sendReceipt(peerId, ReceiptPayload.SAVED, current.senderMessageId)
                            toast = "Gespeichert – $friendName sieht das"
                        }.onFailure { toast = "Speichern fehlgeschlagen" }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (saved) Icons.Filled.Check else Icons.Filled.Download, contentDescription = "Speichern", tint = Color.White)
        }

        toast?.let {
            Text(
                it,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun SnapPhoto(file: File) {
    val bitmap by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { decodeUpright(file)?.asImageBitmap() }
    }
    bitmap?.let { Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
}

@OptIn(UnstableApi::class)
@Composable
private fun SnapVideo(file: File, key: String, loop: Boolean, onEnded: () -> Unit, onProgress: (Float) -> Unit) {
    val context = LocalContext.current
    val ended by rememberUpdatedState(onEnded)
    val player = remember(key) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            // Looping videos run until the viewer taps; otherwise the viewer moves on at the end.
            repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) ended()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(player) {
        while (true) {
            val duration = player.duration
            if (duration > 0) onProgress((player.currentPosition.toFloat() / duration).coerceIn(0f, 1f))
            kotlinx.coroutines.delay(100)
        }
    }
    AndroidView(
        factory = {
            PlayerView(it).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                setShutterBackgroundColor(android.graphics.Color.BLACK)
                this.player = player
            }
        },
        update = { it.player = player },
        modifier = Modifier.fillMaxSize(),
    )
}
