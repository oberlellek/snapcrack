package io.github.oberlellek.snapcrack.camera

import android.util.Log
import androidx.camera.core.CameraEffect
import io.github.oberlellek.snapcrack.camera.gl.FilterProcessor

/**
 * Plugs [FilterProcessor] into CameraX for preview, video and photo at once. CameraX shares one
 * camera stream between the three, so what you see is exactly what gets recorded.
 */
class FilterEffect(processor: FilterProcessor) : CameraEffect(
    PREVIEW or VIDEO_CAPTURE or IMAGE_CAPTURE,
    processor.executor,
    processor,
    { error ->
        Log.e("FilterEffect", "Effect error", error)
        processor.reportError(error)
    },
)
