package io.github.oberlellek.snapcrack.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.annotation.MainThread
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
    val photoSize: Size? = null,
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
    private var imageCapture: ImageCapture? = null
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

        // Tried in order until one binds. Real devices differ a lot in which combinations of
        // filters, 60 fps and simultaneous photo+video they support.
        val attempts = buildList {
            if (wanted.targetFps == 60) add(Attempt(effects = true, fps60 = true))
            add(Attempt(effects = true, fps60 = false))
            add(Attempt(effects = false, fps60 = false))
        }

        var lastError: Throwable? = null
        for (attempt in attempts) {
            val useCases = createUseCases(previewView, fps60 = attempt.fps60)
            val effects = if (attempt.effects) listOf(effect) else emptyList()
            var fpsRange: Range<Int>? = null
            if (attempt.fps60) {
                val probe = SessionConfig(useCases = useCases.all, effects = effects)
                val supported = runCatching {
                    provider.getCameraInfo(selector).getSupportedFrameRateRanges(probe)
                }.getOrDefault(emptySet())
                if (FPS_60 !in supported) {
                    Log.i(TAG, "60 fps not supported in this configuration: $supported")
                    continue
                }
                fpsRange = FPS_60
            }
            try {
                val config = if (fpsRange != null) {
                    SessionConfig(useCases = useCases.all, effects = effects, frameRateRange = fpsRange)
                } else {
                    SessionConfig(useCases = useCases.all, effects = effects)
                }
                val bound = provider.bindToLifecycle(owner, selector, config)
                onBound(bound, owner, useCases, isFront, attempt)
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
        imageCapture = useCases.image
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
            append(if (attempt.fps60) "60 fps fix" else "fps automatisch")
            append(if (attempt.effects) " · Filter an" else " · OHNE Filter (Fallback)")
        }
        _state.update {
            it.copy(
                front = isFront,
                bound = true,
                boundMode = mode,
                filtersActive = attempt.effects,
                videoSize = useCases.video.resolutionInfo?.resolution,
                photoSize = useCases.image.resolutionInfo?.resolution,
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

    fun takePhoto(file: File, onResult: (Result<File>) -> Unit) {
        val capture = imageCapture ?: return onResult(Result.failure(IllegalStateException("Kamera nicht bereit")))
        val metadata = ImageCapture.Metadata().apply {
            // Match the mirrored selfie preview, like other camera apps do.
            isReversedHorizontal = _state.value.front
        }
        val options = ImageCapture.OutputFileOptions.Builder(file).setMetadata(metadata).build()
        capture.takePicture(options, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) = onResult(Result.success(file))
            override fun onError(exception: ImageCaptureException) = onResult(Result.failure(exception))
        })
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

    private data class Attempt(val effects: Boolean, val fps60: Boolean)

    private class UseCases(val preview: Preview, val image: ImageCapture, val video: VideoCapture<Recorder>) {
        val all: List<UseCase> get() = listOf(preview, image, video)
    }

    private fun createUseCases(previewView: PreviewView, fps60: Boolean): UseCases {
        val resolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()
        val preview = Preview.Builder()
            .setResolutionSelector(resolution)
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        val image = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setJpegQuality(92)
            .setResolutionSelector(resolution)
            .build()
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)),
            )
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .setTargetVideoEncodingBitRate(if (fps60) 16_000_000 else 10_000_000)
            // Good audio was one of the main goals: AAC, 192 kbit/s, stereo if the phone has it.
            // CameraX uses the CAMCORDER mic source by default (not the "phone call" profile).
            .setTargetAudioEncodingBitRate(192_000)
            .setTargetAudioChannelCount(2)
            .build()
        val video = VideoCapture.Builder(recorder)
            .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
            .build()
        return UseCases(preview, image, video)
    }

    companion object {
        private const val TAG = "SnapCamera"
        const val MAX_VIDEO_MS = 60_000L
        private val FPS_60 = Range(60, 60)
    }
}
