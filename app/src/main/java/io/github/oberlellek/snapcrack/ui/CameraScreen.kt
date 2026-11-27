package io.github.oberlellek.snapcrack.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.oberlellek.snapcrack.BuildConfigInfo
import io.github.oberlellek.snapcrack.Prefs
import io.github.oberlellek.snapcrack.camera.SnapCamera
import io.github.oberlellek.snapcrack.camera.filter.Filters
import io.github.oberlellek.snapcrack.media.Capture
import io.github.oberlellek.snapcrack.media.CaptureFiles
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CameraScreen(
    camera: SnapCamera,
    prefs: Prefs,
    onCaptured: (Capture) -> Unit,
    unreadCount: Int,
    pendingFriendRequests: Int,
    onOpenChats: () -> Unit,
    onOpenFriends: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val state by camera.state.collectAsStateWithLifecycle()
    val stats by camera.processor.stats.collectAsStateWithLifecycle()

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    var filterIndex by remember { mutableIntStateOf(prefs.filterIndex.coerceIn(0, Filters.all.lastIndex)) }
    var filterLabelNonce by remember { mutableIntStateOf(0) }
    var showDebug by remember { mutableStateOf(prefs.showDebug) }
    var flashOn by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var recordProgress by remember { mutableFloatStateOf(0f) }
    var torchForVideo by remember { mutableStateOf(false) }
    var holdStartZoom by remember { mutableFloatStateOf(0f) }
    var photoBusy by remember { mutableStateOf(false) }
    var screenFlash by remember { mutableStateOf(false) }
    var focus by remember { mutableStateOf<Pair<Offset, Long>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var zoomUiNonce by remember { mutableIntStateOf(0) }
    var zoomUiVisible by remember { mutableStateOf(false) }

    // (Re)bind whenever the camera or the target frame rate changes.
    LaunchedEffect(state.front, state.targetFps) {
        camera.bind(owner, previewView)
    }
    DisposableEffect(Unit) {
        onDispose {
            recording?.stop()
            camera.unbind()
        }
    }
    LaunchedEffect(filterIndex) {
        camera.processor.filterIndex = filterIndex
        prefs.filterIndex = filterIndex
    }
    LaunchedEffect(message) {
        if (message != null) {
            delay(3500)
            message = null
        }
    }
    LaunchedEffect(zoomUiNonce) {
        if (zoomUiNonce > 0) {
            zoomUiVisible = true
            delay(3000)
            zoomUiVisible = false
        }
    }
    LaunchedEffect(focus) {
        if (focus != null) {
            delay(900)
            focus = null
        }
    }
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }

    val isRecording = recording != null

    fun changeFilter(delta: Int) {
        val count = Filters.all.size
        filterIndex = (filterIndex + delta + count) % count
        filterLabelNonce++
    }

    fun flip() {
        if (isRecording) return
        camera.setFront(!state.front)
        prefs.front = !state.front
    }

    fun takePhoto() {
        if (photoBusy || isRecording || !state.bound) return
        photoBusy = true
        val file = CaptureFiles.newPhoto(context)
        val activity = context.findActivity()
        scope.launch {
            val useScreenFlash = flashOn && state.front
            val useTorch = flashOn && !state.front && state.hasFlashUnit
            if (useScreenFlash) {
                screenFlash = true
                activity?.setScreenBrightness(1f)
                delay(350)
            }
            if (useTorch) {
                camera.setTorch(true)
                delay(450)
            }
            val result = camera.takePhoto(previewView, file)
            if (useTorch) camera.setTorch(false)
            if (useScreenFlash) {
                screenFlash = false
                activity?.setScreenBrightness(null)
            }
            photoBusy = false
            result
                .onSuccess { onCaptured(Capture.Photo(it)) }
                .onFailure { message = "Foto fehlgeschlagen: ${it.message}" }
        }
    }

    fun startVideo() {
        if (isRecording || photoBusy || !state.bound) return
        val file = CaptureFiles.newVideo(context)
        torchForVideo = flashOn && !state.front && state.hasFlashUnit
        if (torchForVideo) camera.setTorch(true)
        holdStartZoom = state.linearZoom
        recordProgress = 0f
        if (!camera.hasAudioPermission()) message = "Keine Mikrofon-Erlaubnis: Video ohne Ton"
        recording = camera.startRecording(file) { event ->
            when (event) {
                is VideoRecordEvent.Status -> {
                    recordProgress = event.recordingStats.recordedDurationNanos / 1e6f / SnapCamera.MAX_VIDEO_MS
                }
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    if (torchForVideo) camera.setTorch(false)
                    val ok = !event.hasError() ||
                        event.error == VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
                    if (ok && file.length() > 0) {
                        onCaptured(Capture.Video(file))
                    } else {
                        file.delete()
                        message = if (event.error == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA) {
                            "Video zu kurz"
                        } else {
                            "Video fehlgeschlagen (Fehler ${event.error}): ${event.cause?.message ?: ""}"
                        }
                    }
                }
                else -> Unit
            }
        }
        if (recording == null) message = "Kamera nicht bereit"
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        CameraGestureLayer(
            onTap = { offset ->
                zoomUiNonce++
                focus = offset to System.nanoTime()
                camera.focus(previewView.meteringPointFactory.createPoint(offset.x, offset.y))
            },
            onDoubleTap = { flip() },
            onSwipe = { dx -> changeFilter(if (dx < 0) 1 else -1) },
            zoomRatio = { state.zoomRatio },
            onZoom = {
                zoomUiNonce++
                camera.setZoomRatio(it)
            },
        )

        focus?.let { (offset, key) -> FocusRing(offset, key) }

        FilterLabel(
            name = Filters.all[filterIndex].displayName,
            nonce = filterLabelNonce,
            modifier = Modifier.align(Alignment.Center),
        )

        // Top controls
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundIcon(
                    if (flashOn) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                    description = "Blitz",
                    highlighted = flashOn,
                ) { flashOn = !flashOn }
                Chip(text = "${state.targetFps} fps", enabled = !isRecording) {
                    val next = if (state.targetFps == 60) 30 else 60
                    prefs.targetFps = next
                    camera.setTargetFps(next)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                RoundIcon(Icons.Outlined.Info, description = "Diagnose", highlighted = showDebug) {
                    showDebug = !showDebug
                    prefs.showDebug = showDebug
                }
                RoundIcon(Icons.Filled.Cameraswitch, description = "Kamera wechseln", enabled = !isRecording) { flip() }
            }
        }

        if (showDebug) {
            DebugOverlay(
                lines = buildList {
                    add("Vorschau: %.1f fps (Ziel %d)".format(Locale.GERMANY, stats.fps, state.targetFps))
                    add("Modus: ${state.boundMode.ifEmpty { "–" }}")
                    add("fps Kamera: ${state.deviceFpsRanges.ifEmpty { "–" }}")
                    add("fps Session: ${state.sessionFpsRanges.ifEmpty { "–" }}")
                    add("Stream: ${stats.inputSize.str()} → ${stats.outputSizes.joinToString { it.str() }.ifEmpty { "–" }}")
                    add("Video: ${state.videoSize.str()}")
                    add("Zoom: %.1f×".format(Locale.GERMANY, state.zoomRatio))
                    val filter = Filters.all[filterIndex]
                    add("Filter: ${filter.displayName}" + if (filter.id in stats.brokenFilters) " (Shader-Fehler!)" else "")
                    add("GPU: ${stats.gpu.ifEmpty { "–" }}")
                    add("Version: ${BuildConfigInfo.versionName}")
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 64.dp, start = 12.dp),
            )
        }

        // Bottom controls
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(zoomUiVisible && state.bound, enter = fadeIn(), exit = fadeOut()) {
                ZoomPresets(
                    zoom = state.zoomRatio,
                    minZoom = state.minZoom,
                    maxZoom = state.maxZoom,
                    onSelect = {
                        zoomUiNonce++
                        camera.setZoomRatio(it)
                    },
                    modifier = Modifier.padding(bottom = 14.dp),
                )
            }
            FilterDots(count = Filters.all.size, selected = filterIndex)
            Spacer(Modifier.height(18.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BadgeIcon(Icons.AutoMirrored.Filled.Chat, "Chats", badge = unreadCount, enabled = !isRecording, onClick = onOpenChats)
            ShutterButton(
                recording = isRecording,
                progress = recordProgress,
                enabled = state.bound && !photoBusy,
                onTap = { takePhoto() },
                onHoldStart = { startVideo() },
                onHoldEnd = { recording?.stop() },
                onHoldDrag = { fraction ->
                    if (isRecording) {
                        zoomUiNonce++
                        camera.setLinearZoom(holdStartZoom + fraction * (1f - holdStartZoom))
                    }
                },
            )
                BadgeIcon(Icons.Filled.People, "Freunde", badge = pendingFriendRequests, enabled = !isRecording, onClick = onOpenFriends)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                if (isRecording) "Loslassen zum Beenden · nach oben wischen zum Zoomen"
                else "Tippen: Foto · Halten: Video · Wischen: Filter",
                color = Color.White.copy(alpha = 0.7f),
                fontSize = 12.sp,
            )
        }

        val banner = message ?: state.error ?: stats.error
        if (banner != null) {
            Text(
                banner,
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(bottom = 190.dp, start = 24.dp, end = 24.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.7f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }

        if (screenFlash) {
            Box(Modifier.fillMaxSize().background(Color.White))
        }
    }
}

