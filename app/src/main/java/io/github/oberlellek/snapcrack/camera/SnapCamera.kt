package io.github.oberlellek.snapcrack.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.MainThread
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPoint
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import io.github.oberlellek.snapcrack.camera.gl.FilterProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.concurrent.TimeUnit

data class CameraState(
    val front: Boolean = false,
    val targetFps: Int = 60,
    val bound: Boolean = false,
    /** Human readable description of what actually got bound, for the debug overlay. */
    val boundMode: String = "",
    val filtersActive: Boolean = false,
    val videoSize: Size? = null,
    /** Frame rate ranges the camera hardware reports, and the ones usable with our session. */
    val deviceFpsRanges: String = "",
    val sessionFpsRanges: String = "",
    val hasFlashUnit: Boolean = false,
    val zoomRatio: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val linearZoom: Float = 0f,
    val error: String? = null,
)

/**
 * Owns the CameraX session: binding with graceful fallbacks, photo, video, zoom and focus.
 * All methods must be called on the main thread.
 */
@MainThread
class SnapCamera(private val context: Context) {
    val processor = FilterProcessor()
    private val effect = FilterEffect(processor)
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var zoomOwner: LifecycleOwner? = null

    private val _state = MutableStateFlow(CameraState())
    val state: StateFlow<CameraState> = _state

    fun setFront(front: Boolean) = _state.update { it.copy(front = front) }
    fun setTargetFps(fps: Int) = _state.update { it.copy(targetFps = fps) }

