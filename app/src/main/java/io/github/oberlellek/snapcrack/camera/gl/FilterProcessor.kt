package io.github.oberlellek.snapcrack.camera.gl

import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import io.github.oberlellek.snapcrack.camera.filter.Filters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.Executor

/** Live numbers from the GL pipeline, shown in the debug overlay. */
data class ProcessorStats(
    val fps: Float = 0f,
    val inputSize: Size? = null,
    val outputSizes: List<Size> = emptyList(),
    val gpu: String = "",
    val brokenFilters: Map<String, String> = emptyMap(),
    val error: String? = null,
)

/**
 * Receives camera frames as an OES texture and draws them, with the selected filter, into the
 * output surface(s) CameraX provides. CameraX then feeds the result to preview, video encoder and
 * photo capture. The frame never leaves the GPU, which is what keeps this fast.
 */
class FilterProcessor : SurfaceProcessor, SurfaceTexture.OnFrameAvailableListener {
    private val thread = HandlerThread("SnapcrackGL").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { runnable ->
        if (!handler.post(runnable)) Log.w(TAG, "GL thread gone, dropping task")
    }

    private val egl = EglCore()
    private var programs: List<FilterProgram?> = emptyList()
    private var glReady = false
    private var released = false

    private class Input(val surface: Surface, val texture: Int)
    private class Output(val surface: Surface, val size: Size, var egl: EGLSurface? = null)

    // Kept in fields so the SurfaceTextures stay strongly reachable while CameraX uses them.
    private val inputs = HashMap<SurfaceTexture, Input>()
    private val outputs = LinkedHashMap<SurfaceOutput, Output>()

    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)
    private val startNs = SystemClock.elapsedRealtimeNanos()

    private var frameCount = 0
    private var fpsWindowStartNs = 0L

    /** Index into [Filters.all]; can be changed from any thread, applies on the next frame. */
    @Volatile
    var filterIndex: Int = 0

    private val _stats = MutableStateFlow(ProcessorStats())
    val stats: StateFlow<ProcessorStats> = _stats

    init {
        handler.post { initGl() }
    }

    private fun initGl() {
        try {
            egl.init()
            val broken = HashMap<String, String>()
            programs = Filters.all.map { filter ->
                try {
                    FilterProgram.create(filter)
                } catch (e: RuntimeException) {
                    Log.e(TAG, "Filter ${filter.id} unavailable", e)
                    broken[filter.id] = e.message ?: e.toString()
                    null
                }
            }
            val gpu = GLES20.glGetString(GLES20.GL_RENDERER) ?: "?"
            glReady = programs.firstOrNull() != null
            _stats.update {
                it.copy(
                    gpu = gpu,
                    brokenFilters = broken,
                    error = if (glReady) null else "Basis-Shader konnte nicht geladen werden",
                )
            }
        } catch (e: RuntimeException) {
            Log.e(TAG, "OpenGL init failed", e)
            _stats.update { it.copy(error = "OpenGL-Start fehlgeschlagen: ${e.message}") }
        }
    }

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) {
            request.willNotProvideSurface()
            return
        }
        if (!glReady) {
            request.willNotProvideSurface()
            throw ProcessingException()
        }
        val texture = createOesTexture()
        val surfaceTexture = SurfaceTexture(texture)
        surfaceTexture.setDefaultBufferSize(request.resolution.width, request.resolution.height)
        val surface = Surface(surfaceTexture)
        inputs[surfaceTexture] = Input(surface, texture)
        surfaceTexture.setOnFrameAvailableListener(this, handler)
        _stats.update { it.copy(inputSize = request.resolution) }

        request.provideSurface(surface, executor) {
            surfaceTexture.setOnFrameAvailableListener(null)
            inputs.remove(surfaceTexture)
            surfaceTexture.release()
            surface.release()
            if (!released) GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released) {
            surfaceOutput.close()
            return
        }
        val surface = surfaceOutput.getSurface(executor) {
            outputs.remove(surfaceOutput)?.egl?.let { egl.destroySurface(it) }
            surfaceOutput.close()
            publishOutputSizes()
        }
        outputs[surfaceOutput] = Output(surface, surfaceOutput.size)
        publishOutputSizes()
    }

    override fun onFrameAvailable(surfaceTexture: SurfaceTexture) {
        if (released) return
        val input = inputs[surfaceTexture] ?: return
        // Always latch the frame, otherwise the camera stalls waiting for the buffer.
        surfaceTexture.updateTexImage()
        if (outputs.isEmpty()) return
        surfaceTexture.getTransformMatrix(texMatrix)
        val timestamp = surfaceTexture.timestamp
        val program = programs.getOrNull(filterIndex) ?: programs.firstOrNull() ?: return
        val time = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1e9 % 3600.0).toFloat()

        for ((surfaceOutput, output) in outputs) {
            val eglSurface = output.egl ?: egl.createWindowSurface(output.surface)?.also { output.egl = it }
                ?: continue
            surfaceOutput.updateTransformMatrix(outMatrix, texMatrix)
            egl.makeCurrent(eglSurface)
            program.draw(input.texture, outMatrix, output.size.width, output.size.height, time)
            if (!egl.swap(eglSurface, timestamp)) {
                Log.w(TAG, "eglSwapBuffers failed, recreating surface on next frame")
                egl.destroySurface(eglSurface)
                output.egl = null
            }
        }
        countFrame()
    }

    private fun countFrame() {
        val now = SystemClock.elapsedRealtimeNanos()
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = now
        frameCount++
        val elapsed = now - fpsWindowStartNs
        if (elapsed >= 1_000_000_000L) {
            val fps = frameCount * 1e9f / elapsed
            _stats.update { it.copy(fps = fps) }
            frameCount = 0
            fpsWindowStartNs = now
        }
    }

    private fun publishOutputSizes() {
        _stats.update { it.copy(outputSizes = outputs.values.map { o -> o.size }) }
    }

    /** Called by the effect when CameraX reports an error from this processor. */
    fun reportError(t: Throwable) {
        _stats.update { it.copy(error = "Effekt-Fehler: ${t.message ?: t.javaClass.simpleName}") }
    }

    fun release() {
        handler.post {
            if (released) return@post
            released = true
            for ((surfaceOutput, output) in outputs) {
                output.egl?.let { egl.destroySurface(it) }
                surfaceOutput.close()
            }
            outputs.clear()
            for ((surfaceTexture, input) in inputs) {
                surfaceTexture.setOnFrameAvailableListener(null)
                surfaceTexture.release()
                input.surface.release()
            }
            inputs.clear()
            programs.forEach { it?.release() }
            programs = emptyList()
            egl.release()
            thread.quitSafely()
        }
    }

    private fun createOesTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private companion object {
        const val TAG = "FilterProcessor"
    }
}
