package io.github.oberlellek.snapcrack

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** A tombstone built field by field as Android's debuggerd writes it (tombstone.proto). */
class TombstoneTest {
    private class Proto {
        val out = ByteArrayOutputStream()
        private fun varint(value: Long) {
            var v = value
            while (true) {
                if (v and 0x7f.inv().toLong() == 0L) { out.write(v.toInt()); return }
                out.write(((v and 0x7f) or 0x80).toInt())
                v = v ushr 7
            }
        }
        fun int(field: Int, value: Long) = apply { varint((field shl 3).toLong()); varint(value) }
        fun bytes(field: Int, value: ByteArray) = apply { varint(((field shl 3) or 2).toLong()); varint(value.size.toLong()); out.write(value) }
        fun string(field: Int, value: String) = bytes(field, value.encodeToByteArray())
        fun message(field: Int, build: Proto.() -> Unit) = bytes(field, Proto().apply(build).out.toByteArray())
        fun fixed64(field: Int) = apply { varint(((field shl 3) or 1).toLong()); repeat(8) { out.write(0) } }
    }

    private fun frame(function: String, file: String): Proto.() -> Unit = {
        int(1, 0x1234)
        int(2, 0x7000001234)
        string(4, function)
        int(5, 16)
        string(6, file)
    }

    @Test
    fun showsCrashedThreadCauseAndLogs() {
        val tombstone = Proto()
            .int(1, 3) // arch
            .string(2, "samsung/r0sxeea/r0s:16/...")
            .int(5, 24937)
            .int(6, 25001) // tid of the crashing thread
            .message(10) { int(1, 11); string(2, "SIGSEGV"); int(3, 1); string(4, "SEGV_MAPERR"); int(8, 1); int(9, 0) }
            .message(15) { string(1, "null pointer dereference") }
            .message(16) { // an idle thread
                int(1, 24940)
                message(2) { int(1, 24940); string(2, "CXCP-BG-02"); message(4, frame("syscall", "/apex/com.android.runtime/lib64/bionic/libc.so")) }
            }
            .message(16) { // the crashed one
                int(1, 25001)
                message(2) {
                    int(1, 25001)
                    string(2, "tokio-runtime-w")
                    fixed64(6)
                    message(4, frame("matrix_sdk::something::crash", "/data/app/x/lib/arm64/libmatrix_sdk_ffi.so"))
                    message(4, frame("ffi_call", "/data/app/x/lib/arm64/libjnidispatch.so"))
                    // Libraries loaded straight from the APK: no name, only the APK and the build ID.
                    message(4) { int(1, 0x1ce5948); string(6, "/data/app/~~a==/x-b==/base.apk"); string(8, "2ada34f51c2a8de418ca0d8b5784d75d192387fb") }
                }
            }
            .message(18) {
                string(1, "main")
                message(2) { string(1, "t"); int(2, 24937); int(3, 25001); int(4, 6); string(5, "org.matrix.rust.sdk"); string(6, "panicked at something") }
            }
            .out.toByteArray()

        val text = Tombstone.parse(tombstone)!!
        assertTrue(text, text.contains("SIGSEGV (SEGV_MAPERR) an Adresse 0x0"))
        assertTrue(text, text.contains("Ursache: null pointer dereference"))
        assertTrue(text, text.contains("Abgestürzter Thread: tokio-runtime-w (25001)"))
        assertTrue(text, text.contains("#00 pc 0000000000001234  libmatrix_sdk_ffi.so (matrix_sdk::something::crash+16)"))
        assertTrue(text, text.contains("#01 pc 0000000000001234  libjnidispatch.so (ffi_call+16)"))
        assertTrue(text, text.contains("#02 pc 0000000001ce5948  base.apk[2ada34f5]"))
        assertTrue(text, !text.contains("CXCP-BG-02"))
        assertTrue(text, text.contains("E org.matrix.rust.sdk: panicked at something"))
    }

    @Test
    fun notATombstone() {
        assertNull(Tombstone.summarize("----- pid 123 at 2026 -----\nCmd line: x\n".encodeToByteArray()))
    }
}
