package io.github.oberlellek.snapcrack.messaging

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random

class MatrixAttachmentTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(name: String, bytes: ByteArray) = File(tmp.root, name).apply { writeBytes(bytes) }

    @Test
    fun encryptsAndDecryptsLargeFiles() {
        val plain = Random(1).nextBytes(3 * 1024 * 1024 + 17) // several buffers, odd length
        val input = file("plain.bin", plain)
        val encrypted = File(tmp.root, "enc.bin")
        val keys = MatrixAttachment.encrypt(input, encrypted)

        assertEquals(plain.size.toLong(), encrypted.length()) // CTR: no padding
        assertFalse("ciphertext differs", plain.contentEquals(encrypted.readBytes()))
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(encrypted.readBytes()), keys.sha256)
        // Lower 64 bits of the IV (the block counter) start at zero, as the spec requires.
        assertTrue(keys.iv.copyOfRange(8, 16).all { it == 0.toByte() })

        val out = File(tmp.root, "out.bin")
        MatrixAttachment.decrypt(keys, encrypted, out)
        assertArrayEquals(plain, out.readBytes())
    }

    @Test
    fun everyFileGetsItsOwnKey() {
        val input = file("p.bin", ByteArray(100))
        val a = MatrixAttachment.encrypt(input, File(tmp.root, "a"))
        val b = MatrixAttachment.encrypt(input, File(tmp.root, "b"))
        assertNotEquals(a.key.toList(), b.key.toList())
        assertNotEquals(a.iv.toList(), b.iv.toList())
    }

    @Test
    fun rejectsTamperedFiles() {
        val encrypted = File(tmp.root, "enc.bin")
        val keys = MatrixAttachment.encrypt(file("p.bin", Random(2).nextBytes(5000)), encrypted)
        val bytes = encrypted.readBytes()
        bytes[1234] = (bytes[1234].toInt() xor 1).toByte()
        encrypted.writeBytes(bytes)
        val out = File(tmp.root, "out.bin")
        try {
            MatrixAttachment.decrypt(keys, encrypted, out)
            fail("tampering was not noticed")
        } catch (e: Exception) {
            assertFalse("no partial output is left behind", out.exists())
        }
    }

    @Test
    fun fileJsonFollowsTheSpecAndRoundTrips() {
        val keys = MatrixAttachment.encrypt(file("p.bin", Random(3).nextBytes(10)), File(tmp.root, "e"))
        val json = MatrixAttachment.fileJson("mxc://example.org/abc", keys)
        assertEquals("v2", json.getValue("v").jsonPrimitive.content)
        val jwk = json.getValue("key").jsonObject
        assertEquals("A256CTR", jwk.getValue("alg").jsonPrimitive.content)
        assertEquals("oct", jwk.getValue("kty").jsonPrimitive.content)
        val k = jwk.getValue("k").jsonPrimitive.content
        assertFalse("unpadded base64url", k.contains('=') || k.contains('+') || k.contains('/'))
        assertFalse(json.getValue("iv").jsonPrimitive.content.contains('='))

        val (url, parsed) = MatrixAttachment.parse(json)
        assertEquals("mxc://example.org/abc", url)
        assertArrayEquals(keys.key, parsed.key)
        assertArrayEquals(keys.iv, parsed.iv)
        assertArrayEquals(keys.sha256, parsed.sha256)
    }

    @Test
    fun acceptsPaddedBase64FromOtherClients() {
        val keys = MatrixAttachment.encrypt(file("p.bin", ByteArray(10)), File(tmp.root, "e"))
        val padded = kotlinx.serialization.json.buildJsonObject {
            put("url", kotlinx.serialization.json.JsonPrimitive("mxc://x/y"))
            put("key", kotlinx.serialization.json.buildJsonObject {
                put("alg", kotlinx.serialization.json.JsonPrimitive("A256CTR"))
                put("k", kotlinx.serialization.json.JsonPrimitive(Base64.getUrlEncoder().encodeToString(keys.key)))
            })
            put("iv", kotlinx.serialization.json.JsonPrimitive(Base64.getEncoder().encodeToString(keys.iv)))
            put("hashes", kotlinx.serialization.json.buildJsonObject {
                put("sha256", kotlinx.serialization.json.JsonPrimitive(Base64.getEncoder().encodeToString(keys.sha256)))
            })
        }
        assertArrayEquals(keys.key, MatrixAttachment.parse(padded).second.key)
    }
}
