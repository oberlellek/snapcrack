package io.github.oberlellek.snapcrack.camera

import android.util.Log
import androidx.camera.core.CameraEffect
import io.github.oberlellek.snapcrack.camera.gl.FilterProcessor

/**
 * Plugs [FilterProcessor] into CameraX for preview and video at once. CameraX shares one camera
 * stream between both, so what you see is exactly what gets recorded. Photos are taken from the
 * filtered preview.
 */
class FilterEffect(processor: FilterProcessor) : CameraEffect(
    PREVIEW or VIDEO_CAPTURE,
    processor.executor,
    processor,
    { error ->
        Log.e("FilterEffect", "Effect error", error)
        processor.reportError(error)
    },
)
