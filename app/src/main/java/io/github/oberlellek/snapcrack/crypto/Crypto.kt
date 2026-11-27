package io.github.oberlellek.snapcrack.crypto

import com.google.crypto.tink.Configuration
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.PublicKeyVerify
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.signature.PredefinedSignatureParameters
import com.google.crypto.tink.signature.SignatureConfig
import com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Locale

/**
 * End-to-end encryption for Snapcrack. Pure JVM code (no Android APIs) so it can be unit tested.
 *
 * - Every account has two key pairs: an HPKE key (X25519, HKDF-SHA256, ChaCha20-Poly1305) to
 *   receive messages, and an Ed25519 key to sign what it sends.
 * - A message ("envelope") is signed by the sender, then encrypted for exactly one recipient.
 *   The signature covers sender and recipient IDs, so it cannot be replayed to someone else.
 * - Photos and videos are encrypted once with a fresh random key (streaming AES-256-GCM). That
 *   key travels inside the envelopes, so the file is uploaded only once for all recipients.
 */
object Crypto {
    init {
        HybridConfig.register()
        SignatureConfig.register()
        StreamingAeadConfig.register()
    }

    /** Touching the object runs the Tink registration in `init`. */
    fun ensureRegistered() = Unit

    internal val config: Configuration = RegistryConfiguration.get()

    private const val VERSION: Byte = 1
    private const val CONTEXT = "snapcrack/v1"
    private val MEDIA_AD = "snapcrack-media/v1".toByteArray()

    private val HPKE: HpkeParameters = HpkeParameters.builder()
        .setKemId(HpkeParameters.KemId.DHKEM_X25519_HKDF_SHA256)
        .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
        .setAeadId(HpkeParameters.AeadId.CHACHA20_POLY1305)
        .setVariant(HpkeParameters.Variant.NO_PREFIX)
        .build()

    fun newIdentity(): Identity = Identity(
        box = KeysetHandle.generateNew(HPKE, config),
        sign = KeysetHandle.generateNew(PredefinedSignatureParameters.ED25519WithRawOutput, config),
    )

