package io.github.oberlellek.snapcrack.camera.gl

import android.opengl.GLES11Ext
import android.opengl.GLES20
import io.github.oberlellek.snapcrack.camera.filter.Filter
import io.github.oberlellek.snapcrack.camera.filter.FilterShaders
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** A compiled shader program for one [Filter]. Must only be used from the GL thread. */
internal class FilterProgram private constructor(private val handle: Int) {
    private val aPosition = GLES20.glGetAttribLocation(handle, "aPosition")
    private val aTexCoord = GLES20.glGetAttribLocation(handle, "aTexCoord")
    private val uTexMatrix = GLES20.glGetUniformLocation(handle, "uTexMatrix")
    private val uTexture = GLES20.glGetUniformLocation(handle, "uTexture")
    private val uTime = GLES20.glGetUniformLocation(handle, "uTime")
    private val uSize = GLES20.glGetUniformLocation(handle, "uSize")

    fun draw(oesTexture: Int, texMatrix: FloatArray, width: Int, height: Int, timeSeconds: Float) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(handle)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uTime, timeSeconds)
        GLES20.glUniform2f(uSize, width.toFloat(), height.toFloat())

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, VERTICES)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, TEX_COORDS)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    fun release() {
        GLES20.glDeleteProgram(handle)
    }

    companion object {
        private val VERTICES = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val TEX_COORDS = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        fun create(filter: Filter): FilterProgram {
            val vs = compile(GLES20.GL_VERTEX_SHADER, FilterShaders.VERTEX)
            val fs = try {
                compile(GLES20.GL_FRAGMENT_SHADER, FilterShaders.fragment(filter))
            } catch (e: RuntimeException) {
                GLES20.glDeleteShader(vs)
                throw e
            }
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            val status = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
            if (status[0] != GLES20.GL_TRUE) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                throw IllegalStateException("Linking '${filter.id}' failed: $log")
            }
            return FilterProgram(program)
        }

        private fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw IllegalStateException("Shader compile failed: $log")
            }
            return shader
        }

        private fun floatBuffer(vararg values: Float): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .apply { put(values); position(0) }
    }
}
