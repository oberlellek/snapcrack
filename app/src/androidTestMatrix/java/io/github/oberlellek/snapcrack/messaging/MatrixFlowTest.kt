package io.github.oberlellek.snapcrack.messaging

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.data.SecretBox
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.VerificationState
import java.io.File
import java.util.UUID
import kotlin.random.Random

/** Keys stay in memory; several "devices" in one process must not share the Keystore entry. */
private object PlainBox : SecretBox {
    override fun seal(plain: ByteArray) = plain
    override fun open(sealed: ByteArray) = sealed
    override fun delete() = Unit
}

/**
 * The Matrix version end to end, on a real device or emulator against a real Synapse: two
 * friends exchange texts and a snap, the snap is deleted on the server after viewing, and Anna
 * adds a second device that she confirms by comparing emojis, and a third one with the
 * recovery key.
 *
 * Needs the instrumentation arguments matrixServer (e.g. http://10.0.2.2:8089 from the emulator)
 * and matrixToken (registration token); skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class MatrixFlowTest {
    private val args = InstrumentationRegistry.getArguments()
    private val server = args.getString("matrixServer").orEmpty()
    private val token = args.getString("matrixToken").orEmpty()
    private val password = "correct horse battery"

    private suspend fun until(what: String, timeoutMs: Long = 90_000, condition: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!condition()) delay(200) }
        } catch (e: Exception) {
            throw AssertionError("Timed out waiting for: $what", e)
        }
    }

    @Test
    fun friendsSnapsAndNewDevices() = runBlocking {
        assumeTrue("no Matrix test server configured", server.isNotEmpty())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val run = UUID.randomUUID().toString().take(6)
        fun device(name: String) = Messenger(context, "$name$run", PlainBox).also { it.onForeground() }

        val anna = device("anna")
        var ben = device("ben")
        anna.register(server, "anna_$run", password, token).getOrThrow()
        ben.register(server, "ben_$run", password, token).getOrThrow()
        val annaId = anna.account.value!!.userId
        val benId = ben.account.value!!.userId
        until("first devices are confirmed") {
            anna.security.value.device == VerificationState.VERIFIED && ben.security.value.device == VerificationState.VERIFIED
        }
        val recoveryKey = anna.enableRecovery().getOrThrow()

        // Friendship: an invite to an encrypted direct chat, accepted by Ben. Ben's app is in the
        // background when it comes; a push wakes it (background sync) and he opens the app while
        // that sync is still running - what happened on a real phone when the app crashed.
        ben.onBackground()
        delay(6_000) // the sync stops 5 s after the app went to the background
        assertEquals("Anfrage gesendet", anna.requestFriend("ben_$run").getOrThrow())
        val wakeUp = async(Dispatchers.IO) { ben.sync() }
        delay(1_000)
        ben.onForeground()
        wakeUp.await().getOrThrow()
        // No manual refresh from here on: the lists have to update on their own.
        until("Ben sees the request") { ben.requests.value?.incoming?.isNotEmpty() == true }
        ben.acceptRequest(ben.requests.value!!.incoming.single().id).getOrThrow()
        until("both are friends") { anna.db.friend(benId) != null && ben.db.friend(annaId) != null }

        // Friends compare emojis (verification between two people, through their chat).
        anna.verifyFriend(benId)
        until("Ben is asked") { ben.verification.value is Verification.Incoming }
        assertFalse((ben.verification.value as Verification.Incoming).ownDevice)
        ben.acceptVerification()
        until("both compare emojis", timeoutMs = 20_000) { anna.verification.value is Verification.Compare && ben.verification.value is Verification.Compare }
        assertEquals((anna.verification.value as Verification.Compare).emojis, (ben.verification.value as Verification.Compare).emojis)
        anna.confirmEmojis()
        ben.confirmEmojis()
        // Each step used to wait for the SDK's 30 s long poll (60-90 s in total); now it is quick.
        until("friend verification done", timeoutMs = 20_000) { anna.verification.value == Verification.Done && ben.verification.value == Verification.Done }
        anna.dismissVerification()
        ben.dismissVerification()
        until("they trust each other") { anna.db.friend(benId)?.verified == true && ben.db.friend(annaId)?.verified == true }

        // Text
        anna.sendText(benId, "Hallo Ben")
        until("text sent") { anna.db.lastItem(benId)?.status == Item.STATUS_SENT }
        until("Ben got the text") { ben.db.items(annaId).any { it.kind == Item.KIND_TEXT && it.text == "Hallo Ben" && !it.outgoing } }

        // Snap with a 5 second timer: arrives decrypted, with timer, and is deleted on the server after viewing.
        val photo = Random(3).nextBytes(200_000)
        val capture = File(context.cacheDir, "capture-$run.jpg").apply { writeBytes(photo) }
        anna.sendSnap(capture, isVideo = false, seconds = 5, loop = false, recipientIds = listOf(benId))
        until("snap sent") { anna.db.items(benId).any { it.kind == Item.KIND_SNAP && it.status == Item.STATUS_SENT } }
        until("Ben got the snap") { ben.db.newSnaps(annaId).isNotEmpty() }
        val snap = ben.db.newSnaps(annaId).single()
        assertEquals(5, snap.seconds)
        assertArrayEquals(photo, File(snap.mediaPath!!).readBytes())

        ben.sendReceipt(annaId, ReceiptPayload.SCREENSHOT, snap.senderMessageId)
        ben.markSnapViewed(snap)
        until("Anna sees it was opened") {
            val sent = anna.db.items(benId).single { it.kind == Item.KIND_SNAP }
            sent.status == Item.STATUS_OPENED && ReceiptPayload.SCREENSHOT in sent.flags
        }
        until("the snap is deleted on the server") { ben.redactedForTests.isNotEmpty() }
        val (roomId, eventId) = ben.redactedForTests.single()
        val event = OkHttpClient().newCall(
            Request.Builder().url("${MatrixRest.normalize(server)}_matrix/client/v3/rooms/$roomId/event/$eventId")
                .header("Authorization", "Bearer ${anna.accessTokenForTests()}").build(),
        ).execute().use { Json.parseToJsonElement(it.body.string()).jsonObject }
        assertEquals("no content (ciphertext) left on the server", "{}", event["content"].toString())

        // A second device for Anna: unconfirmed until she compares emojis on her first device.
        val anna2 = device("anna2")
        anna2.login(server, "anna_$run", password).getOrThrow()
        until("the new device is unconfirmed") { anna2.security.value.device == VerificationState.UNVERIFIED }
        anna2.verifyThisDevice()
        until("the first device is asked") { anna.verification.value is Verification.Incoming }
        assertTrue((anna.verification.value as Verification.Incoming).ownDevice)
        anna.acceptVerification()
        until("both show emojis") { anna.verification.value is Verification.Compare && anna2.verification.value is Verification.Compare }
        val emojis = (anna.verification.value as Verification.Compare).emojis
        assertEquals(7, emojis.size)
        assertEquals(emojis, (anna2.verification.value as Verification.Compare).emojis)
        anna.confirmEmojis()
        anna2.confirmEmojis()
        until("verification done") { anna.verification.value == Verification.Done && anna2.verification.value == Verification.Done }
        until("the new device is confirmed") { anna2.security.value.device == VerificationState.VERIFIED }
        anna.dismissVerification()
        anna2.dismissVerification()

        // Both of Anna's devices get Ben's messages, and see what the other one sent.
        until("second device knows Ben") { anna2.refreshFriends(); anna2.db.friend(benId) != null }
        ben.sendText(annaId, "An beide Geräte")
        until("both devices got it") {
            listOf(anna, anna2).all { d -> d.db.items(benId).any { !it.outgoing && it.text == "An beide Geräte" } }
        }
        anna2.sendText(benId, "Vom zweiten Gerät")
        until("first device shows its own message from the second") {
            anna.db.items(benId).any { it.outgoing && it.text == "Vom zweiten Gerät" }
        }
        until("Ben got it") { ben.db.items(annaId).any { !it.outgoing && it.text == "Vom zweiten Gerät" } }

        // A snap viewed on one device is gone on the other too.
        val second = File(context.cacheDir, "second-$run.jpg").apply { writeBytes(Random(4).nextBytes(50_000)) }
        ben.sendSnap(second, isVideo = false, seconds = 3, loop = false, recipientIds = listOf(annaId))
        until("both of Anna's devices got the snap") { anna.db.newSnaps(benId).isNotEmpty() && anna2.db.newSnaps(benId).isNotEmpty() }
        anna.markSnapViewed(anna.db.newSnaps(benId).single())
        until("viewed on the other device as well") { anna2.db.newSnaps(benId).isEmpty() }

        // A third device, confirmed with the recovery key instead.
        val anna3 = device("anna3")
        anna3.login(server, "anna_$run", password).getOrThrow()
        until("third device unconfirmed") { anna3.security.value.device == VerificationState.UNVERIFIED }
        anna3.recover(recoveryKey).getOrThrow()
        until("third device confirmed") { anna3.security.value.device == VerificationState.VERIFIED }
        val devices = anna.devices().getOrThrow()
        assertEquals(3, devices.size)

        // Ben signs out of his only device. What Anna sends meanwhile, no device of his gets a key
        // for - not even his backup. After signing in again the chat says so instead of leaving
        // the message out without a word.
        val benRecoveryKey = ben.enableRecovery().getOrThrow()
        ben.logout().getOrThrow()
        anna.sendText(benId, "Während Ben weg ist")
        until("sent while Ben is away") {
            anna.db.items(benId).any { it.outgoing && it.text == "Während Ben weg ist" && it.status == Item.STATUS_SENT }
        }
        ben = device("ben2")
        ben.login(server, "ben_$run", password).getOrThrow()
        ben.recover(benRecoveryKey).getOrThrow()
        until("Ben's chat says a message cannot be read", timeoutMs = 120_000) {
            ben.db.items(annaId).any { it.kind == Item.KIND_EVENT && it.text.orEmpty().contains("kann hier nicht gelesen werden") }
        }
        assertTrue(ben.db.items(annaId).none { it.text == "Während Ben weg ist" })

        // Ben lost all his devices and resets his identity (with his password): Anna, who had
        // verified him, sees that his identity changed.
        ben.resetIdentity(password).getOrThrow()
        until("Anna notices Ben's new identity") { anna.refreshFriends(); anna.db.friend(benId)?.keyChanged == true }

        // Unfriending deletes the chat everywhere.
        ben.removeFriend(annaId).getOrThrow()
        assertTrue(ben.db.items(annaId).isEmpty())
        until("Anna's devices dropped the chat") {
            anna.refreshFriends()
            anna2.refreshFriends()
            listOf(anna, anna2).all { it.db.friend(benId) == null && it.db.items(benId).isEmpty() }
        }

        assertNotNull(anna3.logout().getOrThrow())
        listOf(anna, anna2, ben).forEach { it.logout() }
    }
}