    /**
     * Signs [payload] as [senderId] and encrypts it so only [recipientId] (owner of
     * [recipientBoxKey]) can read it.
     */
    fun seal(sender: Identity, senderId: String, recipientId: String, recipientBoxKey: ByteArray, payload: ByteArray): ByteArray {
        val signature = sender.signer.sign(signedData(senderId, recipientId, payload))
        val plain = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.writeShort(signature.size)
                it.write(signature)
                it.write(payload)
            }
        }.toByteArray()
        val encrypter = TinkProtoKeysetFormat.parseKeysetWithoutSecret(recipientBoxKey, config)
            .getPrimitive(Crypto.config, HybridEncrypt::class.java)
        val ciphertext = encrypter.encrypt(plain, contextInfo(senderId, recipientId))
        return byteArrayOf(VERSION) + ciphertext
    }

    /**
     * Decrypts an envelope addressed to [recipientId] and checks that [senderId] (owner of
     * [senderSignKey]) really wrote it. Throws [GeneralSecurityException] otherwise.
     */
    fun open(recipient: Identity, senderId: String, recipientId: String, senderSignKey: ByteArray, envelope: ByteArray): ByteArray {
        if (envelope.isEmpty() || envelope[0] != VERSION) throw GeneralSecurityException("Unknown envelope version")
        val plain = recipient.decrypter.decrypt(envelope.copyOfRange(1, envelope.size), contextInfo(senderId, recipientId))
        val input = DataInputStream(plain.inputStream())
        val sigLength = input.readUnsignedShort()
        if (sigLength > plain.size - 2) throw GeneralSecurityException("Malformed envelope")
        val signature = ByteArray(sigLength).also { input.readFully(it) }
        val payload = plain.copyOfRange(2 + sigLength, plain.size)
        TinkProtoKeysetFormat.parseKeysetWithoutSecret(senderSignKey, config)
            .getPrimitive(Crypto.config, PublicKeyVerify::class.java)
            .verify(signature, signedData(senderId, recipientId, payload))
        return payload
    }

    /** Encrypts [source] into [target] with a fresh key, which is returned (serialized keyset). */
    fun encryptFile(source: File, target: File): ByteArray {
        val keyset = KeysetHandle.generateNew(PredefinedStreamingAeadParameters.AES256_GCM_HKDF_1MB, config)
        val aead = keyset.getPrimitive(Crypto.config, StreamingAead::class.java)
        target.outputStream().use { out ->
            aead.newEncryptingStream(out, MEDIA_AD).use { enc -> source.inputStream().use { it.copyTo(enc) } }
        }
        return TinkProtoKeysetFormat.serializeKeyset(keyset, InsecureSecretKeyAccess.get(), config)
    }

    fun decryptFile(key: ByteArray, source: File, target: File) {
        val aead = TinkProtoKeysetFormat.parseKeyset(key, InsecureSecretKeyAccess.get(), config)
            .getPrimitive(Crypto.config, StreamingAead::class.java)
        target.outputStream().use { out ->
            aead.newDecryptingStream(source.inputStream(), MEDIA_AD).use { it.copyTo(out) }
        }
    }

    /** Short fingerprint of one account's public keys. */
    fun fingerprint(boxKey: ByteArray, signKey: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run {
            update(CONTEXT.toByteArray())
            update(ByteBuffer.allocate(4).putInt(boxKey.size).array())
            update(boxKey)
            update(signKey)
            digest()
        }

    /**
     * "Sicherheitsnummer" for a pair of accounts: the same 30 digits on both phones. If they
     * match when compared in person, nobody (not even the server) swapped the keys.
     */
    fun safetyNumber(a: ByteArray, b: ByteArray): String {
        val (first, second) = if (compare(a, b) <= 0) a to b else b to a
        val digest = MessageDigest.getInstance("SHA-256").run {
            update(first)
            update(second)
            digest()
        }
        return (0 until 6).joinToString(" ") { group ->
            var value = 0L
            for (i in 0 until 5) value = (value shl 8) or (digest[group * 5 + i].toLong() and 0xff)
            String.format(Locale.ROOT, "%05d", value % 100_000)
        }
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    private fun contextInfo(senderId: String, recipientId: String) = "$CONTEXT|$senderId|$recipientId".toByteArray()

    private fun signedData(senderId: String, recipientId: String, payload: ByteArray): ByteArray =
        "$CONTEXT\u0000$senderId\u0000$recipientId\u0000".toByteArray() + payload
}

/** The private keys of this device. Keep [serialize] output secret. */
class Identity(private val box: KeysetHandle, private val sign: KeysetHandle) {
    val boxPublicKey: ByteArray = TinkProtoKeysetFormat.serializeKeysetWithoutSecret(box.publicKeysetHandle, Crypto.config)
    val signPublicKey: ByteArray = TinkProtoKeysetFormat.serializeKeysetWithoutSecret(sign.publicKeysetHandle, Crypto.config)
    val fingerprint: ByteArray get() = Crypto.fingerprint(boxPublicKey, signPublicKey)

    internal val signer: PublicKeySign by lazy { sign.getPrimitive(Crypto.config, PublicKeySign::class.java) }
    internal val decrypter: HybridDecrypt by lazy { box.getPrimitive(Crypto.config, HybridDecrypt::class.java) }

    fun serialize(): ByteArray {
        val boxBytes = TinkProtoKeysetFormat.serializeKeyset(box, InsecureSecretKeyAccess.get(), Crypto.config)
        val signBytes = TinkProtoKeysetFormat.serializeKeyset(sign, InsecureSecretKeyAccess.get(), Crypto.config)
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use {
                it.writeInt(boxBytes.size)
                it.write(boxBytes)
                it.writeInt(signBytes.size)
                it.write(signBytes)
            }
        }.toByteArray()
    }

    companion object {
        init {
            Crypto.ensureRegistered()
        }

        fun deserialize(bytes: ByteArray): Identity {
            val input = DataInputStream(bytes.inputStream())
            val box = ByteArray(input.readInt()).also { input.readFully(it) }
            val sign = ByteArray(input.readInt()).also { input.readFully(it) }
            return Identity(
                TinkProtoKeysetFormat.parseKeyset(box, InsecureSecretKeyAccess.get(), Crypto.config),
                TinkProtoKeysetFormat.parseKeyset(sign, InsecureSecretKeyAccess.get(), Crypto.config),
            )
        }
    }
}
