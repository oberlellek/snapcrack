package io.github.oberlellek.snapcrack.messaging

import android.app.Application
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.data.SecretBox
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import kotlin.random.Random

/** The Android Keystore does not exist under Robolectric; the real app uses KeyVault. */
private object PlainBox : SecretBox {
    override fun seal(plain: ByteArray) = plain
    override fun open(sealed: ByteArray) = sealed
    override fun delete() = Unit
}

/**
 * Two "phones" (two Messenger instances with separate storage) talk to each other through a
 * real server: friendship, a photo snap, opened/screenshot/saved receipts and text chat.
 * Skipped unless SNAPCRACK_TEST_SERVER is set (see ProtocolIntegrationTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MessengerFlowTest {
    private val server = System.getenv("SNAPCRACK_TEST_SERVER").orEmpty()
    private val invite = System.getenv("SNAPCRACK_TEST_INVITE").orEmpty()

    private suspend fun until(what: String, condition: () -> Boolean) {
        try {
            withTimeout(15_000) { while (!condition()) delay(50) }
        } catch (e: Exception) {
            throw AssertionError("Timed out waiting for: $what", e)
        }
    }

    @Test
    fun twoPhonesExchangeSnapsAndMessages() = runBlocking {
        assumeTrue("no test server configured", server.isNotEmpty())
        val context = RuntimeEnvironment.getApplication()
        val anna = Messenger(context, "anna", PlainBox)
        val ben = Messenger(context, "ben", PlainBox)
        val suffix = UUID.randomUUID().toString().take(6)

        anna.register(server, "anna_$suffix", invite).getOrThrow()
        ben.register(server, "ben_$suffix", invite).getOrThrow()
        val annaId = anna.account.value!!.userId
        val benId = ben.account.value!!.userId

        // Leaving a screen cancels what it started; that is not an error and must not show a banner.
        withTimeoutOrNull(1) { anna.refreshFriends() }
        assertNull(anna.problem.value)

        // Friendship
        assertEquals("Anfrage gesendet", anna.requestFriend("ben_$suffix").getOrThrow())
        ben.refreshFriends().getOrThrow()
        ben.acceptRequest(ben.requests.value!!.incoming.single().id).getOrThrow()
        anna.refreshFriends().getOrThrow()
        assertNotNull(anna.db.friend(benId))
        assertNotNull(ben.db.friend(annaId))

        // Anna sends a photo snap with a 5 second timer.
        val photoBytes = Random(3).nextBytes(200_000)
        val photo = File(context.cacheDir, "capture.jpg").apply { writeBytes(photoBytes) }
        anna.sendSnap(photo, isVideo = false, seconds = 5, loop = false, recipientIds = listOf(benId))
        assertTrue("capture is moved into the outbox", !photo.exists())
        until("snap sent") { anna.db.lastItem(benId)?.status == Item.STATUS_SENT }

        // Ben receives it: decrypted, stored locally, acked on the server.
        assertEquals(1, ben.sync().getOrThrow())
        val snap = ben.db.newSnaps(annaId).single()
        assertEquals(5, snap.seconds)
        val snapFile = File(snap.mediaPath!!)
        assertArrayEquals(photoBytes, snapFile.readBytes())
        assertEquals(0, ben.sync().getOrThrow())
        assertEquals(1, ben.db.unreadCount())

        // Ben takes a screenshot, saves it, then finishes watching.
        ben.sendReceipt(annaId, ReceiptPayload.SCREENSHOT, snap.senderMessageId)
        ben.sendReceipt(annaId, ReceiptPayload.SAVED, snap.senderMessageId)
        ben.markSnapViewed(snap)
        // First view: still there for one replay.
        assertEquals(Item.STATUS_REPLAYABLE, ben.db.item(snap.id)!!.status)
        assertTrue("media is kept for one replay", snapFile.exists())
        // Replay: now it is gone for good.
        ben.markSnapViewed(snap)
        assertTrue("media is deleted after the replay", !snapFile.exists())
        assertEquals(Item.STATUS_OPENED, ben.db.item(snap.id)!!.status)
        ben.markSnapViewed(snap) // a third view does nothing
        until("receipts delivered") { ben.db.pendingReceipts().isEmpty() }

        anna.sync().getOrThrow()
        val sent = anna.db.items(benId).single { it.kind == Item.KIND_SNAP }
        assertEquals(Item.STATUS_OPENED, sent.status)
        assertEquals(setOf(ReceiptPayload.SCREENSHOT, ReceiptPayload.SAVED, ReceiptPayload.REPLAYED), sent.flags)

        // A looping video arrives with its loop flag; unreplayed snaps expire after the window.
        val video = File(context.cacheDir, "capture.mp4").apply { writeBytes(Random(5).nextBytes(100_000)) }
        anna.sendSnap(video, isVideo = true, seconds = null, loop = true, recipientIds = listOf(benId))
        until("video sent") { anna.db.lastItem(benId)?.status == Item.STATUS_SENT }
        ben.sync().getOrThrow()
        val videoSnap = ben.db.newSnaps(annaId).single()
        val videoFile = File(videoSnap.mediaPath!!)
        assertTrue(videoSnap.isVideo)
        assertTrue(Messenger.FLAG_LOOP in videoSnap.flags)
        ben.markSnapViewed(videoSnap)
        ben.db.setViewed(videoSnap.id, System.currentTimeMillis() - Messenger.REPLAY_WINDOW_MS - 1)
        ben.expireReplays()
        assertEquals(Item.STATUS_OPENED, ben.db.item(videoSnap.id)!!.status)
        assertTrue("expired replay media is deleted", !videoFile.exists())
        val events = anna.db.items(benId).filter { it.kind == Item.KIND_EVENT }.map { it.text }
        assertTrue(events.toString(), events.any { it!!.contains("Screenshot") })
        assertTrue(events.toString(), events.any { it!!.contains("gespeichert") })

        // Text chat both ways.
        ben.sendText(annaId, "Geiles Foto 😄")
        until("text sent") { ben.db.lastItem(annaId)?.status == Item.STATUS_SENT }
        anna.sync().getOrThrow()
        val received = anna.db.items(benId).last { it.kind == Item.KIND_TEXT }
        assertEquals("Geiles Foto 😄", received.text)
        assertEquals(Item.STATUS_UNREAD, received.status)
        anna.markChatRead(benId)
        assertEquals(0, anna.db.unreadCount())

        // Unfriending deletes the whole chat, on both phones, and nothing more can be sent.
        assertTrue(anna.db.items(benId).isNotEmpty())
        anna.removeFriend(benId).getOrThrow()
        assertNull(anna.db.friend(benId))
        assertTrue(anna.db.items(benId).isEmpty())
        ben.refreshFriends().getOrThrow()
        assertNull(ben.db.friend(annaId))
        assertTrue(ben.db.items(annaId).isEmpty())
        assertTrue("media of the deleted chat is gone", !videoFile.exists())
        ben.sendText(annaId, "Hallo?")
        until("text fails") { ben.db.lastItem(annaId)?.status == Item.STATUS_FAILED }

        // Becoming friends again starts with an empty chat.
        anna.requestFriend("ben_$suffix").getOrThrow()
        ben.refreshFriends().getOrThrow()
        ben.acceptRequest(ben.requests.value!!.incoming.single().id).getOrThrow()
        anna.refreshFriends().getOrThrow()
        assertTrue(anna.db.items(benId).isEmpty())

        // A push wakes a closed app: a brand-new Messenger (account still loading from storage)
        // must still fetch what is waiting, instead of seeing "no account" and doing nothing.
        anna.sendText(benId, "Wach auf")
        until("wake-up text sent") { anna.db.lastItem(benId)?.status == Item.STATUS_SENT }
        val coldBen = Messenger(context, "ben", PlainBox)
        assertEquals(1, coldBen.sync().getOrThrow())
        assertEquals("Wach auf", coldBen.db.items(annaId).last { it.kind == Item.KIND_TEXT }.text)

        anna.deleteAccount().getOrThrow()
        ben.deleteAccount().getOrThrow()
        assertNull(anna.account.value)
    }
}
