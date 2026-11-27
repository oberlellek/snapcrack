package io.github.oberlellek.snapcrack.net

import io.github.oberlellek.snapcrack.crypto.Crypto
import io.github.oberlellek.snapcrack.crypto.Identity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import kotlin.random.Random

/**
 * Runs the real app protocol (keys, envelopes, encrypted files) against a real server.
 * Skipped unless SNAPCRACK_TEST_SERVER points to one, e.g.:
 *
 *   SNAPCRACK_INVITE_CODE=integration-invite SNAPCRACK_DATA_DIR=/tmp/sc go run ./server &
 *   SNAPCRACK_TEST_SERVER=http://127.0.0.1:8080 SNAPCRACK_TEST_INVITE=integration-invite ./gradlew testDebugUnitTest
 */
class ProtocolIntegrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val server = System.getenv("SNAPCRACK_TEST_SERVER").orEmpty()
    private val invite = System.getenv("SNAPCRACK_TEST_INVITE").orEmpty()

    private class Account(val identity: Identity, val id: String, val name: String, val api: ApiClient)

    private suspend fun register(prefix: String): Account {
        val identity = Crypto.newIdentity()
        val name = prefix + UUID.randomUUID().toString().take(8)
        val reg = ApiClient(server).register(name, invite, identity.boxPublicKey, identity.signPublicKey)
        return Account(identity, reg.userId, reg.username, ApiClient(server, reg.token))
    }

    @Test
    fun snapTravelsEncryptedAndDisappearsAfterAck() = runBlocking {
        assumeTrue("no test server configured", server.isNotEmpty())
        assertTrue(ApiClient(server).info().inviteRequired)

        val anna = register("anna")
        val ben = register("ben")

        // Friendship, and Ben gets Anna's keys from the server.
        val request = anna.api.requestFriend(ben.name)
        assertEquals("requested", request.status)
        val incoming = ben.api.friends().incoming.single()
        assertEquals(anna.id, incoming.user.userId)
        ben.api.acceptRequest(incoming.id)
        val annaSeenByBen = ben.api.friends().friends.single { it.userId == anna.id }
        val benSeenByAnna = anna.api.friends().friends.single { it.userId == ben.id }
        assertArrayEquals(anna.identity.signPublicKey, annaSeenByBen.signKey)

        // Anna sends a video snap.
        val video = tmp.newFile("snap.mp4").apply { writeBytes(Random(7).nextBytes(512 * 1024)) }
        val encrypted = tmp.newFile("snap.enc")
        val mediaKey = Crypto.encryptFile(video, encrypted)
        val blobId = anna.api.uploadBlob(encrypted)
        val snapId = UUID.randomUUID().toString()
        val payload = Payload(
            id = snapId, sentAt = System.currentTimeMillis(), type = Payload.TYPE_SNAP,
            snap = SnapPayload(mediaType = "video/mp4", key = mediaKey),
        )
        val envelope = Crypto.seal(anna.identity, anna.id, ben.id, benSeenByAnna.boxKey, Payload.encode(payload))
        anna.api.sendMessages(blobId, listOf(OutgoingEnvelope(ben.id, envelope)))

        // Ben receives, verifies, decrypts.
        val message = ben.api.inbox().single()
        assertEquals(anna.id, message.senderId)
        val opened = Payload.decode(
            Crypto.open(ben.identity, message.senderId, ben.id, annaSeenByBen.signKey, message.envelope),
        )
        assertEquals(snapId, opened.id)
        val downloaded = tmp.newFile("download.enc")
        ben.api.downloadBlob(checkNotNull(message.blobId), downloaded)
        val decrypted = tmp.newFile("download.mp4")
        Crypto.decryptFile(opened.snap!!.key, downloaded, decrypted)
        assertArrayEquals(video.readBytes(), decrypted.readBytes())

        // Ack: gone from the server, file included.
        ben.api.ack(listOf(message.id))
        assertTrue(ben.api.inbox().isEmpty())
        val gone = runCatching { ben.api.downloadBlob(checkNotNull(message.blobId), tmp.newFile("again.enc")) }
        assertEquals(404, (gone.exceptionOrNull() as ApiException).status)

        // Ben sends an "opened" receipt back.
        val receipt = Payload(
            id = UUID.randomUUID().toString(), sentAt = System.currentTimeMillis(), type = Payload.TYPE_RECEIPT,
            receipt = ReceiptPayload(ReceiptPayload.OPENED, snapId),
        )
        ben.api.sendMessages(
            null,
            listOf(OutgoingEnvelope(anna.id, Crypto.seal(ben.identity, ben.id, anna.id, annaSeenByBen.boxKey, Payload.encode(receipt)))),
        )
        val back = anna.api.inbox().single()
        val receiptPayload = Payload.decode(Crypto.open(anna.identity, ben.id, anna.id, benSeenByAnna.signKey, back.envelope))
        assertEquals(ReceiptPayload.OPENED, receiptPayload.receipt!!.kind)
        assertEquals(snapId, checkNotNull(receiptPayload.receipt).ref)
        anna.api.ack(listOf(back.id))

        anna.api.deleteAccount()
        ben.api.deleteAccount()
    }

    @Test
    fun wrongInviteIsRejected() = runBlocking {
        assumeTrue("no test server configured", server.isNotEmpty())
        val identity = Crypto.newIdentity()
        val result = runCatching { ApiClient(server).register("eve" + Random.nextInt(1000, 9999), "wrong", identity.boxPublicKey, identity.signPublicKey) }
        val error = result.exceptionOrNull() as ApiException
        assertEquals(403, error.status)
        assertEquals("invalid_invite", error.code)
    }
}
