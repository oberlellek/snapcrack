package io.github.oberlellek.snapcrack.messaging

import android.content.Context
import android.util.Log
import io.github.oberlellek.snapcrack.crypto.Crypto
import io.github.oberlellek.snapcrack.data.Account
import io.github.oberlellek.snapcrack.data.AccountStore
import io.github.oberlellek.snapcrack.data.Db
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.data.KeyVault
import io.github.oberlellek.snapcrack.data.SecretBox
import io.github.oberlellek.snapcrack.net.ApiClient
import io.github.oberlellek.snapcrack.net.ApiException
import io.github.oberlellek.snapcrack.net.FriendsResponse
import io.github.oberlellek.snapcrack.net.OutgoingEnvelope
import io.github.oberlellek.snapcrack.net.Payload
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import io.github.oberlellek.snapcrack.net.SnapPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.sse.EventSource
import java.io.File
import java.util.UUID

/**
 * Sends and receives everything. All content is encrypted here before it leaves the phone and
 * decrypted here after it arrives; the server only relays opaque envelopes.
 */
class Messenger(
    private val context: Context,
    /** Separates storage, so tests can run two "phones" in one process. */
    private val profile: String = "",
    secrets: SecretBox = KeyVault,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accounts = AccountStore(context, "account$profile.bin", secrets)
    private val syncMutex = Mutex()
    val db = Db(context, "snapcrack$profile.db")

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account

    /** Bumped after every local change so screens can reload. */
    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    private val _requests = MutableStateFlow<FriendsResponse?>(null)
    val requests: StateFlow<FriendsResponse?> = _requests

    /** Last problem worth showing in the UI (network down, server error, ...). */
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem

    @Volatile
    var inForeground = false
        private set

    private var events: EventSource? = null
    private var liveJob: Job? = null

    private val snapsDir get() = File(context.filesDir, "snaps$profile").apply { mkdirs() }
    private val outboxDir get() = File(context.filesDir, "outbox$profile").apply { mkdirs() }
    private val tempDir get() = File(context.cacheDir, "transfer$profile").apply { mkdirs() }

    /**
     * The account is loaded in the background (Keystore and key parsing are slow). Anything that
     * may run right after a cold start - e.g. the sync after a push woke the app - waits for it.
     */
    private val accountLoaded = CompletableDeferred<Unit>()

    init {
        scope.launch {
            try {
                // Do not overwrite an account that was registered while this was loading.
                _account.compareAndSet(null, accounts.load())
            } finally {
                accountLoaded.complete(Unit)
            }
            if (_account.value != null) uploadPushEndpoint()
            if (inForeground) startLive()
        }
    }

    private fun changed() {
        _version.value++
    }

    private fun api(account: Account) = ApiClient(account.serverUrl, account.token)

    /** A German, user-facing explanation of what went wrong. */
    fun describe(e: Throwable): String = explain(e)

    private fun explain(e: Throwable): String = when (e) {
        is ApiException -> e.message ?: "Serverfehler"
        is java.net.UnknownHostException ->
            "Server nicht gefunden. Prüfe die Adresse und die Internetverbindung. Unter GrapheneOS muss " +
                "Snapcrack die Berechtigung „Netzwerk“ haben."
        is java.net.ConnectException, is java.net.SocketTimeoutException ->
            "Server antwortet nicht. Läuft er, und stimmt die Adresse?"
        is javax.net.ssl.SSLException -> "Sichere Verbindung fehlgeschlagen (Zertifikat?): ${e.message}"
        is java.io.IOException -> "Verbindungsproblem: ${e.message ?: e.javaClass.simpleName}"
        else -> e.message ?: e.javaClass.simpleName
    }

    // --- account ---

    suspend fun register(serverUrl: String, username: String, inviteCode: String): Result<Unit> = attempt {
        withContext(Dispatchers.IO) {
            val identity = Crypto.newIdentity()
            val reg = ApiClient(serverUrl).register(username.trim().lowercase(), inviteCode.trim(), identity.boxPublicKey, identity.signPublicKey)
            val account = Account(ApiClient.normalizeServerUrl(serverUrl), reg.userId, reg.username, reg.token, identity)
            accounts.save(account)
            db.wipe()
            _account.value = account
        }
        uploadPushEndpoint()
        refreshFriends()
        if (inForeground) startLive()
    }

    suspend fun deleteAccount(): Result<Unit> = attempt {
        val account = _account.value ?: return@attempt
        withContext(Dispatchers.IO) {
            runCatching { api(account).deleteAccount() }.onFailure { e ->
                // 401 means the account is already gone on the server.
                if (!(e is ApiException && e.status == 401)) throw e
            }
            wipeLocal()
        }
    }

    private fun wipeLocal() {
        stopLive()
        accounts.clear()
        db.wipe()
        snapsDir.deleteRecursively()
        outboxDir.deleteRecursively()
        _account.value = null
        _requests.value = null
        changed()
    }

    /** Called when the push distributor hands out a new endpoint (or removes it). */
    fun pushEndpointChanged() {
        scope.launch { uploadPushEndpoint() }
    }

    private suspend fun uploadPushEndpoint() {
        val account = _account.value ?: return
        runCatching { api(account).setPushEndpoint(Push.endpoint(context)) }
            .onFailure { Log.w(TAG, "Could not register push endpoint", it) }
    }

    // --- foreground / live updates ---

    fun onForeground() {
        inForeground = true
        scope.launch { expireReplays() }
        startLive()
    }

    fun onBackground() {
        inForeground = false
        stopLive()
    }

    private fun startLive() {
        val account = _account.value ?: return
        liveJob?.cancel()
        liveJob = scope.launch {
            refreshFriends()
            syncNow()
            var backoff = 2_000L
            while (inForeground && _account.value === account) {
                val closed = Job()
                val source = api(account).events(
                    onEvent = { kind ->
                        backoff = 2_000L
                        scope.launch { if (kind == "friends") refreshFriends() else syncNow() }
                    },
                    onClosed = { closed.complete() },
                )
                events = source
                try {
                    closed.join()
                } finally {
                    source.cancel()
                    events = null
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
                // Catch up on anything missed while disconnected.
                syncNow()
            }
        }
    }

    private fun stopLive() {
        liveJob?.cancel()
        liveJob = null
        events?.cancel()
        events = null
    }

    // --- friends ---

    /** Refresh started by a screen; keeps running if the screen is closed meanwhile. */
    fun refreshFriendsNow() {
        scope.launch { refreshFriends() }
    }

    suspend fun refreshFriends(): Result<Unit> = attempt {
        accountLoaded.await()
        val account = _account.value ?: return@attempt
        val response = api(account).friends()
        val existing = db.friends(activeOnly = false).associateBy { it.userId }
        for (f in response.friends) {
            val old = existing[f.userId]
            val keysChanged = old != null && (!old.boxKey.contentEquals(f.boxKey) || !old.signKey.contentEquals(f.signKey))
            db.upsertFriend(
                Friend(
                    userId = f.userId,
                    username = f.username,
                    boxKey = f.boxKey,
                    signKey = f.signKey,
                    verified = !keysChanged && old?.verified == true,
                    keyChanged = keysChanged || old?.keyChanged == true,
                    active = true,
                    lastActivity = maxOf(old?.lastActivity ?: 0L, f.since),
                ),
            )
            if (keysChanged) {
                addEvent(f.userId, "Die Sicherheitsnummer von ${f.username} hat sich geändert. Vergleicht sie neu.")
            }
        }
        // Friendship ended (by either side): the whole chat goes, on both phones.
        val current = response.friends.map { it.userId }.toSet()
        existing.values.filter { it.userId !in current }.forEach { purgePeer(it.userId) }
        _requests.value = response
        changed()
    }.onFailure { _problem.value = explain(it) }

    suspend fun requestFriend(username: String): Result<String> = attempt {
        val account = _account.value ?: error("Nicht angemeldet")
        val result = api(account).requestFriend(username.trim().lowercase())
        refreshFriends()
        if (result.status == "accepted") "Ihr seid jetzt befreundet" else "Anfrage gesendet"
    }

    suspend fun acceptRequest(id: String): Result<Unit> = friendAction { it.acceptRequest(id) }
    suspend fun deleteRequest(id: String): Result<Unit> = friendAction { it.deleteRequest(id) }
    /** Ends the friendship and deletes the complete chat with this person on this phone. */
    suspend fun removeFriend(userId: String): Result<Unit> = attempt {
        val account = _account.value ?: error("Nicht angemeldet")
        try {
            api(account).removeFriend(userId)
        } catch (e: ApiException) {
            if (e.status != 404) throw e // 404: the other side already ended it
        }
        purgePeer(userId)
        changed()
        refreshFriends()
    }

    private fun purgePeer(peerId: String) {
        val items = db.items(peerId)
        db.deleteItems(peerId)
        db.deleteReceiptsFor(peerId)
        db.deleteFriend(peerId)
        // Media of this chat (unopened snaps, failed sends) unless another chat still needs it.
        items.mapNotNull { it.mediaPath }.distinct().forEach { path ->
            if (db.failedItemsUsing(path) == 0) File(path).delete()
        }
        Notifier.cancel(context, peerId)
    }

    private suspend fun friendAction(action: suspend (ApiClient) -> Unit): Result<Unit> = attempt {
        val account = _account.value ?: error("Nicht angemeldet")
        action(api(account))
        refreshFriends()
    }

    fun setVerified(userId: String, verified: Boolean) {
        db.setVerified(userId, verified)
        changed()
    }

    // --- sending ---

    /**
     * Sends a photo or video to several friends. The file is moved into the outbox right away,
     * encrypted once, uploaded once and announced to each recipient with their own envelope.
     */
    fun sendSnap(source: File, isVideo: Boolean, seconds: Int?, loop: Boolean, recipientIds: List<String>) {
        if (_account.value == null || recipientIds.isEmpty()) return
        val file = File(outboxDir, UUID.randomUUID().toString() + if (isVideo) ".mp4" else ".jpg")
        if (!source.renameTo(file)) {
            source.copyTo(file, overwrite = true)
            source.delete()
        }
        val mediaType = if (isVideo) "video/mp4" else "image/jpeg"
        val now = System.currentTimeMillis()
        val itemIds = recipientIds.associateWith { UUID.randomUUID().toString() }
        for ((peer, id) in itemIds) {
            db.insertItem(
                Item(
                    id = id, peerId = peer, outgoing = true, kind = Item.KIND_SNAP, mediaType = mediaType,
                    mediaPath = file.path, seconds = seconds, status = Item.STATUS_SENDING, createdAt = now,
                    flags = if (loop) setOf(FLAG_LOOP) else emptySet(),
                ),
            )
            db.touch(peer, now)
        }
        changed()
        scope.launch { deliverSnap(file, mediaType, seconds, loop, itemIds) }
    }

    fun retry(item: Item) {
        if (!item.outgoing || item.status != Item.STATUS_FAILED) return
        db.setStatus(item.id, Item.STATUS_SENDING)
        changed()
        scope.launch {
            when (item.kind) {
                Item.KIND_SNAP -> {
                    val file = item.mediaPath?.let(::File)
                    if (file == null || !file.exists()) {
                        db.setStatus(item.id, Item.STATUS_FAILED)
                        _problem.value = "Die Datei für diesen Snap gibt es nicht mehr"
                        changed()
                    } else {
                        deliverSnap(file, item.mediaType ?: "image/jpeg", item.seconds, FLAG_LOOP in item.flags, mapOf(item.peerId to item.id))
                    }
                }
                Item.KIND_TEXT -> deliverText(item)
            }
        }
    }

    private suspend fun deliverSnap(file: File, mediaType: String, seconds: Int?, loop: Boolean, itemIds: Map<String, String>) {
        val account = _account.value ?: return
        val encrypted = File(tempDir, "up-" + UUID.randomUUID())
        try {
            val key = Crypto.encryptFile(file, encrypted)
            val api = api(account)
            val blobId = api.uploadBlob(encrypted)
            val envelopes = itemIds.mapNotNull { (peer, id) ->
                val friend = db.friend(peer) ?: return@mapNotNull null
                val payload = Payload(
                    id = id, sentAt = System.currentTimeMillis(), type = Payload.TYPE_SNAP,
                    snap = SnapPayload(mediaType = mediaType, key = key, seconds = seconds, loop = loop),
                )
                OutgoingEnvelope(peer, Crypto.seal(account.identity, account.userId, peer, friend.boxKey, Payload.encode(payload)))
            }
            api.sendMessages(blobId, envelopes)
            itemIds.values.forEach {
                db.setStatus(it, Item.STATUS_SENT)
                db.setMedia(it, null)
            }
        } catch (e: CancellationException) {
            itemIds.values.forEach { db.setStatus(it, Item.STATUS_FAILED) }
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Sending snap failed", e)
            itemIds.values.forEach { db.setStatus(it, Item.STATUS_FAILED) }
            _problem.value = "Snap nicht gesendet: ${explain(e)}"
        } finally {
            encrypted.delete()
            // Keep the original only while some recipient still needs a retry.
            if (db.failedItemsUsing(file.path) == 0) file.delete()
            changed()
        }
    }

    fun sendText(peerId: String, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _account.value == null) return
        val now = System.currentTimeMillis()
        val item = Item(
            id = UUID.randomUUID().toString(), peerId = peerId, outgoing = true, kind = Item.KIND_TEXT,
            text = trimmed, status = Item.STATUS_SENDING, createdAt = now,
        )
        db.insertItem(item)
        db.touch(peerId, now)
        changed()
        scope.launch { deliverText(item) }
    }

    private suspend fun deliverText(item: Item) {
        val result = sendPayload(
            item.peerId,
            Payload(id = item.id, sentAt = item.createdAt, type = Payload.TYPE_TEXT, text = item.text),
        )
        db.setStatus(item.id, if (result.isSuccess) Item.STATUS_SENT else Item.STATUS_FAILED)
        result.onFailure { _problem.value = "Nachricht nicht gesendet: ${explain(it)}" }
        changed()
    }

    /** Tells the sender that their snap was opened, screenshotted or saved. Queued if offline. */
    fun sendReceipt(peerId: String, kind: String, ref: String) {
        db.queueReceipt(peerId, kind, ref)
        scope.launch { flushReceipts() }
    }

    private suspend fun flushReceipts() {
        for (receipt in db.pendingReceipts()) {
            val result = sendPayload(
                receipt.peerId,
                Payload(
                    id = UUID.randomUUID().toString(), sentAt = System.currentTimeMillis(), type = Payload.TYPE_RECEIPT,
                    receipt = ReceiptPayload(receipt.kind, receipt.ref),
                ),
            )
            val permanent = (result.exceptionOrNull() as? ApiException)?.status in setOf(400, 403, 404)
            if (result.isSuccess || permanent) db.removeReceipt(receipt.id) else return
        }
    }

    private suspend fun sendPayload(peerId: String, payload: Payload): Result<Unit> = attempt {
        val account = _account.value ?: error("Nicht angemeldet")
        val friend = db.friend(peerId) ?: error("Unbekannter Kontakt")
        val envelope = Crypto.seal(account.identity, account.userId, peerId, friend.boxKey, Payload.encode(payload))
        api(account).sendMessages(null, listOf(OutgoingEnvelope(peerId, envelope)))
    }

    // --- viewing ---

    /**
     * A received snap was watched. The first time it stays available for one replay (for
     * [REPLAY_WINDOW_MS]); after the replay the media is deleted. The sender gets a receipt each time.
     */
    fun markSnapViewed(item: Item) {
        val current = db.item(item.id) ?: return
        when (current.status) {
            Item.STATUS_NEW -> {
                db.setViewed(current.id, System.currentTimeMillis())
                sendReceipt(current.peerId, ReceiptPayload.OPENED, current.senderMessageId)
            }
            Item.STATUS_REPLAYABLE -> {
                deleteMedia(current)
                sendReceipt(current.peerId, ReceiptPayload.REPLAYED, current.senderMessageId)
            }
            else -> return
        }
        Notifier.cancel(context, current.peerId)
        changed()
    }

    private fun deleteMedia(item: Item) {
        item.mediaPath?.let { File(it).delete() }
        db.setMedia(item.id, null)
        db.setStatus(item.id, Item.STATUS_OPENED)
    }

    /** Snaps that were not replayed in time are deleted for good. */
    fun expireReplays() {
        val expired = db.expiredReplays(System.currentTimeMillis() - REPLAY_WINDOW_MS)
        expired.forEach { deleteMedia(it) }
        if (expired.isNotEmpty()) changed()
    }

    fun markChatRead(peerId: String) {
        db.markTextsRead(peerId)
        Notifier.cancel(context, peerId)
        changed()
    }

    fun clearProblem() {
        _problem.value = null
    }

    // --- receiving ---

    fun syncNow() {
        scope.launch { sync() }
    }

    /** Fetches, verifies and decrypts everything waiting on the server, then confirms receipt. */
    suspend fun sync(): Result<Int> = syncMutex.withLock {
        attempt {
            accountLoaded.await()
            val account = _account.value ?: return@attempt 0
            expireReplays()
            flushReceipts()
            val api = api(account)
            val messages = api.inbox()
            if (messages.isEmpty()) return@attempt 0
            if (messages.any { db.friend(it.senderId) == null }) refreshFriends()

            val acks = mutableListOf<String>()
            var received = 0
            try {
                for (message in messages) {
                    val friend = db.friend(message.senderId)
                    if (friend == null) {
                        acks += message.id // not a friend (anymore): drop
                        continue
                    }
                    val payload = try {
                        Payload.decode(Crypto.open(account.identity, message.senderId, account.userId, friend.signKey, message.envelope))
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not open message", e)
                        addEvent(friend.userId, "Eine Nachricht von ${friend.username} konnte nicht entschlüsselt werden.")
                        acks += message.id
                        continue
                    }
                    handle(api, friend, message.id, message.blobId, message.createdAt, payload)
                    db.touch(friend.userId, message.createdAt)
                    acks += message.id
                    received++
                }
            } finally {
                // Whatever was processed is confirmed even if a later message failed (e.g. a
                // download broke off); the rest is fetched again next time.
                runCatching { api.ack(acks) }
                changed()
            }
            _problem.value = null
            received
        }.onFailure {
            Log.w(TAG, "Sync failed", it)
            _problem.value = explain(it)
        }
    }

    private suspend fun handle(api: ApiClient, friend: Friend, messageId: String, blobId: String?, createdAt: Long, payload: Payload) {
        val itemId = "in:${friend.userId}:${payload.id}"
        when (payload.type) {
            Payload.TYPE_SNAP -> {
                val snap = payload.snap ?: return
                if (blobId == null || db.item(itemId) != null) return
                val encrypted = File(tempDir, "down-$messageId")
                val target = File(snapsDir, UUID.randomUUID().toString() + if (snap.mediaType.startsWith("video/")) ".mp4" else ".jpg")
                try {
                    api.downloadBlob(blobId, encrypted)
                    try {
                        Crypto.decryptFile(snap.key, encrypted, target)
                    } catch (e: Exception) {
                        target.delete()
                        addEvent(friend.userId, "Ein Snap von ${friend.username} war beschädigt und wurde verworfen.")
                        return
                    }
                } finally {
                    encrypted.delete()
                }
                db.insertItem(
                    Item(
                        id = itemId, peerId = friend.userId, outgoing = false, kind = Item.KIND_SNAP,
                        mediaType = snap.mediaType, mediaPath = target.path, seconds = snap.seconds,
                        status = Item.STATUS_NEW, createdAt = createdAt,
                        flags = if (snap.loop) setOf(FLAG_LOOP) else emptySet(),
                    ),
                )
                notifyIfBackground(friend, if (snap.mediaType.startsWith("video/")) "🎥 Neuer Video-Snap" else "📷 Neuer Snap")
            }
            Payload.TYPE_TEXT -> {
                val text = payload.text ?: return
                val inserted = db.insertItem(
                    Item(
                        id = itemId, peerId = friend.userId, outgoing = false, kind = Item.KIND_TEXT,
                        text = text.take(5000), status = Item.STATUS_UNREAD, createdAt = createdAt,
                    ),
                )
                if (inserted) notifyIfBackground(friend, "💬 Neue Nachricht")
            }
            Payload.TYPE_RECEIPT -> {
                val receipt = payload.receipt ?: return
                if (receipt.ref == CHAT_REF) {
                    if (receipt.kind == ReceiptPayload.SCREENSHOT) {
                        addEvent(friend.userId, "${friend.username} hat einen Screenshot vom Chat gemacht.")
                        notifyIfBackground(friend, "hat einen Screenshot vom Chat gemacht")
                    }
                    return
                }
                val target = db.item(receipt.ref)?.takeIf { it.outgoing && it.peerId == friend.userId } ?: return
                when (receipt.kind) {
                    ReceiptPayload.OPENED -> db.setStatus(target.id, Item.STATUS_OPENED)
                    ReceiptPayload.SCREENSHOT -> {
                        db.addFlag(target.id, ReceiptPayload.SCREENSHOT)
                        addEvent(friend.userId, "${friend.username} hat einen Screenshot von deinem Snap gemacht.")
                        notifyIfBackground(friend, "hat einen Screenshot von deinem Snap gemacht")
                    }
                    ReceiptPayload.REPLAYED -> {
                        db.addFlag(target.id, ReceiptPayload.REPLAYED)
                        addEvent(friend.userId, "${friend.username} hat deinen Snap nochmal angesehen.")
                    }
                    ReceiptPayload.SAVED -> {
                        db.addFlag(target.id, ReceiptPayload.SAVED)
                        addEvent(friend.userId, "${friend.username} hat deinen Snap gespeichert.")
                        notifyIfBackground(friend, "hat deinen Snap gespeichert")
                    }
                }
            }
        }
    }

    private fun addEvent(peerId: String, text: String) {
        db.insertItem(
            Item(
                id = "event:" + UUID.randomUUID(), peerId = peerId, outgoing = false, kind = Item.KIND_EVENT,
                text = text, status = Item.STATUS_READ, createdAt = System.currentTimeMillis(),
            ),
        )
    }

    private fun notifyIfBackground(friend: Friend, text: String) {
        if (!inForeground) Notifier.notify(context, friend.userId, friend.username, text)
    }

    /** Like runCatching, but lets coroutine cancellation through (it is not an error). */
    private inline fun <T> attempt(block: () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    companion object {
        private const val TAG = "Messenger"

        /** Receipt reference for screenshots of the chat itself (not of a snap). */
        const val CHAT_REF = "chat"

        /** Item flag: video should loop. */
        const val FLAG_LOOP = "loop"

        /** How long a viewed snap can still be replayed (once). */
        const val REPLAY_WINDOW_MS = 24 * 60 * 60 * 1000L
    }
}

/** For incoming items: the message ID the sender chose (receipts refer to it). */
val Item.senderMessageId: String get() = id.substringAfterLast(':')
