package io.github.oberlellek.snapcrack.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.GeneralSecurityException
import kotlin.random.Random

class CryptoTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val anna = Crypto.newIdentity()
    private val ben = Crypto.newIdentity()
    private val eve = Crypto.newIdentity()

    @Test
    fun sealAndOpen() {
        val payload = "Hallo Ben".toByteArray()
        val envelope = Crypto.seal(anna, "anna-id", "ben-id", ben.boxPublicKey, payload)
        val opened = Crypto.open(ben, "anna-id", "ben-id", anna.signPublicKey, envelope)
        assertArrayEquals(payload, opened)
        // The plaintext does not appear in the envelope.
        assertTrue(envelope.decodeToString().indexOf("Hallo") < 0)
    }

    @Test
    fun wrongRecipientCannotOpen() {
        val envelope = Crypto.seal(anna, "anna-id", "ben-id", ben.boxPublicKey, "secret".toByteArray())
        assertRejected { Crypto.open(eve, "anna-id", "ben-id", anna.signPublicKey, envelope) }
    }

    @Test
    fun forgedSenderIsRejected() {
        // Eve encrypts for Ben but claims to be Anna (e.g. a malicious server).
        val envelope = Crypto.seal(eve, "anna-id", "ben-id", ben.boxPublicKey, "fake".toByteArray())
        assertRejected { Crypto.open(ben, "anna-id", "ben-id", anna.signPublicKey, envelope) }
    }

    @Test
    fun envelopeIsBoundToSenderAndRecipient() {
        val envelope = Crypto.seal(anna, "anna-id", "ben-id", ben.boxPublicKey, "hi".toByteArray())
        assertRejected { Crypto.open(ben, "other-id", "ben-id", anna.signPublicKey, envelope) }
        assertRejected { Crypto.open(ben, "anna-id", "someone-else", anna.signPublicKey, envelope) }
    }

    @Test
    fun tamperedEnvelopeIsRejected() {
        val envelope = Crypto.seal(anna, "anna-id", "ben-id", ben.boxPublicKey, "hi".toByteArray())
        envelope[envelope.size / 2] = (envelope[envelope.size / 2].toInt() xor 1).toByte()
        assertRejected { Crypto.open(ben, "anna-id", "ben-id", anna.signPublicKey, envelope) }
    }

    @Test
    fun mediaRoundTrip() {
        val source = tmp.newFile("video.mp4").apply { writeBytes(Random(1).nextBytes(3 * 1024 * 1024 + 17)) }
        val encrypted = tmp.newFile("video.enc")
        val decrypted = tmp.newFile("video.out")
        val key = Crypto.encryptFile(source, encrypted)
        assertNotEquals(source.length(), 0L)
        assertTrue(encrypted.length() > source.length())
        Crypto.decryptFile(key, encrypted, decrypted)
        assertArrayEquals(source.readBytes(), decrypted.readBytes())

        val otherKey = Crypto.encryptFile(source, tmp.newFile("other.enc"))
        assertRejected { Crypto.decryptFile(otherKey, encrypted, tmp.newFile("bad.out")) }
    }

    @Test
    fun identitySurvivesSerialization() {
        val restored = Identity.deserialize(anna.serialize())
        assertArrayEquals(anna.boxPublicKey, restored.boxPublicKey)
        assertArrayEquals(anna.signPublicKey, restored.signPublicKey)
        val envelope = Crypto.seal(ben, "ben-id", "anna-id", anna.boxPublicKey, "x".toByteArray())
        assertArrayEquals("x".toByteArray(), Crypto.open(restored, "ben-id", "anna-id", ben.signPublicKey, envelope))
    }

    @Test
    fun safetyNumberIsSymmetricAndDistinct() {
        val ab = Crypto.safetyNumber(anna.fingerprint, ben.fingerprint)
        assertEquals(ab, Crypto.safetyNumber(ben.fingerprint, anna.fingerprint))
        assertNotEquals(ab, Crypto.safetyNumber(anna.fingerprint, eve.fingerprint))
        assertTrue(ab, Regex("^\\d{5}( \\d{5}){5}$").matches(ab))
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("expected a security exception")
        } catch (_: GeneralSecurityException) {
        } catch (e: java.io.IOException) {
            // Tink's streaming decryption reports authentication failures as IOException.
        }
    }
}
