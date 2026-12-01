package io.github.oberlellek.snapcrack.messaging

import io.github.oberlellek.snapcrack.AppLog
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.edit
import io.github.oberlellek.snapcrack.data.Db
import io.github.oberlellek.snapcrack.data.Friend
import io.github.oberlellek.snapcrack.data.Item
import io.github.oberlellek.snapcrack.data.KeyVault
import io.github.oberlellek.snapcrack.data.SecretBox
import io.github.oberlellek.snapcrack.net.FriendRequestJson
import io.github.oberlellek.snapcrack.net.FriendsResponse
import io.github.oberlellek.snapcrack.net.PublicUser
import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.matrix.rustcomponents.sdk.AuthData
import org.matrix.rustcomponents.sdk.AuthDataPasswordDetails
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.LogLevel
import org.matrix.rustcomponents.sdk.TracingConfiguration
import org.matrix.rustcomponents.sdk.TracingFileConfiguration
import org.matrix.rustcomponents.sdk.initPlatform
import org.matrix.rustcomponents.sdk.ClientBuildException
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.ClientSessionDelegate
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.CrossSigningResetAuthType
import org.matrix.rustcomponents.sdk.EnableRecoveryProgress
import org.matrix.rustcomponents.sdk.EnableRecoveryProgressListener
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.HttpPusherData
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MembershipState
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.EncryptedMessage
import org.matrix.rustcomponents.sdk.PusherIdentifiers
import org.matrix.rustcomponents.sdk.PusherKind
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrix.rustcomponents.sdk.RecoveryStateListener
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomInfo
import org.matrix.rustcomponents.sdk.RoomInfoListener
import org.matrix.rustcomponents.sdk.RoomListLoadingState
import org.matrix.rustcomponents.sdk.RoomListLoadingStateListener
import org.matrix.rustcomponents.sdk.RoomListServiceState
import org.matrix.rustcomponents.sdk.RoomListServiceStateListener
import org.matrix.rustcomponents.sdk.RoomMember
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncService
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrix.rustcomponents.sdk.VerificationStateListener
import uniffi.matrix_sdk_crypto.UtdCause
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Snapcrack on Matrix: the same interface as the classic Messenger, so the camera, chats and the
 * snap viewer work unchanged. Underneath, the Matrix Rust SDK does sync and end-to-end
 * encryption (Olm/Megolm, cross-signing, key backup):
 *
 * - every friend is an encrypted direct-message room; a friend request is an invite
 * - snaps are encrypted Matrix media messages; after viewing, the receiver deletes (redacts) the
 *   message on the server; the server deletes everything else after its retention period
 * - an account can have several devices; a new device is confirmed by comparing emojis on a
 *   device that is already confirmed, or with the recovery key
 *
 * Chats are still kept locally (Db) like in the classic app, one copy per device.
 */
