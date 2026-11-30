package io.github.oberlellek.snapcrack.messaging

import io.github.oberlellek.snapcrack.AppLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails

/** One emoji of the comparison: the same 7 appear on both devices if nobody is in between. */
data class Emoji(val symbol: String, val name: String)

/** What the verification dialog shows. */
sealed interface Verification {
    /** Another device of this account, or a friend, asks to be verified. */
    data class Incoming(val userId: String, val deviceName: String, val ownDevice: Boolean) : Verification

    /** We asked; the other side has to accept on their device. */
    data class Waiting(val ownDevice: Boolean) : Verification

    /** Accepted, the emojis are being computed. */
    data object Starting : Verification

    data class Compare(val emojis: List<Emoji>) : Verification

    /** Confirmed here, waiting for the other side to confirm too. */
    data object Confirmed : Verification

    data object Done : Verification

    data class Failed(val message: String) : Verification
}

/**
 * Emoji verification (SAS) of a new device of the own account or of a friend, on top of the
 * SDK's SessionVerificationController. After it succeeded, the new device is cross-signed:
 * friends' phones trust it and it receives the keys for encrypted messages.
 */
class MatrixVerification(
    private val scope: CoroutineScope,
    private val controller: SessionVerificationController,
    private val ownUserId: String,
    private val _state: MutableStateFlow<Verification?>,
    /**
     * Called after every step. Between friends the steps are messages in their chat, which the
     * SDK only sends between two rounds of its encryption sync (up to 30 s apart); this lets the
     * Messenger send them right away.
     */
    private val onStep: () -> Unit = {},
) : SessionVerificationControllerDelegate {
    val state: StateFlow<Verification?> = _state

    @Volatile
    private var requestedByUs = false

    @Volatile
    private var incoming: SessionVerificationRequestDetails? = null

    init {
        controller.setDelegate(this)
        // While a comparison is running, keep the SDK's queued messages moving (see onStep).
        scope.launch {
            _state.collectLatest { state ->
                val active = state is Verification.Waiting || state is Verification.Incoming ||
                    state == Verification.Starting || state is Verification.Compare || state == Verification.Confirmed
                if (active) {
                    repeat(120) { // at most 5 minutes
                        onStep()
                        delay(2_500)
                    }
                } else if (state == Verification.Done) {
                    // Our last message ("done") may still be queued; the other side waits for it.
                    repeat(4) {
                        onStep()
                        delay(2_500)
                    }
                }
            }
        }
    }

    fun requestOwnDevice() = request(ownDevice = true) { controller.requestDeviceVerification() }

    fun requestUser(userId: String) = request(ownDevice = false) { controller.requestUserVerification(userId) }

    private var resendJob: Job? = null

    /** When an unanswered request was last withdrawn; its "cancelled" callback may come a bit later. */
    @Volatile
    private var withdrawnAt = 0L

    /**
     * Sends the request, and sends it again if nobody answers: a device that does not know the
     * new device's keys yet (right after its login) silently ignores the request.
     */
    private fun request(ownDevice: Boolean, call: suspend () -> Unit) {
        AppLog.i(TAG, "requesting verification (own device: $ownDevice)")
        requestedByUs = true
        _state.value = Verification.Waiting(ownDevice)
        resendJob?.cancel()
        resendJob = scope.launch {
            repeat(RESEND_ATTEMPTS) { attempt ->
                try {
                    if (attempt > 0) {
                        // Withdraw the unanswered request (its "cancelled" callback is expected).
                        withdrawnAt = System.currentTimeMillis()
                        runCatching { controller.cancelVerification() }
                        _state.value = Verification.Waiting(ownDevice)
                    }
                    call()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.w(TAG, "Verification request failed", e)
                    _state.value = Verification.Failed("Anfrage konnte nicht gesendet werden: ${e.message ?: e.javaClass.simpleName}")
                    return@launch
                }
                delay(RESEND_AFTER_MS)
                if (_state.value !is Verification.Waiting) return@launch
            }
        }
    }

    fun accept() {
        val details = incoming ?: return
        _state.value = Verification.Starting
        run("Annehmen fehlgeschlagen") {
            controller.acknowledgeVerificationRequest(details.senderProfile.userId, details.flowId)
            controller.acceptVerificationRequest()
        }
    }

    fun decline() {
        _state.value = null
        run(null) { controller.declineVerification() }
    }

    fun confirm() {
        _state.value = Verification.Confirmed
        run("Bestätigen fehlgeschlagen") {
            controller.approveVerification()
        }
    }

    fun mismatch() {
        _state.value = Verification.Failed("Die Emojis waren verschieden. Die Bestätigung wurde abgebrochen – jemand könnte sich dazwischengeschaltet haben.")
        run(null) { controller.declineVerification() }
    }

    fun cancel() {
        resendJob?.cancel()
        _state.value = null
        run(null) { controller.cancelVerification() }
    }

    fun dismiss() {
        resendJob?.cancel()
        _state.value = null
        requestedByUs = false
        incoming = null
    }

    private fun run(failure: String?, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Verification step failed", e)
                if (failure != null) _state.value = Verification.Failed("$failure: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    // --- callbacks from the SDK (on its own threads) ---

    override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) {
        AppLog.i(TAG, "request received from ${details.senderProfile.userId} device ${details.deviceId}")
        requestedByUs = false
        incoming = details
        val userId = details.senderProfile.userId
        _state.value = Verification.Incoming(
            userId = userId,
            deviceName = details.deviceDisplayName ?: details.deviceId,
            ownDevice = userId == ownUserId,
        )
    }

    override fun didAcceptVerificationRequest() {
        AppLog.i(TAG, "request accepted (requested by us: $requestedByUs)")
        resendJob?.cancel()
        _state.value = Verification.Starting
        // The side that asked starts the emoji comparison.
        if (requestedByUs) run("Emoji-Vergleich konnte nicht starten") { controller.startSasVerification() }
    }

    override fun didStartSasVerification() {
        AppLog.i(TAG, "emoji comparison started")
        if (_state.value !is Verification.Compare) _state.value = Verification.Starting
    }

    override fun didReceiveVerificationData(data: SessionVerificationData) {
        _state.value = when (data) {
            is SessionVerificationData.Emojis -> Verification.Compare(
                data.emojis.mapIndexed { i, emoji ->
                    val index = data.indices.getOrNull(i)?.toInt()?.and(0xff)
                    Emoji(emoji.symbol(), index?.let(GERMAN_NAMES::getOrNull) ?: emoji.description())
                },
            )
            is SessionVerificationData.Decimals -> Verification.Compare(data.values.map { Emoji(it.toString(), "") })
        }
    }

    override fun didFinish() {
        AppLog.i(TAG, "finished")
        _state.value = Verification.Done
    }

    override fun didCancel() {
        AppLog.i(TAG, "cancelled")
        if (System.currentTimeMillis() - withdrawnAt < 5_000) return
        if (_state.value !is Verification.Failed) _state.value = Verification.Failed("Die Bestätigung wurde abgebrochen.")
    }

    override fun didFail() {
        AppLog.w(TAG, "failed")
        _state.value = Verification.Failed("Die Bestätigung ist fehlgeschlagen. Versucht es noch einmal.")
    }

    companion object {
        private const val TAG = "Verification"
        private const val RESEND_ATTEMPTS = 4
        private const val RESEND_AFTER_MS = 15_000L

        /** German names of the 64 SAS emojis, in the order of the Matrix spec. */
        val GERMAN_NAMES = listOf(
            "Hund", "Katze", "Löwe", "Pferd", "Einhorn", "Schwein", "Elefant", "Hase",
            "Panda", "Hahn", "Pinguin", "Schildkröte", "Fisch", "Oktopus", "Schmetterling", "Blume",
            "Baum", "Kaktus", "Pilz", "Globus", "Mond", "Wolke", "Feuer", "Banane",
            "Apfel", "Erdbeere", "Mais", "Pizza", "Kuchen", "Herz", "Lächeln", "Roboter",
            "Hut", "Brille", "Schraubenschlüssel", "Weihnachtsmann", "Daumen hoch", "Regenschirm", "Sanduhr", "Uhr",
            "Geschenk", "Glühbirne", "Buch", "Bleistift", "Büroklammer", "Schere", "Schloss", "Schlüssel",
            "Hammer", "Telefon", "Flagge", "Zug", "Fahrrad", "Flugzeug", "Rakete", "Pokal",
            "Ball", "Gitarre", "Trompete", "Glocke", "Anker", "Kopfhörer", "Ordner", "Stecknadel",
        )
    }
}