/** Tap = focus, double tap = switch camera, horizontal swipe = filter, pinch = zoom. */
@Composable
private fun CameraGestureLayer(
    onTap: (Offset) -> Unit,
    onDoubleTap: () -> Unit,
    onSwipe: (Float) -> Unit,
    zoomRatio: () -> Float,
    onZoom: (Float) -> Unit,
) {
    val tap by rememberUpdatedState(onTap)
    val doubleTap by rememberUpdatedState(onDoubleTap)
    val swipe by rememberUpdatedState(onSwipe)
    val zoom by rememberUpdatedState(onZoom)
    val currentZoom by rememberUpdatedState(zoomRatio)
    var lastTapAt by remember { mutableLongStateOf(0L) }
    val swipeThreshold = with(LocalDensity.current) { 56.dp.toPx() }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val start = down.position
                    var mode = 0 // 0 = undecided, 1 = swipe, 2 = pinch
                    var dx = 0f
                    var pinchStartDistance = 0f
                    var pinchStartZoom = 1f
                    var isTap = true
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) {
                            val distance = (pressed[0].position - pressed[1].position).getDistance()
                            if (mode != 2) {
                                mode = 2
                                isTap = false
                                pinchStartDistance = distance
                                pinchStartZoom = currentZoom()
                            } else if (pinchStartDistance > 0f) {
                                zoom(pinchStartZoom * distance / pinchStartDistance)
                            }
                            event.changes.forEach { it.consume() }
                        } else if (mode != 2) {
                            val change = pressed[0]
                            dx = change.position.x - start.x
                            val dy = change.position.y - start.y
                            if (mode == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                                isTap = false
                                if (abs(dx) > abs(dy)) mode = 1
                            }
                            if (mode == 1) change.consume()
                        }
                    }
                    when {
                        mode == 1 && abs(dx) > swipeThreshold -> swipe(dx)
                        isTap -> {
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300) {
                                lastTapAt = 0
                                doubleTap()
                            } else {
                                lastTapAt = now
                                tap(start)
                            }
                        }
                    }
                }
            },
    )
}

