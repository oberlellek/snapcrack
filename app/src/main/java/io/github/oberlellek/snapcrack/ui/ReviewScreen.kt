package io.github.oberlellek.snapcrack.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.exifinterface.media.ExifInterface
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.oberlellek.snapcrack.media.Capture
import io.github.oberlellek.snapcrack.media.Gallery
import io.github.oberlellek.snapcrack.media.VideoInfo
import io.github.oberlellek.snapcrack.ui.theme.Accent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun ReviewScreen(capture: Capture, onClose: () -> Unit, onSend: (seconds: Int?, loop: Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saved by remember(capture) { mutableStateOf(false) }
    var saving by remember(capture) { mutableStateOf(false) }
    var message by remember(capture) { mutableStateOf<String?>(null) }
    var seconds by remember(capture) { mutableStateOf<Int?>(10) }
    var loop by remember(capture) { mutableStateOf(false) }

    val info by produceState<String?>(null, capture) {
        value = withContext(Dispatchers.IO) {
            when (capture) {
                is Capture.Video -> VideoInfo.read(capture.file)?.summary()
                is Capture.Photo -> photoSummary(capture.file)
            }
        }
    }
    LaunchedEffect(message) {
        if (message != null) {
            delay(2500)
            message = null
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when (capture) {
            is Capture.Photo -> PhotoView(capture.file)
            is Capture.Video -> VideoView(capture.file)
        }

        Column(
            Modifier
                .align(Alignment.TopStart)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(12.dp),
        ) {
            ActionCircle(Icons.Filled.Close, "Verwerfen", onClick = onClose)
            if (capture is Capture.Photo) {
                Spacer(Modifier.height(10.dp))
                // How long the recipient sees the photo.
                Box(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { seconds = TIMER_STEPS[(TIMER_STEPS.indexOf(seconds) + 1) % TIMER_STEPS.size] }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text("⏱ " + (seconds?.let { "$it s" } ?: "∞"), color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
            if (capture is Capture.Video) {
                Spacer(Modifier.height(10.dp))
                // Play once (then it closes) or loop until the recipient taps.
                Box(
                    Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = if (loop) 0.7f else 0.45f))
                        .clickable { loop = !loop }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(if (loop) "🔁 Schleife" else "▶ 1× abspielen", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
            info?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    it,
                    color = Color.White,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 14.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(8.dp),
                )
            }
        }

        message?.let {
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

        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionCircle(
                if (saved) Icons.Filled.Check else Icons.Filled.Download,
                if (saved) "Gespeichert" else "In Galerie speichern",
                enabled = !saved && !saving,
            ) {
                saving = true
                scope.launch {
                    val result = withContext(Dispatchers.IO) { Gallery.save(context, capture) }
                    saving = false
                    result
                        .onSuccess { saved = true; message = "In der Galerie gespeichert" }
                        .onFailure { message = "Speichern fehlgeschlagen: ${it.message}" }
                }
            }
            SendButton(onClick = {
                if (capture is Capture.Photo) onSend(seconds, false) else onSend(null, loop)
            })
        }
    }
}

@Composable
private fun PhotoView(file: File) {
    val bitmap by produceState<ImageBitmap?>(null, file) {
        value = withContext(Dispatchers.IO) { decodeUpright(file)?.asImageBitmap() }
    }
    bitmap?.let {
        Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoView(file: File) {
    val context = LocalContext.current
    val player = remember(file) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            repeatMode = Player.REPEAT_MODE_ONE
            playWhenReady = true
            prepare()
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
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
        modifier = Modifier.fillMaxSize(),
    )
}

@Composable
private fun ActionCircle(icon: ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .size(52.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = Color.White)
    }
}

private val TIMER_STEPS = listOf<Int?>(3, 5, 10, null)

@Composable
private fun SendButton(onClick: () -> Unit) {
    Row(
        Modifier
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(Accent)
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Senden", color = Color.White, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, tint = Color.White)
    }
}

/** Decodes a JPEG and applies its EXIF rotation/mirroring so it displays upright. */
internal fun decodeUpright(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (bounds.outWidth / sample > 4096 || bounds.outHeight / sample > 4096) sample *= 2
    val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return null
    val exif = runCatching { ExifInterface(file) }.getOrNull() ?: return bitmap
    val degrees = exif.rotationDegrees
    val flipped = exif.isFlipped
    if (degrees == 0 && !flipped) return bitmap
    // EXIF semantics: mirror horizontally first, then rotate.
    val matrix = Matrix().apply {
        if (flipped) postScale(-1f, 1f)
        postRotate(degrees.toFloat())
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

private fun photoSummary(file: File): String {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val rotation = runCatching { ExifInterface(file).rotationDegrees }.getOrDefault(0)
    val (w, h) = if (rotation % 180 != 0) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
    return "Foto ${w}×${h} · JPEG · %.0f KB".format(Locale.GERMANY, file.length() / 1000f)
}
