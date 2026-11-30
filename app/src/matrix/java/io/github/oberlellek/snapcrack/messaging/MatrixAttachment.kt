package io.github.oberlellek.snapcrack.messaging

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted attachments as the Matrix spec defines them ("EncryptedFile", v2): AES-256-CTR with a
 * fresh key per file, SHA-256 over the ciphertext. Only the ciphertext is uploaded; key, IV and
 * hash travel inside the end-to-end encrypted message.
 */
object MatrixAttachment {
    class Keys(val key: ByteArray, val iv: ByteArray, val sha256: ByteArray)

    private val random = SecureRandom()

    /** Encrypts [input] into [output] (streaming, so long videos do not need to fit in memory). */
    fun encrypt(input: File, output: File): Keys {
        val key = ByteArray(32).also(random::nextBytes)
        // 64 random bits, then a 64-bit block counter starting at zero.
        val iv = ByteArray(16).also { random.nextBytes(it); it.fill(0, 8, 16) }
        val cipher = cipher(Cipher.ENCRYPT_MODE, key, iv)
        val digest = MessageDigest.getInstance("SHA-256")
        input.inputStream().use { inp ->
            output.outputStream().buffered().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buffer)
                    if (n < 0) break
                    cipher.update(buffer, 0, n)?.let { digest.update(it); out.write(it) }
                }
                cipher.doFinal()?.let { digest.update(it); out.write(it) }
            }
        }
        return Keys(key, iv, digest.digest())
    }

    /** Decrypts [input] into [output]; fails (and deletes [output]) if the file was altered. */
    fun decrypt(keys: Keys, input: File, output: File) {
        val cipher = cipher(Cipher.DECRYPT_MODE, keys.key, keys.iv)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            input.inputStream().use { inp ->
                output.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        cipher.update(buffer, 0, n)?.let(out::write)
                    }
                    cipher.doFinal()?.let(out::write)
                }
            }
            if (!MessageDigest.isEqual(digest.digest(), keys.sha256)) throw IOException("Attachment hash mismatch")
        } catch (e: Exception) {
            output.delete()
            throw e
        }
    }

    /** The "file" object of a Matrix media message. */
    fun fileJson(url: String, keys: Keys): JsonObject = buildJsonObject {
        put("v", "v2")
        put("url", url)
        putJsonObject("key") {
            put("kty", "oct")
            putJsonArray("key_ops") { add("encrypt"); add("decrypt") }
            put("alg", "A256CTR")
            put("k", Base64.getUrlEncoder().withoutPadding().encodeToString(keys.key))
            put("ext", true)
        }
        put("iv", Base64.getEncoder().withoutPadding().encodeToString(keys.iv))
        putJsonObject("hashes") { put("sha256", Base64.getEncoder().withoutPadding().encodeToString(keys.sha256)) }
    }

    /** Reads URL and keys back from a "file" object (also from other Matrix clients). */
    fun parse(file: JsonObject): Pair<String, Keys> {
        val url = file.getValue("url").jsonPrimitive.content
        val jwk = file.getValue("key").jsonObject
        require(jwk["alg"]?.jsonPrimitive?.content == "A256CTR") { "Unsupported attachment algorithm" }
        val key = decodeBase64(jwk.getValue("k").jsonPrimitive.content)
        val iv = decodeBase64(file.getValue("iv").jsonPrimitive.content)
        val hash = decodeBase64(file.getValue("hashes").jsonObject.getValue("sha256").jsonPrimitive.content)
        require(key.size == 32 && iv.size == 16 && hash.size == 32) { "Invalid attachment keys" }
        return url to Keys(key, iv, hash)
    }

    /** Matrix uses unpadded base64; keys are base64url. Accept every variant. */
    private fun decodeBase64(text: String): ByteArray {
        val normalized = text.trim().trimEnd('=').replace('-', '+').replace('_', '/')
        return Base64.getDecoder().decode(normalized + "=".repeat((4 - normalized.length % 4) % 4))
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv)) }
}
