package io.github.oberlellek.snapcrack.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.oberlellek.snapcrack.crypto.Identity
import io.github.oberlellek.snapcrack.net.Base64Bytes
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The logged-in account on this phone. The identity holds the private keys. */
class Account(
    val serverUrl: String,
    val userId: String,
    val username: String,
    val token: String,
    val identity: Identity,
)

/** Encrypts small secrets at rest. */
interface SecretBox {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
    fun delete()
}

/**
 * Encrypts small secrets with a key that lives in the Android Keystore (hardware backed where
 * available), so private keys and the login token are never stored in plain text.
 */
object KeyVault : SecretBox {
    private const val ALIAS = "snapcrack_vault"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val iv = cipher.iv
        return byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(plain)
    }

    override fun open(sealed: ByteArray): ByteArray {
        val ivLength = sealed[0].toInt()
        val iv = sealed.copyOfRange(1, 1 + ivLength)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        }
        return cipher.doFinal(sealed, 1 + ivLength, sealed.size - 1 - ivLength)
    }

    override fun delete() {
        runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS) }
    }
}

class AccountStore(context: Context, fileName: String = "account.bin", private val box: SecretBox = KeyVault) {
    private val file = File(context.filesDir, fileName)
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Stored(
        val serverUrl: String,
        val userId: String,
        val username: String,
        val token: String,
        @Serializable(with = Base64Bytes::class) val identity: ByteArray,
    )

    fun load(): Account? {
        if (!file.exists()) return null
        return runCatching {
            val stored = json.decodeFromString<Stored>(box.open(file.readBytes()).decodeToString())
            Account(stored.serverUrl, stored.userId, stored.username, stored.token, Identity.deserialize(stored.identity))
        }.getOrNull()
    }

    fun save(account: Account) {
        val stored = Stored(account.serverUrl, account.userId, account.username, account.token, account.identity.serialize())
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(box.seal(json.encodeToString(stored).encodeToByteArray()))
        check(tmp.renameTo(file)) { "Could not store account" }
    }

    fun clear() {
        file.delete()
        box.delete()
    }
}
