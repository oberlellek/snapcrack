package io.github.oberlellek.snapcrack.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import io.github.oberlellek.snapcrack.ui.theme.RecordRed

private const val HOLD_MS = 250L

/**
 * Tap for a photo, hold for a video. While holding, sliding the finger up zooms in
 * ([onHoldDrag] gets 0 at the start and grows as the finger moves up).
 */
@Composable
fun ShutterButton(
    recording: Boolean,
    progress: Float,
    enabled: Boolean,
    onTap: () -> Unit,
    onHoldStart: () -> Unit,
    onHoldEnd: () -> Unit,
    onHoldDrag: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEnabled by rememberUpdatedState(enabled)
    val tap by rememberUpdatedState(onTap)
    val holdStart by rememberUpdatedState(onHoldStart)
    val holdEnd by rememberUpdatedState(onHoldEnd)
    val holdDrag by rememberUpdatedState(onHoldDrag)
    val scale by animateFloatAsState(if (recording) 1.2f else 1f, label = "shutterScale")

    Box(
        modifier
            .size(84.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            // Keyed on Unit on purpose: restarting would cancel a running hold gesture.
            .pointerInput(Unit) {
                val dragRange = 360.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    if (!isEnabled) return@awaitEachGesture
                    down.consume()
                    var released = false
                    var cancelled = false
                    withTimeoutOrNull(HOLD_MS) {
                        val up = waitForUpOrCancellation()
                        if (up == null) cancelled = true else released = true
                    }
                    if (cancelled) return@awaitEachGesture
                    if (released) {
                        tap()
                        return@awaitEachGesture
                    }
                    holdStart()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            break
                        }
                        holdDrag(((down.position.y - change.position.y) / dragRange).coerceAtLeast(0f))
                        change.consume()
                    }
                    holdEnd()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 6.dp.toPx()
            val radius = size.minDimension / 2
            drawCircle(Color.White, radius = radius - stroke / 2, style = Stroke(stroke))
            if (recording) {
                drawArc(
                    color = RecordRed,
                    startAngle = -90f,
                    sweepAngle = 360f * progress.coerceIn(0f, 1f),
                    useCenter = false,
                    topLeft = Offset(stroke / 2, stroke / 2),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
                drawCircle(RecordRed, radius = radius * 0.4f)
            } else {
                drawCircle(Color.White.copy(alpha = if (enabled) 0.22f else 0.08f), radius = radius - stroke)
            }
        }
    }
}
