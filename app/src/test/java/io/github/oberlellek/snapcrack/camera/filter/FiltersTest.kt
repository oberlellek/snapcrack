package io.github.oberlellek.snapcrack.camera.filter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FiltersTest {
    @Test
    fun firstFilterIsOriginal() {
        assertEquals("original", Filters.all.first().id)
    }

    @Test
    fun idsAndNamesAreUnique() {
        assertEquals(Filters.all.size, Filters.all.map { it.id }.toSet().size)
        assertEquals(Filters.all.size, Filters.all.map { it.displayName }.toSet().size)
    }

    @Test
    fun everyFragmentShaderIsWellFormed() {
        for (filter in Filters.all) {
            val source = FilterShaders.fragment(filter)
            // The extension directive must come before anything else in GLSL ES 1.00.
            assertTrue(filter.id, source.startsWith("#extension GL_OES_EGL_image_external : require"))
            assertTrue(filter.id, "vec4 applyFilter(vec2 uv)" in source)
            assertTrue(filter.id, "void main()" in source)
            assertEquals(filter.id, source.count { it == '{' }, source.count { it == '}' })
            assertEquals(filter.id, source.count { it == '(' }, source.count { it == ')' })
            // "filter" and "sample" are reserved words on some GLSL compilers.
            assertFalse(filter.id, Regex("\\b(filter|sample)\\b").containsMatchIn(source))
        }
    }
}

/**
 * Writes every shader to app/build/shaders so CI can check them with a real GLSL compiler
 * (glslangValidator). A broken shader would otherwise only show up on a phone.
 */
class ShaderDumpTest {
    @Test
    fun dumpShaders() {
        val dir = java.io.File("build/shaders").apply { mkdirs() }
        java.io.File(dir, "vertex.vert").writeText("#version 100\n" + FilterShaders.VERTEX)
        for (filter in Filters.all) {
            java.io.File(dir, "${filter.id}.frag").writeText("#version 100\n" + FilterShaders.fragment(filter))
        }
        assertEquals(Filters.all.size + 1, dir.listFiles()!!.size)
    }
}