@Composable
private fun FocusRing(position: Offset, key: Long) {
    val scale = remember(key) { Animatable(1.4f) }
    LaunchedEffect(key) { scale.animateTo(1f, tween(250)) }
    Canvas(
        Modifier
            .offset { IntOffset((position.x - 36.dp.toPx()).roundToInt(), (position.y - 36.dp.toPx()).roundToInt()) }
            .size(72.dp),
    ) {
        drawCircle(Color.White.copy(alpha = 0.9f), radius = size.minDimension / 2 * scale.value - 2.dp.toPx(), style = Stroke(2.dp.toPx()))
    }
}

@Composable
private fun FilterLabel(name: String, nonce: Int, modifier: Modifier = Modifier) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(nonce) {
        if (nonce == 0) return@LaunchedEffect
        visible = true
        delay(1100)
        visible = false
    }
    AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut(), modifier = modifier) {
        Text(name, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun FilterDots(count: Int, selected: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            val size = if (i == selected) 9.dp else 6.dp
            Box(
                Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = if (i == selected) 1f else 0.45f)),
            )
        }
    }
}

@Composable
private fun RoundIcon(
    icon: ImageVector,
    description: String,
    highlighted: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = if (highlighted) 0.55f else 0.3f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = when {
                !enabled -> Color.White.copy(alpha = 0.35f)
                highlighted -> Color(0xFFFFD54F)
                else -> Color.White
            },
        )
    }
}

@Composable
private fun Chip(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(alpha = 0.3f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color.White.copy(alpha = if (enabled) 1f else 0.4f), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 0,5× / 1× / 2× shortcuts. The active one shows the exact current zoom. */
@Composable
private fun ZoomPresets(zoom: Float, minZoom: Float, maxZoom: Float, onSelect: (Float) -> Unit, modifier: Modifier = Modifier) {
    val presets = buildList {
        if (minZoom < 0.95f) add(minZoom)
        add(1f)
        if (maxZoom >= 2f) add(2f)
        if (maxZoom >= 5f) add(5f)
    }
    val active = presets.indexOfLast { zoom >= it - 0.02f }.coerceAtLeast(0)
    Row(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.35f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        presets.forEachIndexed { i, preset ->
            val selected = i == active
            Box(
                Modifier
                    .size(if (selected) 40.dp else 34.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = if (selected) 0.6f else 0.3f))
                    .clickable { onSelect(preset) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatZoom(if (selected) zoom else preset),
                    color = if (selected) Color(0xFFFFD54F) else Color.White,
                    fontSize = if (selected) 12.sp else 11.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

internal fun formatZoom(value: Float): String {
    val rounded = (value * 10).roundToInt() / 10f
    val text = if (rounded % 1f == 0f) rounded.toInt().toString() else String.format(Locale.GERMANY, "%.1f", rounded)
    return text + "×"
}

@Composable
private fun BadgeIcon(icon: ImageVector, description: String, badge: Int, enabled: Boolean, onClick: () -> Unit) {
    Box {
        RoundIcon(icon, description = description, enabled = enabled, onClick = onClick)
        if (badge > 0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 4.dp, y = (-4).dp)
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFFF3B47)),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (badge > 9) "9+" else badge.toString(), color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DebugOverlay(lines: List<String>, modifier: Modifier = Modifier) {
    Column(
        modifier
            .width(280.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(8.dp),
    ) {
        lines.forEach {
            Text(it, color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace, lineHeight = 13.sp)
        }
    }
}

private fun android.util.Size?.str() = if (this == null) "–" else "${width}×$height"

private fun Context.findActivity(): Activity? =
    generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

private fun Activity.setScreenBrightness(value: Float?) {
    window.attributes = window.attributes.apply {
        screenBrightness = value ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }
}