class Messenger(
    private val context: Context,
    /** Separates storage, so tests can run several "devices" in one process. */
    private val profile: String = "",
    secrets: SecretBox = KeyVault,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = SessionStore(context, "matrix-session$profile.bin", secrets)
    private val index = EventIndex(context, "matrix-events$profile.db")
    val db = Db(context, "snapcrack$profile.db")

    private val _account = MutableStateFlow<MatrixAccount?>(null)
    val account: StateFlow<MatrixAccount?> = _account

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    private val _requests = MutableStateFlow<FriendsResponse?>(null)
    val requests: StateFlow<FriendsResponse?> = _requests

    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem

    /** Is this device confirmed (cross-signed), and is a recovery key set up? */
    data class Security(
        val device: VerificationState = VerificationState.UNKNOWN,
        val recovery: RecoveryState = RecoveryState.UNKNOWN,
        /** The account has no cross-signing identity at all (nothing can be confirmed or verified). */
        val identityMissing: Boolean = false,
    )

    private val _security = MutableStateFlow(Security())
    val security: StateFlow<Security> = _security

    private val _verification = MutableStateFlow<Verification?>(null)
    /** A running emoji comparison (own new device or a friend), for the dialog. */
    val verification: StateFlow<Verification?> = _verification

    @Volatile
    var inForeground = false
        private set

    // --- Matrix SDK objects (only touched from coroutines in [scope]) ---
    @Volatile private var client: Client? = null
    @Volatile private var syncService: SyncService? = null
    @Volatile private var verifier: MatrixVerification? = null
    /** Listener registrations; dropping them would stop the listeners. */
    private val handles = mutableListOf<TaskHandle>()
    private val roomListState = MutableStateFlow(RoomListServiceState.INITIAL)
    private val watchers = ConcurrentHashMap<String, RoomWatcher>()
    /** Friend user ID -> their direct-message room. */
    private val peerRooms = ConcurrentHashMap<String, String>()
    @Volatile private var subscribedRooms: Set<String> = emptySet()
    /** Room ID -> listener for changes of that room (e.g. the friend joined or left). */
    private val roomInfoHandles = ConcurrentHashMap<String, TaskHandle>()
    /** Room ID -> our membership in it and since when (wall clock, ms); see [SETTLE_MS]. */
    private val roomStates = ConcurrentHashMap<String, Pair<Membership, Long>>()
    /** Rooms that were already in the local store when the client was set up: settled from the start. */
    @Volatile private var storedRooms: Set<String> = emptySet()
    /** The last [reconcile] left out rooms that are still settling; another one is scheduled. */
    @Volatile private var roomsSettling = false
    private var settleJob: kotlinx.coroutines.Job? = null
    /** User ID -> when this device sent them a friend request. */
    private val recentRequests = ConcurrentHashMap<String, Long>()

    private val clientMutex = Mutex()
    private val verifierMutex = Mutex()
    private val identityMutex = Mutex()
    private val syncMutex = Mutex()
    private val processMutex = Mutex()
    private val reconcileMutex = Mutex()
    private val reconcileRequests = Channel<Unit>(Channel.CONFLATED)
    private val clientReady = CompletableDeferred<Unit>()

    /** New snaps and messages that arrived (for the result of [sync]). */
    private val received = AtomicInteger(0)
    private val lastActivity = AtomicLong(0)
    private val backgroundSyncs = AtomicInteger(0)
    /** Events whose processing failed for a temporary reason (e.g. download broke off). */
    private val retries = ConcurrentHashMap<String, Pair<RoomWatcher, IncomingEvent>>()

    private val snapsDir get() = File(context.filesDir, "snaps$profile").apply { mkdirs() }
    private val outboxDir get() = File(context.filesDir, "outbox$profile").apply { mkdirs() }
    private val tempDir get() = File(context.cacheDir, "transfer$profile").apply { mkdirs() }
    private val sdkDataDir get() = File(context.filesDir, "matrix$profile")
    private val sdkCacheDir get() = File(context.cacheDir, "matrix$profile")

    private val _restoring = MutableStateFlow(sessions.exists())
    /** A stored login is being loaded (after a crash this can take a while). */
    val restoring: StateFlow<Boolean> = _restoring

    private val _restoreError = MutableStateFlow<String?>(null)
    /** Why the stored login could not be loaded; the login screen offers to try again. */
    val restoreError: StateFlow<String?> = _restoreError

    init {
        scope.launch {
            try {
                // Loading the native library takes a moment: not on the main thread.
                initSdk(context)
                restore()
            } finally {
                clientReady.complete(Unit)
            }
            if (inForeground) startSync()
        }
        // Safety net next to the room count and per-room listeners: now and then compare anyway.
        scope.launch {
            while (true) {
                delay(RECONCILE_EVERY_MS)
                if (inForeground && client != null) scheduleReconcile()
            }
        }
        scope.launch {
            for (request in reconcileRequests) {
                runCatching { reconcile() }.onFailure { if (it is CancellationException) throw it; AppLog.w(TAG, "Reconcile failed", it) }
                delay(300)
            }
        }
    }

    private fun changed() {
        _version.value++
    }

    fun describe(e: Throwable): String = explain(e)

    private fun explain(e: Throwable): String = when (e) {
        is MatrixApiException -> e.message ?: "Serverfehler"
        is ClientException.MatrixApi -> MatrixRest.describe(0, e.code, e.msg)
        is ClientException.Generic -> e.msg.substringBefore(" (").take(200)
        is ClientBuildException.ServerUnreachable -> "Server nicht erreichbar. Stimmt die Adresse?"
        is ClientBuildException.SlidingSyncVersion -> "Der Server unterstützt Sliding Sync nicht (Synapse 1.114 oder neuer nötig)."
        is java.net.UnknownHostException ->
            "Server nicht gefunden. Prüfe die Adresse und die Internetverbindung. Unter GrapheneOS muss " +
                "Snapcrack die Berechtigung „Netzwerk“ haben."
        is java.net.ConnectException, is java.net.SocketTimeoutException ->
            "Server antwortet nicht. Läuft er, und stimmt die Adresse?"
        is javax.net.ssl.SSLException -> "Sichere Verbindung fehlgeschlagen (Zertifikat?): ${e.message}"
        is java.io.IOException -> e.message ?: "Verbindungsproblem: ${e.javaClass.simpleName}"
        else -> e.message?.take(200) ?: e.javaClass.simpleName
    }

    // --- account ---

    private val sessionDelegate = object : ClientSessionDelegate {
        override fun retrieveSessionFromKeychain(userId: String): Session =
            runCatching { sessions.load() }.getOrNull()?.toSession() ?: throw ClientException.Generic("No session stored", null)

        override fun saveSessionInKeychain(session: Session) {
            // Token refresh: keep the store passphrase, update the tokens.
            runCatching { sessions.load() }.getOrNull()?.let {
                sessions.save(it.copy(accessToken = session.accessToken, refreshToken = session.refreshToken, oauthData = session.oauthData))
            }
        }
    }

    private fun StoredSession.toSession() = Session(
        accessToken = accessToken,
        refreshToken = refreshToken,
        userId = userId,
        deviceId = deviceId,
        homeserverUrl = serverUrl,
        oauthData = oauthData,
        slidingSyncVersion = SlidingSyncVersion.NATIVE,
    )

    private suspend fun buildClient(serverUrl: String, passphrase: String): Client {
        val data = File(sdkDataDir, "data").apply { mkdirs() }
        val cache = sdkCacheDir.apply { mkdirs() }
        return ClientBuilder()
            .homeserverUrl(serverUrl.trimEnd('/'))
            .sqliteStore(SqliteStoreBuilder(data.path, cache.path).passphrase(passphrase))
            .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.DISCOVER_NATIVE)
            // The first device creates the account's cross-signing identity; later devices are
            // signed by it after the emoji comparison. Room keys are backed up (encrypted).
            .autoEnableCrossSigning(true)
            .autoEnableBackups(true)
            .userAgent("Snapcrack Matrix")
            .setSessionDelegate(sessionDelegate)
            .build()
    }

    private suspend fun restore() = clientMutex.withLock {
        if (client != null) return@withLock
        _restoring.value = true
        try {
            val stored = sessions.load() ?: return@withLock
            AppLog.i(TAG, "Restoring session of ${stored.userId} device ${stored.deviceId}")
            val c = buildClient(stored.serverUrl, stored.storePassphrase)
            c.restoreSession(stored.toSession())
            attach(c, stored.serverUrl)
            _restoreError.value = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Keep the stored login: this may be temporary (e.g. right after a crash).
            AppLog.w(TAG, "Could not restore the Matrix session", e)
            _restoreError.value = explain(e)
        } finally {
            _restoring.value = false
        }
    }

    /** Tries again to load the stored login (after [restoreError]). */
    fun retryRestore() {
        scope.launch {
            restore()
            if (client != null && inForeground) startSync()
        }
    }

    /** Creates an account with the registration token, then logs in (this becomes the first device). */
    suspend fun register(serverUrl: String, username: String, password: String, registrationToken: String): Result<Unit> = attempt {
        val url = MatrixRest.normalize(serverUrl)
        MatrixRest(url).register(username.trim().lowercase(), password, registrationToken.trim())
        loginInternal(url, username, password)
    }

    /** Logs in on this device. If the account already has other devices, confirm it afterwards. */
    suspend fun login(serverUrl: String, username: String, password: String): Result<Unit> = attempt {
        loginInternal(MatrixRest.normalize(serverUrl), username, password)
    }

    private suspend fun loginInternal(url: String, username: String, password: String) {
        clientMutex.withLock {
            withContext(Dispatchers.IO) {
                MatrixRest(url).checkServer()
                closeClient()
                wipeLocalFiles()
                val passphrase = Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
                val c = buildClient(url, passphrase)
                c.login(username.trim().lowercase(), password, deviceName(), null)
                val s = c.session()
                // The server may name its own address in the login answer; the SDK uses that one.
                val homeserver = MatrixRest.normalize(s.homeserverUrl.ifBlank { url })
                sessions.save(StoredSession(homeserver, s.userId, s.deviceId, s.accessToken, s.refreshToken, s.oauthData, storePassphrase = passphrase))
                attach(c, homeserver)
            }
        }
        // Outside the lock: starting the sync takes it too.
        startSync()
        // Cross-signing and key backup are set up in the background; wait so the UI shows the right state.
        withTimeoutOrNull(30_000) { client?.encryption()?.waitForE2eeInitializationTasks() }
        client?.let { createIdentityIfMissing(it, password) }
        refreshSecurity()
        registerPusher()
    }


    private fun deviceName() = "Snapcrack · ${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    private suspend fun attach(c: Client, serverUrl: String) {
        // Before the sync runs: what is stored now is fully set up in the SDK (see SETTLE_MS).
        storedRooms = runCatching { c.rooms().map { it.id() }.toSet() }.getOrDefault(emptySet())
        roomStates.clear()
        client = c
        _account.value = MatrixAccount(serverUrl, c.userId(), c.deviceId())
        val encryption = c.encryption()
        synchronized(handles) {
            handles += encryption.verificationStateListener(object : VerificationStateListener {
                override fun onUpdate(status: VerificationState) {
                    _security.value = _security.value.copy(device = status)
                }
            })
            handles += encryption.recoveryStateListener(object : RecoveryStateListener {
                override fun onUpdate(status: RecoveryState) {
                    _security.value = _security.value.copy(recovery = status)
                }
            })
        }
        refreshSecurity()
        scheduleReconcile()
        scope.launch { prepareVerification(c) }
    }

    /**
     * The verification controller needs the account's cross-signing identity, which the SDK sets
     * up in the background after login. Create it as soon as that is done, so requests from the
     * user's other devices are received.
     */
    private suspend fun prepareVerification(c: Client) {
        repeat(30) {
            if (client !== c) return
            withTimeoutOrNull(20_000) { runCatching { c.encryption().waitForE2eeInitializationTasks() } }
            if (identityOnServer(c) == false) {
                // Cannot be repaired without the password; the settings offer it.
                AppLog.w(TAG, "The account has no cross-signing identity")
                _security.value = _security.value.copy(identityMissing = true)
            }
            if (ensureVerifier() != null) return
            delay(5_000)
        }
    }

    /** Does the account have a cross-signing identity on the server? null if that is unknown (offline). */
    private suspend fun identityOnServer(c: Client): Boolean? = try {
        rest().hasCrossSigningIdentity(c.userId())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.w(TAG, "Could not check the cross-signing identity", e)
        null
    }

    /**
     * Right after login: the SDK creates the account's cross-signing identity itself with the
     * first device. Wait for it to arrive on the server; only if it never does (seen once: the
     * first login broke off), create it with the password. Never touches an existing identity.
     */
    private suspend fun createIdentityIfMissing(c: Client, password: String) = identityMutex.withLock {
        repeat(15) {
            when (identityOnServer(c)) {
                true -> return@withLock
                null -> return@withLock // unknown: do nothing rather than risk replacing it
                false -> delay(2_000)
            }
        }
        AppLog.i(TAG, "The account still has no cross-signing identity, creating it")
        runCatching { resetIdentityLocked(c, password) }.onFailure { AppLog.w(TAG, "Could not create the cross-signing identity", it) }
        refreshSecurity()
    }

    /**
     * Creates a new cross-signing identity for the account (the first one, or a replacement when
     * no confirmed device and no recovery key is left). The account's other devices have to be
     * confirmed again afterwards, and friends see that the identity changed.
     */
    suspend fun resetIdentity(password: String): Result<Unit> = attempt {
        val c = client ?: error("Nicht angemeldet")
        identityMutex.withLock { resetIdentityLocked(c, password) }
        _security.value = _security.value.copy(identityMissing = false)
        refreshSecurity()
        scheduleReconcile()
    }

    private suspend fun resetIdentityLocked(c: Client, password: String) {
        val handle = c.encryption().resetIdentity() ?: return // done without asking for the password
        // The server wants the password again (user-interactive auth) to accept the new keys.
        val session = (handle.authType() as? CrossSigningResetAuthType.Uiaa)?.info?.session.orEmpty()
        handle.reset(AuthData.Password(AuthDataPasswordDetails(identifier = c.userId(), password = password, session = session)))
        AppLog.i(TAG, "Cross-signing identity created")
    }

    private suspend fun ensureVerifier(): MatrixVerification? {
        verifier?.let { return it }
        val c = client ?: return null
        return verifierMutex.withLock {
            verifier ?: try {
                MatrixVerification(scope, c.getSessionVerificationController(), c.userId(), _verification, ::nudgeEncryptionSync).also { verifier = it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Verification not ready yet", e)
                null
            }
        }
    }

    private fun refreshSecurity() {
        val encryption = client?.encryption() ?: return
        _security.value = _security.value.copy(device = encryption.verificationState(), recovery = encryption.recoveryState())
    }

    /** Logs this device out. Other devices of the account keep working. */
    suspend fun logout(): Result<Unit> = attempt {
        val c = client ?: return@attempt
        runCatching { unregisterPusher(c) }
        try {
            c.logout()
        } catch (e: ClientException.MatrixApi) {
            if (e.code != "M_UNKNOWN_TOKEN") throw e
        }
        wipeLocal()
    }

    /** Deletes the account on the server (all devices) and everything on this device. */
    suspend fun deleteAccount(password: String): Result<Unit> = attempt {
        val c = client ?: return@attempt
        runCatching { unregisterPusher(c) }
        c.deactivateAccount(password, true)
        wipeLocal()
    }

    private suspend fun wipeLocal(): Unit = clientMutex.withLock {
        closeClient()
        wipeLocalFiles()
        changed()
    }

    private suspend fun closeClient() {
        runCatching { syncService?.stop() }
        synchronized(handles) {
            handles.forEach { runCatching { it.cancel() } }
            handles.clear()
        }
        watchers.values.forEach { it.stop() }
        watchers.clear()
        roomInfoHandles.values.forEach { runCatching { it.cancel() } }
        roomInfoHandles.clear()
        subscribedRooms = emptySet()
        peerRooms.clear()
        roomStates.clear()
        storedRooms = emptySet()
        roomsSettling = false
        retries.clear()
        syncService = null
        verifier = null
        client?.let { runCatching { it.destroy() } }
        client = null
        _account.value = null
        _requests.value = null
        _verification.value = null
        _security.value = Security()
        roomListState.value = RoomListServiceState.INITIAL
    }

    private fun wipeLocalFiles() {
        sessions.clear()
        db.wipe()
        index.wipe()
        sdkDataDir.deleteRecursively()
        sdkCacheDir.deleteRecursively()
        snapsDir.deleteRecursively()
        outboxDir.deleteRecursively()
        context.getSharedPreferences(PUSH_PREFS + profile, Context.MODE_PRIVATE).edit { clear() }
    }

    private fun rest(): MatrixRest {
        val account = _account.value ?: error("Nicht angemeldet")
        return MatrixRest(account.serverUrl, accessToken = { client?.session()?.accessToken })
    }

    suspend fun devices(): Result<List<MatrixRest.Device>> = attempt { rest().devices().sortedByDescending { it.lastSeen } }

    suspend fun removeDevice(deviceId: String, password: String): Result<Unit> = attempt {
        val account = _account.value ?: error("Nicht angemeldet")
        rest().deleteDevice(deviceId, account.userId, password)
    }

    // --- device verification and recovery ---

    /** Asks the account's other (confirmed) devices to confirm this one by comparing emojis. */
    fun verifyThisDevice() {
        scope.launch { readyVerifier()?.requestOwnDevice() ?: run { _problem.value = NOT_READY } }
    }

    /** Compares emojis with a friend; afterwards their devices are trusted, and changes are noticed. */
    fun verifyFriend(userId: String) {
        scope.launch { readyVerifier()?.requestUser(userId) ?: run { _problem.value = NOT_READY } }
    }

    /** Right after login encryption may still be setting up; wait for it a little. */
    private suspend fun readyVerifier(): MatrixVerification? =
        withTimeoutOrNull(30_000) {
            var v = ensureVerifier()
            while (v == null) {
                delay(1_000)
                v = ensureVerifier()
            }
            v
        }

    fun acceptVerification() = verifier?.accept()
    fun declineVerification() = verifier?.decline()
    fun confirmEmojis() = verifier?.confirm()
    fun emojisDiffer() = verifier?.mismatch()
    fun cancelVerification() = verifier?.cancel()
    fun dismissVerification() {
        verifier?.dismiss() ?: run { _verification.value = null }
        refreshSecurity()
        scheduleReconcile() // friend verification states may have changed
    }

    /** Creates the recovery key (shown once to the user) and backs up the keys with it. */
    suspend fun enableRecovery(): Result<String> = attempt {
        val c = client ?: error("Nicht angemeldet")
        val key = c.encryption().enableRecovery(false, null, object : EnableRecoveryProgressListener {
            override fun onUpdate(status: EnableRecoveryProgress) = Unit
        })
        refreshSecurity()
        key
    }

    /** A new recovery key; the old one stops working. */
    suspend fun resetRecoveryKey(): Result<String> = attempt {
        val c = client ?: error("Nicht angemeldet")
        c.encryption().resetRecoveryKey().also { refreshSecurity() }
    }

    /** Confirms this device with the recovery key instead of another device. */
    suspend fun recover(recoveryKey: String): Result<Unit> = attempt {
        val c = client ?: error("Nicht angemeldet")
        c.encryption().recover(recoveryKey.trim())
        refreshSecurity()
    }

    // --- push ---

    fun pushEndpointChanged() {
        scope.launch { runCatching { registerPusher() }.onFailure { AppLog.w(TAG, "Could not register pusher", it) } }
    }

    /** Tells the homeserver where to send pushes: the Matrix gateway of the UnifiedPush server (ntfy). */
    private suspend fun registerPusher() {
        clientReady.await()
        val c = client ?: return
        val prefs = context.getSharedPreferences(PUSH_PREFS + profile, Context.MODE_PRIVATE)
        val endpoint = Push.endpoint(context)
        val old = prefs.getString("pushkey", null)
        if (old != null && old != endpoint) runCatching { c.deletePusher(PusherIdentifiers(old, context.packageName)) }
        if (endpoint.isEmpty()) {
            prefs.edit { remove("pushkey") }
            return
        }
        val gateway = rest().pushGateway(endpoint)
        c.setPusher(
            PusherIdentifiers(endpoint, context.packageName),
            PusherKind.Http(HttpPusherData(gateway, null, null)),
            "Snapcrack Matrix", deviceName(), null, "de", false,
        )
        prefs.edit {
            putString("pushkey", endpoint)
            putString("gateway", gateway)
        }
    }

    private suspend fun unregisterPusher(c: Client) {
        val prefs = context.getSharedPreferences(PUSH_PREFS + profile, Context.MODE_PRIVATE)
        prefs.getString("pushkey", null)?.let { c.deletePusher(PusherIdentifiers(it, context.packageName)) }
    }

    // --- sync ---

    fun onForeground() {
        inForeground = true
        scope.launch {
            clientReady.await()
            expireReplays()
            startSync()
            flushPending()
        }
    }

    fun onBackground() {
        inForeground = false
        scope.launch {
            delay(5_000) // a short trip to another app does not need a reconnect
            if (!inForeground && backgroundSyncs.get() == 0) runCatching { syncService?.stop() }
        }
    }

    private suspend fun startSync() {
        runCatching { ensureSyncService()?.start() }.onFailure { AppLog.w(TAG, "Sync did not start", it) }
    }

    private suspend fun ensureSyncService(): SyncService? = clientMutex.withLock {
        syncService?.let { return it }
        val c = client ?: return null
        val service = c.syncService().withOfflineMode().withRoomListTimelineLimit(20u).finish()
        val rooms = service.roomListService()
        synchronized(handles) {
            handles += rooms.state(object : RoomListServiceStateListener {
                override fun onUpdate(state: RoomListServiceState) {
                    roomListState.value = state
                    if (state == RoomListServiceState.RUNNING) scheduleReconcile()
                }
            })
        }
        // A room more or less (a request came in, a room was left) updates friends and requests;
        // changes inside a room (the friend accepted or left) come from the per-room listeners
        // (watchRoomInfo). Deliberately not the SDK's room list entries stream: in SDK 26.11.17
        // its handling of room info updates (merge_stream_and_receiver in matrix-sdk-ui's
        // room_list.rs) crashed the app in native code on both test phones.
        val loading = rooms.allRooms().loadingState(object : RoomListLoadingStateListener {
            override fun onUpdate(state: RoomListLoadingState) = scheduleReconcile()
        })
        synchronized(handles) { handles += loading.stateStream }
        syncService = service
        service
    }

    private var nudgeJob: kotlinx.coroutines.Job? = null

    /**
     * Wakes this device's encryption sync, so the SDK sends what it has queued (verification steps
     * between friends) now instead of after its current long poll of up to 30 s: an empty message
     * to this very device ends that poll. Several calls within a short time are bundled.
     */
    private fun nudgeEncryptionSync() {
        if (nudgeJob?.isActive == true) return
        nudgeJob = scope.launch {
            delay(200)
            val account = _account.value ?: return@launch
            runCatching { rest().sendToDevice(account.userId, account.deviceId, WAKE_EVENT) }
                .onFailure { AppLog.w(TAG, "Could not wake the sync", it) }
        }
    }

    fun syncNow() {
        scope.launch {
            clientReady.await()
            startSync()
            reconcile()
            flushPending()
        }
    }

    /**
     * Catches up with the server, e.g. after a push woke the app: runs the sync until the room
     * list is up to date and nothing new has come in for a moment. Returns how many snaps and
     * messages arrived.
     */
    suspend fun sync(): Result<Int> = syncMutex.withLock {
        attempt {
            clientReady.await()
            if (client == null) return@attempt 0
            expireReplays()
            val before = received.get()
            backgroundSyncs.incrementAndGet()
            try {
                val service = ensureSyncService() ?: return@attempt 0
                service.start()
                withTimeoutOrNull(20_000) { roomListState.first { it == RoomListServiceState.RUNNING } }
                reconcile()
                // A room that just appeared (e.g. the friend request that caused this push) is
                // left alone for a moment, see SETTLE_MS; wait for it.
                val settleUntil = System.currentTimeMillis() + SETTLE_MS + 5_000
                while (roomsSettling && System.currentTimeMillis() < settleUntil) {
                    delay(500)
                    reconcile()
                }
                // Timelines open asynchronously; wait for them before deciding that nothing came in.
                withTimeoutOrNull(15_000) { watchers.values.toList().forEach { it.ready.await() } }
                watchers.values.forEach { it.catchUp() }
                flushPending()
                waitUntilQuiet()
            } finally {
                if (backgroundSyncs.decrementAndGet() == 0 && !inForeground) runCatching { syncService?.stop() }
            }
            _problem.value = null
            received.get() - before
        }.onFailure {
            AppLog.w(TAG, "Sync failed", it)
            _problem.value = explain(it)
        }
    }

    private suspend fun waitUntilQuiet() {
        lastActivity.set(System.currentTimeMillis())
        val until = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < until) {
            val idle = System.currentTimeMillis() - lastActivity.get() > 2_000
            if (idle && !processMutex.isLocked) return
            delay(250)
        }
    }

    private suspend fun flushPending() {
        flushReceipts()
        flushRedactions()
        if (retries.isNotEmpty()) {
            val pending = retries.values.toList()
            retries.clear()
            pending.groupBy({ it.first }, { it.second }).forEach { (watcher, events) -> process(watcher, events) }
        }
    }

    // --- friends (direct-message rooms) ---

    private fun scheduleReconcile() {
        reconcileRequests.trySend(Unit)
    }

    fun refreshFriendsNow() {
        scope.launch { refreshFriends() }
    }

    suspend fun refreshFriends(): Result<Unit> = attempt {
        clientReady.await()
        reconcile()
    }.onFailure { _problem.value = explain(it) }

    private data class Other(val userId: String, val membership: MembershipState)

    private suspend fun otherMember(room: Room, me: String): Other? {
        // members() loads the full list from the server once (sliding sync only sends some members),
        // later calls are answered locally; offline, use what is stored.
        val members = runCatching { room.members() }.getOrNull() ?: room.membersNoSync()
        val list = buildList {
            while (true) {
                val chunk = members.nextChunk(50u) ?: break
                if (chunk.isEmpty()) break
                addAll(chunk)
            }
        }
        val others = list.filter { it.userId != me }
        // The friend is the one other person; prefer a current member over an old "left" entry.
        val member: RoomMember = others.firstOrNull { it.membership is MembershipState.Join || it.membership is MembershipState.Invite }
            ?: others.firstOrNull() ?: return null
        return Other(member.userId, member.membership)
    }

    /** Derives friends, friend requests and room watchers from the rooms the SDK knows. */
    private suspend fun reconcile(): Unit = reconcileMutex.withLock {
        val c = client ?: return
        val me = c.userId()
        val incoming = mutableListOf<FriendRequestJson>()
        val outgoing = mutableListOf<FriendRequestJson>()
        val friendRooms = mutableMapOf<String, Room>()
        val rooms = c.rooms()
        val now = System.currentTimeMillis()
        val settling = mutableSetOf<String>()
        for (room in rooms) {
            val id = room.id()
            val membership = room.membership()
            val seen = roomStates[id]
            if (seen == null || seen.first != membership) {
                roomStates[id] = membership to if (seen == null && id in storedRooms) 0L else now
            }
            if (now - roomStates.getValue(id).second < SETTLE_MS) {
                settling += id
                continue
            }
            watchRoomInfo(room)
            when (membership) {
                Membership.INVITED -> {
                    val inviter = runCatching { room.inviter() }.getOrNull()?.userId ?: continue
                    incoming += request(room.id(), inviter)
                }
                Membership.JOINED -> {
                    val other = otherMember(room, me) ?: continue
                    when (other.membership) {
                        is MembershipState.Join -> if (other.userId !in friendRooms) friendRooms[other.userId] = room
                        is MembershipState.Invite -> outgoing += request(room.id(), other.userId)
                        // The friend left: the friendship is over, the chat goes (also on the server).
                        else -> leaveRoom(room)
                    }
                }
                else -> Unit
            }
        }

        val existing = db.friends(activeOnly = false).associateBy { it.userId }
        for ((peer, room) in friendRooms) {
            val old = existing[peer]
            val identity = runCatching { c.encryption().userIdentity(peer, false) }.getOrNull()
            db.upsertFriend(
                Friend(
                    userId = peer,
                    username = MatrixAccount.localpart(peer),
                    boxKey = ByteArray(0),
                    signKey = ByteArray(0),
                    verified = identity?.isVerified() == true,
                    keyChanged = identity?.hasVerificationViolation() == true,
                    active = true,
                    lastActivity = old?.lastActivity ?: System.currentTimeMillis(),
                ),
            )
            peerRooms[peer] = room.id()
            if (watchers[room.id()] == null) {
                val watcher = RoomWatcher(room.id(), peer, room)
                watchers[room.id()] = watcher
                scope.launch { watcher.start() }
            }
        }
        // Friendship ended (by either side): the whole chat goes, on all devices. Rooms that are
        // still settling are decided about later.
        val undecided = peerRooms.filterValues { it in settling }.keys
        existing.values.filter { it.userId !in friendRooms && it.userId !in undecided }.forEach { purgePeer(it.userId) }
        val active = friendRooms.values.map { it.id() }.toSet()
        watchers.keys.filter { it !in active && it !in settling }.forEach { watchers.remove(it)?.stop() }
        peerRooms.entries.removeIf { it.value !in active && it.value !in settling }

        // Full timelines (not just the latest event) for all friends' rooms.
        if (active != subscribedRooms) {
            syncService?.roomListService()?.let { service ->
                runCatching { service.setRoomSubscriptions(active.toList()) }.onSuccess { subscribedRooms = active }
            }
        }
        val known = rooms.map { it.id() }.toSet()
        roomInfoHandles.keys.filter { it !in known }.forEach { roomInfoHandles.remove(it)?.cancel() }
        roomStates.keys.removeIf { it !in known }
        roomsSettling = settling.isNotEmpty()
        if (settling.isNotEmpty() && settleJob?.isActive != true) {
            AppLog.i(TAG, "Leaving ${settling.size} new room(s) alone for a moment")
            settleJob = scope.launch {
                delay(SETTLE_MS + 250)
                scheduleReconcile()
            }
        }

        _requests.value = FriendsResponse(friends = emptyList(), incoming = incoming, outgoing = outgoing)
        changed()
    }

    /** Membership changes of the other person (accepted, left) show up as room info updates. */
    private fun watchRoomInfo(room: Room) {
        val id = room.id()
        if (roomInfoHandles.containsKey(id)) return
        roomInfoHandles[id] = room.subscribeToRoomInfoUpdates(object : RoomInfoListener {
            override fun call(roomInfo: RoomInfo) = scheduleReconcile()
        })
    }

    private fun request(roomId: String, userId: String) = FriendRequestJson(
        id = roomId,
        user = PublicUser(userId = userId, username = MatrixAccount.localpart(userId), boxKey = ByteArray(0), signKey = ByteArray(0)),
        createdAt = 0,
    )

    private suspend fun leaveRoom(room: Room) {
        runCatching { room.leave() }
        runCatching { room.forget() }
        index.forgetRoom(room.id())
    }

    suspend fun requestFriend(username: String): Result<String> = attempt {
        val c = client ?: error("Nicht angemeldet")
        val name = username.trim().lowercase().removePrefix("@").substringBefore(':')
        val userId = "@$name:${c.userIdServerName()}"
        if (userId == c.userId()) error("Das bist du selbst")
        reconcile()
        _requests.value?.incoming?.firstOrNull { it.user.userId == userId }?.let {
            c.joinRoomById(it.id)
            reconcile()
            return@attempt "Ihr seid jetzt befreundet"
        }
        if (db.friend(userId) != null) return@attempt "Ihr seid schon befreundet"
        if (_requests.value?.outgoing?.any { it.user.userId == userId } == true) return@attempt "Anfrage ist schon gesendet"
        // A request sent a moment ago is not in the list yet (its room is still settling).
        val sentAt = recentRequests[userId]
        if (sentAt != null && System.currentTimeMillis() - sentAt < 2 * SETTLE_MS) return@attempt "Anfrage ist schon gesendet"
        try {
            c.getProfile(userId)
        } catch (e: ClientException) {
            throw java.io.IOException("Benutzer „$name“ gibt es auf diesem Server nicht")
        }
        c.createRoom(
            CreateRoomParameters(
                name = null,
                topic = null,
                isEncrypted = true,
                isDirect = true,
                visibility = RoomVisibility.Private,
                preset = RoomPreset.TRUSTED_PRIVATE_CHAT,
                invite = listOf(userId),
                avatar = null,
                powerLevelContentOverride = null,
                joinRuleOverride = null,
                historyVisibilityOverride = null,
                canonicalAlias = null,
                isSpace = false,
            ),
        )
        recentRequests[userId] = System.currentTimeMillis()
        reconcile()
        "Anfrage gesendet"
    }

    suspend fun acceptRequest(roomId: String): Result<Unit> = attempt {
        val c = client ?: error("Nicht angemeldet")
        c.joinRoomById(roomId)
        reconcile()
    }

    /** Declines an incoming request or takes back an own one. */
    suspend fun deleteRequest(roomId: String): Result<Unit> = attempt {
        val c = client ?: error("Nicht angemeldet")
        val room = c.getRoom(roomId) ?: return@attempt
        if (room.membership() == Membership.JOINED) {
            otherMember(room, c.userId())?.let { runCatching { room.kickUser(it.userId, null) } }
        }
        leaveRoom(room)
        reconcile()
    }

    /** Ends the friendship: leaves the room and deletes the whole chat with this person here. */
    suspend fun removeFriend(userId: String): Result<Unit> = attempt {
        val c = client ?: error("Nicht angemeldet")
        peerRooms[userId]?.let { c.getRoom(it) }?.let { leaveRoom(it) }
        purgePeer(userId)
        changed()
        reconcile()
    }

    private fun purgePeer(peerId: String) {
        peerRooms.remove(peerId)?.let { roomId ->
            watchers.remove(roomId)?.stop()
            index.forgetRoom(roomId)
        }
        val items = db.items(peerId)
        db.deleteItems(peerId)
        db.deleteReceiptsFor(peerId)
        db.deleteFriend(peerId)
        items.mapNotNull { it.mediaPath }.distinct().forEach { path ->
            if (db.failedItemsUsing(path) == 0) File(path).delete()
        }
        Notifier.cancel(context, peerId)
    }

    private fun room(peerId: String): Room? = peerRooms[peerId]?.let { client?.getRoom(it) }

    // --- sending ---

    /** Sends a photo or video to several friends: encrypted once, uploaded once, one message per chat. */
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
        clientReady.await()
        val encrypted = File(tempDir, "up-" + UUID.randomUUID())
        val failed = mutableSetOf<String>()
        try {
            val keys = MatrixAttachment.encrypt(file, encrypted)
            val url = rest().upload(encrypted)
            val fileJson = MatrixAttachment.fileJson(url, keys)
            for ((peer, id) in itemIds) {
                val ok = attempt {
                    val room = encryptedRoom(peer)
                    room.sendRaw("m.room.message", MatrixContent.snap(id, mediaType, fileJson, encrypted.length(), seconds, loop), null)
                }
                if (ok.isSuccess) {
                    db.setStatus(id, Item.STATUS_SENT)
                    db.setMedia(id, null)
                } else {
                    failed += id
                    db.setStatus(id, Item.STATUS_FAILED)
                    _problem.value = "Snap nicht gesendet: ${explain(ok.exceptionOrNull()!!)}"
                }
            }
        } catch (e: CancellationException) {
            itemIds.values.forEach { db.setStatus(it, Item.STATUS_FAILED) }
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "Sending snap failed", e)
            itemIds.values.forEach { db.setStatus(it, Item.STATUS_FAILED) }
            _problem.value = "Snap nicht gesendet: ${explain(e)}"
        } finally {
            encrypted.delete()
            if (db.failedItemsUsing(file.path) == 0) file.delete()
            changed()
        }
    }

    /** Never send into a room without end-to-end encryption. */
    private suspend fun encryptedRoom(peerId: String): Room {
        val room = room(peerId) ?: error("Unbekannter Kontakt")
        if (!room.isEncrypted()) error("Dieser Chat ist nicht verschlüsselt")
        return room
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
        clientReady.await()
        val result = attempt { encryptedRoom(item.peerId).sendRaw("m.room.message", MatrixContent.text(item.id, item.text.orEmpty()), null) }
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
        clientReady.await()
        val device = _account.value?.deviceId ?: return
        for (receipt in db.pendingReceipts()) {
            if (room(receipt.peerId) == null) {
                db.removeReceipt(receipt.id) // no longer friends
                continue
            }
            val result = attempt {
                encryptedRoom(receipt.peerId).sendRaw(
                    "m.room.message", MatrixContent.receipt(UUID.randomUUID().toString(), receipt.kind, receipt.ref, device), null,
                )
            }
            if (result.isSuccess) db.removeReceipt(receipt.id) else return
        }
    }

    /** Viewed snaps are deleted on the server (redacted): content and key are gone there for good. */
    private suspend fun flushRedactions() {
        val c = client ?: return
        for ((itemId, roomId, eventId) in index.pendingRedactions()) {
            val room = c.getRoom(roomId)
            if (room == null) {
                index.forgetSnap(itemId)
                continue
            }
            try {
                room.redact(eventId, null)
                index.forgetSnap(itemId)
                redactedForTests += roomId to eventId
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Redaction failed, will retry", e)
                return
            }
        }
    }

    // --- viewing ---

    /**
     * A received snap was watched. The first time it stays on this device for one replay (for
     * [REPLAY_WINDOW_MS]) and is deleted on the server; after the replay it is gone here too.
     */
    fun markSnapViewed(item: Item) {
        val current = db.item(item.id) ?: return
        when (current.status) {
            Item.STATUS_NEW -> {
                db.setViewed(current.id, System.currentTimeMillis())
                sendReceipt(current.peerId, ReceiptPayload.OPENED, current.senderMessageId)
                index.markViewed(current.id)
                scope.launch { flushRedactions() }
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

    fun expireReplays() {
        val expired = db.expiredReplays(System.currentTimeMillis() - REPLAY_WINDOW_MS)
        expired.forEach { deleteMedia(it) }
        if (expired.isNotEmpty()) changed()
        index.prune(System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000)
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

    /** What the timeline listener extracts from an item (synchronously, on the SDK's thread). */
    private class IncomingEvent(
        val eventId: String,
        val sender: String,
        val own: Boolean,
        val timestamp: Long,
        val message: MatrixContent.Message?,
        /** Encrypted and not decryptable (yet): why, as far as the SDK knows. */
        val unreadable: UtdCause? = null,
        /** Deleted (a snap after viewing): a placeholder for it is no longer needed. */
        val redacted: Boolean = false,
    )

    /** Follows the timeline of one friend's room and turns new events into chat items. */
    private inner class RoomWatcher(val roomId: String, val peerId: String, val room: Room) {
        /** Completed once the timeline is open and its current items were handed over. */
        val ready = CompletableDeferred<Unit>()
        @Volatile private var timeline: Timeline? = null
        @Volatile private var handle: TaskHandle? = null
        @Volatile private var stopped = false

        suspend fun start() {
            try {
                val t = room.timeline()
                if (stopped) {
                    t.destroy()
                    return
                }
                timeline = t
                handle = t.addListener(object : TimelineListener {
                    override fun onUpdate(diff: List<TimelineDiff>) {
                        lastActivity.set(System.currentTimeMillis())
                        val events = diff.flatMap(::itemsOf).mapNotNull(::extract)
                        if (events.isNotEmpty()) scope.launch { process(this@RoomWatcher, events) }
                    }
                })
                // Catch up with what arrived while this device was offline for a long time.
                catchUp()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Timeline for $roomId failed", e)
                watchers.remove(roomId, this)
            } finally {
                ready.complete(Unit)
            }
        }

        /** Fills a gap before the newest events (after a long time offline, many messages at once). */
        suspend fun catchUp() {
            val t = timeline ?: return
            runCatching { t.paginateBackwards(30u) }.onFailure { if (it is CancellationException) throw it }
        }

        fun stop() {
            stopped = true
            runCatching { handle?.cancel() }
            runCatching { timeline?.destroy() }
            handle = null
            timeline = null
        }

        private fun itemsOf(diff: TimelineDiff): List<TimelineItem> = when (diff) {
            is TimelineDiff.Append -> diff.values
            is TimelineDiff.Reset -> diff.values
            is TimelineDiff.PushBack -> listOf(diff.value)
            is TimelineDiff.PushFront -> listOf(diff.value)
            is TimelineDiff.Insert -> listOf(diff.value)
            is TimelineDiff.Set -> listOf(diff.value)
            else -> emptyList()
        }

        private fun extract(item: TimelineItem): IncomingEvent? {
            val event = item.asEvent() ?: return null
            val eventId = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId ?: return null // not sent yet
            val content = (event.content as? TimelineItemContent.MsgLike)?.content ?: return null
            val timestamp = event.timestamp.toLong()
            val message = when (val kind = content.kind) {
                is MsgLikeKind.Message -> parseMessage(event.lazyProvider.debugInfo().originalJson, eventId, kind)
                is MsgLikeKind.UnableToDecrypt -> {
                    val cause = (kind.msg as? EncryptedMessage.MegolmV1AesSha2)?.cause ?: UtdCause.UNKNOWN
                    // From before the friendship: nothing that belongs in the chat.
                    if (cause == UtdCause.SENT_BEFORE_WE_JOINED) return null
                    return IncomingEvent(eventId, event.sender, event.isOwn, timestamp, null, unreadable = cause)
                }
                is MsgLikeKind.Redacted -> return IncomingEvent(eventId, event.sender, event.isOwn, timestamp, null, redacted = true)
                else -> null
            }
            if (message == null && content.kind !is MsgLikeKind.Message) return null
            return IncomingEvent(eventId, event.sender, event.isOwn, timestamp, message)
        }
    }

    private fun parseMessage(json: String?, eventId: String, kind: MsgLikeKind.Message): MatrixContent.Message? {
        json?.let { MatrixContent.parse(it, eventId) }?.let { return it }
        // Fallback without Snapcrack's extra fields (e.g. if the raw JSON is not available).
        return when (val type = kind.content.msgType) {
            is MessageType.Text -> MatrixContent.Text(eventId, kind.content.body)
            is MessageType.Image -> mediaFallback(eventId, type.content.source.toJson(), type.content.info?.mimetype ?: "image/jpeg")
            is MessageType.Video -> mediaFallback(eventId, type.content.source.toJson(), type.content.info?.mimetype ?: "video/mp4")
            else -> null
        }
    }

    private fun mediaFallback(eventId: String, sourceJson: String, mime: String): MatrixContent.Message? {
        val file = runCatching { Json.parseToJsonElement(sourceJson).jsonObject }.getOrNull() ?: return null // not encrypted
        return MatrixContent.Snap(eventId, mime, file, 0, null, false)
    }

    private suspend fun process(watcher: RoomWatcher, events: List<IncomingEvent>): Unit = processMutex.withLock {
        var anything = false
        for (event in events) {
            if (event.redacted) {
                if (db.deleteItem(unreadableItemId(event.eventId))) anything = true
                continue
            }
            if (index.isProcessed(event.eventId)) continue
            event.unreadable?.let { cause ->
                // Not marked as processed: the SDK keeps trying (e.g. keys from the backup), and
                // a message that can be read after all is handled like any other.
                scheduleUnreadableNote(watcher, event, cause)
                continue
            }
            val message = event.message
            val done = if (message == null) true else try {
                handle(watcher, event, message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not process ${event.eventId}", e)
                false
            }
            if (done) {
                index.markProcessed(event.eventId)
                retries.remove(event.eventId)
                // It could not be read at first; now it could.
                db.deleteItem(unreadableItemId(event.eventId))
            } else {
                retries[event.eventId] = watcher to event
            }
            anything = true
            lastActivity.set(System.currentTimeMillis())
        }
        if (anything) changed()
    }

    /** Turns one message into chat items. Returns false if it should be tried again later. */
    private suspend fun handle(watcher: RoomWatcher, event: IncomingEvent, message: MatrixContent.Message): Boolean {
        val peer = watcher.peerId
        val friend = db.friend(peer) ?: return true
        if (!event.own && event.sender != peer) return true // only the two of you are in the room
        when (message) {
            is MatrixContent.Text -> {
                if (event.own) {
                    // Sent from this device (already there) or from another device of this account.
                    db.insertItem(
                        Item(
                            id = message.id, peerId = peer, outgoing = true, kind = Item.KIND_TEXT,
                            text = message.body.take(5000), status = Item.STATUS_SENT, createdAt = event.timestamp,
                        ),
                    )
                } else {
                    val inserted = db.insertItem(
                        Item(
                            id = "in:$peer:${message.id}", peerId = peer, outgoing = false, kind = Item.KIND_TEXT,
                            text = message.body.take(5000), status = Item.STATUS_UNREAD, createdAt = event.timestamp,
                        ),
                    )
                    if (inserted) {
                        received.incrementAndGet()
                        notifyIfBackground(friend, "💬 Neue Nachricht")
                    }
                }
                db.touch(peer, event.timestamp)
            }
            is MatrixContent.Snap -> {
                if (event.own) {
                    db.insertItem(
                        Item(
                            id = message.id, peerId = peer, outgoing = true, kind = Item.KIND_SNAP, mediaType = message.mediaType,
                            seconds = message.seconds, status = Item.STATUS_SENT, createdAt = event.timestamp,
                            flags = if (message.loop) setOf(FLAG_LOOP) else emptySet(),
                        ),
                    )
                    db.touch(peer, event.timestamp)
                    return true
                }
                val itemId = "in:$peer:${message.id}"
                if (db.item(itemId) != null) return true
                val (url, keys) = try {
                    MatrixAttachment.parse(message.file)
                } catch (e: Exception) {
                    addEvent(peer, "Ein Snap von ${friend.username} war beschädigt und wurde verworfen.")
                    return true
                }
                val encrypted = File(tempDir, "down-" + UUID.randomUUID())
                val target = File(snapsDir, UUID.randomUUID().toString() + if (message.isVideo) ".mp4" else ".jpg")
                try {
                    try {
                        rest().download(url, encrypted)
                    } catch (e: MatrixApiException) {
                        if (e.status == 404) {
                            addEvent(peer, "Ein Snap von ${friend.username} ist auf dem Server nicht mehr da.")
                            return true
                        }
                        throw e
                    }
                    try {
                        MatrixAttachment.decrypt(keys, encrypted, target)
                    } catch (e: Exception) {
                        addEvent(peer, "Ein Snap von ${friend.username} war beschädigt und wurde verworfen.")
                        return true
                    }
                } finally {
                    encrypted.delete()
                }
                db.insertItem(
                    Item(
                        id = itemId, peerId = peer, outgoing = false, kind = Item.KIND_SNAP,
                        mediaType = message.mediaType, mediaPath = target.path, seconds = message.seconds,
                        status = Item.STATUS_NEW, createdAt = event.timestamp,
                        flags = if (message.loop) setOf(FLAG_LOOP) else emptySet(),
                    ),
                )
                index.rememberSnap(itemId, watcher.roomId, event.eventId)
                db.touch(peer, event.timestamp)
                received.incrementAndGet()
                notifyIfBackground(friend, if (message.isVideo) "🎥 Neuer Video-Snap" else "📷 Neuer Snap")
            }
            is MatrixContent.Receipt -> if (event.own) ownReceipt(peer, message) else friendReceipt(friend, message)
        }
        return true
    }

    /** A receipt from another device of this account: the snap was watched there. */
    private fun ownReceipt(peer: String, receipt: MatrixContent.Receipt) {
        if (receipt.device == _account.value?.deviceId) return // sent from here
        if (receipt.kind != ReceiptPayload.OPENED && receipt.kind != ReceiptPayload.REPLAYED) return
        val item = db.item("in:$peer:${receipt.ref}") ?: return
        if (item.status == Item.STATUS_NEW || item.status == Item.STATUS_REPLAYABLE) {
            deleteMedia(item)
            index.forgetSnap(item.id)
            Notifier.cancel(context, peer)
        }
    }

    private fun friendReceipt(friend: Friend, receipt: MatrixContent.Receipt) {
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

    private fun unreadableItemId(eventId: String) = "unreadable:$eventId"

    /** Events waiting to be shown as "cannot be read" (see [UNREADABLE_AFTER_MS]). */
    private val unreadablePending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * A message that this device cannot decrypt gets a note in the chat instead of silently
     * missing - but only if it stays unreadable for a while: usually its key just arrives a
     * moment later (or comes from the key backup after a login).
     */
    private fun scheduleUnreadableNote(watcher: RoomWatcher, event: IncomingEvent, cause: UtdCause) {
        val peer = watcher.peerId
        if (!event.own && event.sender != peer) return
        val itemId = unreadableItemId(event.eventId)
        if (db.item(itemId) != null || !unreadablePending.add(event.eventId)) return
        scope.launch {
            try {
                delay(UNREADABLE_AFTER_MS)
                processMutex.withLock {
                    if (index.isProcessed(event.eventId)) return@withLock // readable after all
                    val friend = db.friend(peer) ?: return@withLock
                    val note = Item(
                        id = itemId, peerId = peer, outgoing = false, kind = Item.KIND_EVENT,
                        text = unreadableText(cause, friend.username, event.own),
                        status = Item.STATUS_READ, createdAt = event.timestamp,
                    )
                    if (db.insertItem(note)) {
                        AppLog.i(TAG, "Event ${event.eventId} stays unreadable ($cause)")
                        changed()
                    }
                }
            } finally {
                unreadablePending.remove(event.eventId)
            }
        }
    }

    private fun unreadableText(cause: UtdCause, friend: String, own: Boolean): String {
        val what = if (own) "Eine Nachricht, die du von einem anderen Gerät gesendet hast," else "Eine Nachricht von $friend"
        val why = when (cause) {
            UtdCause.WITHHELD_FOR_UNVERIFIED_OR_INSECURE_DEVICE ->
                "Sie wurde diesem Gerät vorenthalten, weil es noch nicht bestätigt war."
            UtdCause.VERIFICATION_VIOLATION ->
                "Der Schlüssel des Absenders hat sich geändert, seit ihr euch bestätigt habt."
            UtdCause.UNSIGNED_DEVICE, UtdCause.UNKNOWN_DEVICE ->
                "Sie kam von einem Gerät, das sein Besitzer nicht bestätigt hat."
            else ->
                "Vermutlich kam sie, als du auf keinem Gerät angemeldet warst – dann hat kein Gerät von dir einen Schlüssel dafür bekommen."
        }
        return "$what kann hier nicht gelesen werden. $why"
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

    // --- for the instrumented tests ---

    /** Snap events this device deleted on the server: (room ID, event ID). */
    internal val redactedForTests: MutableList<Pair<String, String>> = java.util.Collections.synchronizedList(mutableListOf())

    internal fun accessTokenForTests(): String? = client?.session()?.accessToken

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

        @Volatile
        private var sdkReady = false

        /** Once per process: the SDK's async runtime and logging (to logcat; verbose in debug builds). */
        fun initSdk(context: Context) {
            if (sdkReady) return
            synchronized(this) {
                if (sdkReady) return
                // HTTPS certificate checks use Android's trust store; the native side needs the
                // app context for that, before anything else (see org.matrix.rustsdk.Android).
                System.loadLibrary("matrix_sdk_ffi")
                org.matrix.rustsdk.Android.init(context.applicationContext)
                runCatching {
                    initPlatform(
                        TracingConfiguration(
                            // INFO also in release builds while this is a test version: needed to find problems.
                            logLevel = LogLevel.INFO,
                            traceLogPacks = emptyList(),
                            extraTargets = emptyList(),
                            writeToStdoutOrSystem = true,
                            // Kept on the phone for the diagnostics report in the settings.
                            writeToFiles = TracingFileConfiguration(
                                path = java.io.File(io.github.oberlellek.snapcrack.AppLog.directory(context), "sdk").apply { mkdirs() }.path,
                                filePrefix = "sdk",
                                fileSuffix = "log",
                                maxTotalSizeBytes = 8uL * 1024uL * 1024uL,
                                maxAgeSeconds = 3uL * 24uL * 60uL * 60uL,
                            ),
                            sentryConfig = null,
                        ),
                        false,
                    )
                }.onFailure { AppLog.w(TAG, "SDK platform setup failed", it) }
                sdkReady = true
            }
        }
        /**
         * How long a room that just appeared here (a friend request was sent or received, a
         * request was accepted) is left alone before the app reads its members, opens its
         * timeline or subscribes to it. Right after creating or joining a room the SDK has not
         * finished setting it up; others saw native crashes when opening a timeline then
         * (matrix-rust-sdk issue 7265).
         */
        private const val SETTLE_MS = 5_000L
        private const val RECONCILE_EVERY_MS = 30_000L

        /** How long a message may stay undecryptable before the chat says so. */
        private const val UNREADABLE_AFTER_MS = 20_000L
        private const val PUSH_PREFS = "matrix_push"
        private const val WAKE_EVENT = "io.github.oberlellek.snapcrack.wake"
        private const val NOT_READY = "Die Verschlüsselung wird noch eingerichtet, bitte gleich nochmal versuchen"

        /** Receipt reference for screenshots of the chat itself (not of a snap). */
        const val CHAT_REF = "chat"

        /** Item flag: video should loop. */
        const val FLAG_LOOP = "loop"

        /** How long a viewed snap can still be replayed (once) on this device. */
        const val REPLAY_WINDOW_MS = 24 * 60 * 60 * 1000L
    }
}

/** For incoming items: the message ID the sender chose (receipts refer to it). */
val Item.senderMessageId: String get() = id.substringAfterLast(':')