    suspend fun bind(owner: LifecycleOwner, previewView: PreviewView) {
        try {
            bindInternal(owner, previewView)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Camera start failed", e)
            _state.update { it.copy(bound = false, error = "Kamera-Fehler: ${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private suspend fun bindInternal(owner: LifecycleOwner, previewView: PreviewView) {
        val provider = provider ?: ProcessCameraProvider.awaitInstance(context).also { provider = it }
        provider.unbindAll()
        camera = null

        val wanted = _state.value
        var selector = if (wanted.front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!runCatching { provider.hasCamera(selector) }.getOrDefault(false)) {
            selector = if (wanted.front) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        }
        val isFront = selector == CameraSelector.DEFAULT_FRONT_CAMERA

        val cameraInfo = provider.getCameraInfo(selector)
        val deviceRanges = runCatching { cameraInfo.supportedFrameRateRanges }.getOrDefault(emptySet())

        // Tried in order until one binds. Real devices differ a lot in which combinations of
        // filters and frame rates they support. Only preview + video are bound: photos are taken
        // from the (filtered) preview, which keeps the camera session as light as possible.
        val attempts = buildList {
            if (wanted.targetFps == 60) add(Attempt(effects = true, fps = FPS_60))
            add(Attempt(effects = true, fps = FPS_30))
            add(Attempt(effects = true, fps = null))
            add(Attempt(effects = false, fps = null))
        }

        var lastError: Throwable? = null
        var sessionRanges: Set<Range<Int>> = emptySet()
        for (attempt in attempts) {
            val useCases = createUseCases(previewView, fps = attempt.fps?.upper ?: 30)
            val effects = if (attempt.effects) listOf(effect) else emptyList()
            if (attempt.fps != null) {
                val probe = SessionConfig(useCases = useCases.all, effects = effects)
                sessionRanges = runCatching { cameraInfo.getSupportedFrameRateRanges(probe) }.getOrDefault(emptySet())
                if (attempt.fps !in sessionRanges) {
                    Log.i(TAG, "${attempt.fps} not supported in this configuration: $sessionRanges")
                    continue
                }
            }
            try {
                val config = if (attempt.fps != null) {
                    SessionConfig(useCases = useCases.all, effects = effects, frameRateRange = attempt.fps)
                } else {
                    SessionConfig(useCases = useCases.all, effects = effects)
                }
                val bound = provider.bindToLifecycle(owner, selector, config)
                onBound(bound, owner, useCases, isFront, attempt)
                _state.update {
                    it.copy(
                        deviceFpsRanges = deviceRanges.describe(),
                        sessionFpsRanges = sessionRanges.describe(),
                    )
                }
                return
            } catch (e: Exception) {
                Log.w(TAG, "Binding failed for $attempt", e)
                lastError = e
                provider.unbindAll()
            }
        }
        _state.update {
            it.copy(bound = false, error = "Kamera konnte nicht gestartet werden: ${lastError?.message}")
        }
    }

    private fun onBound(bound: Camera, owner: LifecycleOwner, useCases: UseCases, isFront: Boolean, attempt: Attempt) {
        camera = bound
        videoCapture = useCases.video

        zoomOwner?.let { bound.cameraInfo.zoomState.removeObservers(it) }
        zoomOwner = owner
        bound.cameraInfo.zoomState.observe(owner) { zoom ->
            _state.update {
                it.copy(
                    zoomRatio = zoom.zoomRatio,
                    minZoom = zoom.minZoomRatio,
                    maxZoom = zoom.maxZoomRatio,
                    linearZoom = zoom.linearZoom,
                )
            }
        }

        val mode = buildString {
            append(attempt.fps?.let { "${it.upper} fps fix" } ?: "fps automatisch")
            append(if (attempt.effects) " · Filter an" else " · OHNE Filter (Fallback)")
        }
        _state.update {
            it.copy(
                front = isFront,
                bound = true,
                boundMode = mode,
                filtersActive = attempt.effects,
                videoSize = useCases.video.resolutionInfo?.resolution,
                hasFlashUnit = bound.cameraInfo.hasFlashUnit(),
                error = if (attempt.effects) null else "Filter auf diesem Gerät nicht verfügbar",
            )
        }
    }

    fun unbind() {
        provider?.unbindAll()
        camera = null
        _state.update { it.copy(bound = false) }
    }

    fun setZoomRatio(ratio: Float) {
        val s = _state.value
        camera?.cameraControl?.setZoomRatio(ratio.coerceIn(s.minZoom, s.maxZoom))
    }

    fun setLinearZoom(linear: Float) {
        camera?.cameraControl?.setLinearZoom(linear.coerceIn(0f, 1f))
    }

    fun focus(point: MeteringPoint) {
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        camera?.cameraControl?.startFocusAndMetering(action)
    }

    fun setTorch(on: Boolean) {
        if (_state.value.hasFlashUnit) camera?.cameraControl?.enableTorch(on)
    }

    /**
     * Takes the photo straight from the filtered preview: no shutter lag, exactly what is on
     * screen (incl. filter, crop and selfie mirroring), and no extra camera stream.
     */
    suspend fun takePhoto(previewView: PreviewView, file: File): Result<File> = runCatching {
        val bitmap: Bitmap = previewView.bitmap ?: error("Kein Vorschaubild verfügbar")
        withContext(Dispatchers.IO) {
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            bitmap.recycle()
        }
        file
    }

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun startRecording(file: File, onEvent: (VideoRecordEvent) -> Unit): Recording? {
        val capture = videoCapture ?: return null
        val options = FileOutputOptions.Builder(file)
            .setDurationLimitMillis(MAX_VIDEO_MS)
            .build()
        var pending = capture.output.prepareRecording(context, options)
        if (hasAudioPermission()) {
            @Suppress("MissingPermission")
            pending = pending.withAudioEnabled()
        }
        return pending.start(mainExecutor) { onEvent(it) }
    }

    fun release() {
        unbind()
        processor.release()
    }

    private data class Attempt(val effects: Boolean, val fps: Range<Int>?)

    private class UseCases(val preview: Preview, val video: VideoCapture<Recorder>) {
        val all: List<UseCase> get() = listOf(preview, video)
    }

    private fun createUseCases(previewView: PreviewView, fps: Int): UseCases {
        val resolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()
        val preview = Preview.Builder()
            .setResolutionSelector(resolution)
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)),
            )
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .setTargetVideoEncodingBitRate(if (fps >= 60) 16_000_000 else 10_000_000)
            // Good audio was one of the main goals: AAC, 192 kbit/s, stereo if the phone has it.
            // CameraX uses the CAMCORDER mic source by default (not the "phone call" profile).
            .setTargetAudioEncodingBitRate(192_000)
            .setTargetAudioChannelCount(2)
            .build()
        val video = VideoCapture.Builder(recorder)
            .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
            .build()
        return UseCases(preview, video)
    }

    companion object {
        private const val TAG = "SnapCamera"
        const val MAX_VIDEO_MS = 60_000L
        private val FPS_60 = Range(60, 60)
        private val FPS_30 = Range(30, 30)

        private fun Set<Range<Int>>.describe(): String =
            sortedWith(compareBy({ it.upper }, { it.lower }))
                .joinToString(" ") { if (it.lower == it.upper) "${it.upper}" else "${it.lower}-${it.upper}" }
                .ifEmpty { "–" }
    }
}
