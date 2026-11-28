package io.github.oberlellek.snapcrack.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Byte arrays travel as standard base64 strings (what Go's encoding/json expects). */
object Base64Bytes : KSerializer<ByteArray> {
    override val descriptor = PrimitiveSerialDescriptor("Base64Bytes", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ByteArray) = encoder.encodeString(Base64.getEncoder().encodeToString(value))
    override fun deserialize(decoder: Decoder): ByteArray = Base64.getDecoder().decode(decoder.decodeString())
}

@Serializable
data class ServerInfo(val name: String, val api: Int, val inviteRequired: Boolean, val retentionHours: Int, val maxBlobBytes: Long)

@Serializable
data class Registered(val userId: String, val username: String, val token: String)

@Serializable
data class Me(val userId: String, val username: String, val hasPush: Boolean = false)

@Serializable
data class PublicUser(
    val userId: String,
    val username: String,
    @Serializable(with = Base64Bytes::class) val boxKey: ByteArray,
    @Serializable(with = Base64Bytes::class) val signKey: ByteArray,
)

@Serializable
data class FriendJson(
    val userId: String,
    val username: String,
    @Serializable(with = Base64Bytes::class) val boxKey: ByteArray,
    @Serializable(with = Base64Bytes::class) val signKey: ByteArray,
    val since: Long,
)

@Serializable
data class FriendRequestJson(val id: String, val user: PublicUser, val createdAt: Long)

@Serializable
data class FriendsResponse(
    val friends: List<FriendJson>,
    val incoming: List<FriendRequestJson>,
    val outgoing: List<FriendRequestJson>,
)

@Serializable
data class FriendRequestResult(val status: String, val id: String)

@Serializable
data class InboxMessage(
    val id: String,
    val senderId: String,
    @Serializable(with = Base64Bytes::class) val envelope: ByteArray,
    val blobId: String? = null,
    val blobSize: Long = 0,
    val createdAt: Long,
)

@Serializable
private data class InboxResponse(val messages: List<InboxMessage>)

@Serializable
data class OutgoingEnvelope(val userId: String, @Serializable(with = Base64Bytes::class) val envelope: ByteArray)

@Serializable
private data class SendRequest(val blobId: String, val recipients: List<OutgoingEnvelope>)

@Serializable
private data class SendResponse(val messageIds: List<String>)

@Serializable
private data class BlobResponse(val blobId: String, val size: Long)

@Serializable
private data class ErrorResponse(val error: String = "", val message: String = "")

@Serializable
private data class RegisterRequest(
    val username: String,
    val inviteCode: String,
    @Serializable(with = Base64Bytes::class) val boxKey: ByteArray,
    @Serializable(with = Base64Bytes::class) val signKey: ByteArray,
)

@Serializable
private data class UsernameRequest(val username: String)

@Serializable
private data class PushRequest(val endpoint: String)

@Serializable
private data class AckRequest(val ids: List<String>)

/** An error answer from the server. [code] is machine readable, [message] is German UI text. */
class ApiException(val status: Int, val code: String, message: String) : IOException(message)

/**
 * Thin client for the Snapcrack server API. All methods do blocking I/O on [Dispatchers.IO].
 */
class ApiClient(serverUrl: String, private val token: String? = null, http: OkHttpClient = defaultHttp) {
    private val base: HttpUrl = normalizeServerUrl(serverUrl).toHttpUrl()
    private val http = http
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun info(): ServerInfo = get("v1/info")
    suspend fun me(): Me = get("v1/me")
    suspend fun register(username: String, inviteCode: String, boxKey: ByteArray, signKey: ByteArray): Registered =
        post("v1/register", RegisterRequest(username, inviteCode, boxKey, signKey))

    suspend fun deleteAccount() = send("DELETE", "v1/me", null)
    suspend fun setPushEndpoint(endpoint: String) = send("PUT", "v1/me/push", jsonBody(PushRequest(endpoint)))
    suspend fun user(username: String): PublicUser = get("v1/users/$username")
    suspend fun friends(): FriendsResponse = get("v1/friends")
    suspend fun requestFriend(username: String): FriendRequestResult = post("v1/friends/requests", UsernameRequest(username))
    suspend fun acceptRequest(id: String) = send("POST", "v1/friends/requests/$id/accept", "".toRequestBody())
    suspend fun deleteRequest(id: String) = send("DELETE", "v1/friends/requests/$id", null)
    suspend fun removeFriend(userId: String) = send("DELETE", "v1/friends/$userId", null)
    suspend fun inbox(): List<InboxMessage> = get<InboxResponse>("v1/inbox").messages
    suspend fun ack(ids: List<String>) {
        if (ids.isNotEmpty()) send("POST", "v1/inbox/ack", jsonBody(AckRequest(ids)))
    }

    suspend fun sendMessages(blobId: String?, recipients: List<OutgoingEnvelope>): List<String> =
        post<SendRequest, SendResponse>("v1/messages", SendRequest(blobId ?: "", recipients)).messageIds

    suspend fun uploadBlob(file: File): String {
        val body = file.asRequestBody(OCTET)
        return execute(request("v1/blobs").post(body)) { json.decodeFromString<BlobResponse>(it.body.string()).blobId }
    }

    suspend fun downloadBlob(blobId: String, target: File) {
        execute(request("v1/blobs/$blobId").get()) { response ->
            target.outputStream().use { out -> response.body.byteStream().use { it.copyTo(out) } }
        }
    }

    /** Opens the live event stream; [onEvent] gets "inbox" or "friends". */
    fun events(onEvent: (String) -> Unit, onClosed: (Throwable?) -> Unit): EventSource {
        val streaming = http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build()
        return EventSources.createFactory(streaming).newEventSource(
            request("v1/events").get().build(),
            object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    onEvent(type ?: "message")
                }

                override fun onClosed(eventSource: EventSource) = onClosed(null)
                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) =
                    onClosed(t ?: IOException("HTTP ${response?.code}"))
            },
        )
    }

    // --- plumbing ---

    private fun request(path: String): Request.Builder {
        val builder = Request.Builder().url(base.resolve(path)!!)
        token?.let { builder.header("Authorization", "Bearer $it") }
        return builder
    }

    private inline fun <reified T> jsonBody(value: T): RequestBody = json.encodeToString(value).toRequestBody(JSON)

    private suspend inline fun <reified T> get(path: String): T =
        execute(request(path).get()) { json.decodeFromString<T>(it.body.string()) }

    private suspend inline fun <reified B, reified T> post(path: String, body: B): T =
        execute(request(path).post(jsonBody(body))) { json.decodeFromString<T>(it.body.string()) }

    private suspend fun send(method: String, path: String, body: RequestBody?) {
        execute(request(path).method(method, body)) { }
    }

    private suspend fun <T> execute(builder: Request.Builder, read: (Response) -> T): T = withContext(Dispatchers.IO) {
        http.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                val error = runCatching { json.decodeFromString<ErrorResponse>(response.body.string()) }.getOrNull()
                throw ApiException(
                    response.code,
                    error?.error ?: "http_${response.code}",
                    error?.message?.ifEmpty { null } ?: "Serverfehler (HTTP ${response.code})",
                )
            }
            read(response)
        }
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()

        val defaultHttp: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()

        /** "snap.example.org" -> "https://snap.example.org/" */
        fun normalizeServerUrl(input: String): String {
            var url = input.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
            if (!url.endsWith("/")) url += "/"
            return url
        }
    }
}

/** What is inside an envelope, after decryption. Only the two phones ever see this. */
@Serializable
data class Payload(
    val v: Int = 1,
    /** Message ID chosen by the sender; receipts refer to it. */
    val id: String,
    val sentAt: Long,
    val type: String,
    val snap: SnapPayload? = null,
    val text: String? = null,
    val receipt: ReceiptPayload? = null,
) {
    companion object {
        const val TYPE_SNAP = "snap"
        const val TYPE_TEXT = "text"
        const val TYPE_RECEIPT = "receipt"

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun decode(bytes: ByteArray): Payload = json.decodeFromString(bytes.decodeToString())
        fun encode(payload: Payload): ByteArray = json.encodeToString(payload).encodeToByteArray()
    }
}

@Serializable
data class SnapPayload(
    @SerialName("mediaType") val mediaType: String,
    /** Key of the encrypted file (serialized streaming-AEAD keyset). */
    @Serializable(with = Base64Bytes::class) val key: ByteArray,
    /** How long a photo is shown; null = until tapped. */
    val seconds: Int? = null,
    /** Videos: play in a loop until tapped instead of once. */
    val loop: Boolean = false,
)

@Serializable
data class ReceiptPayload(val kind: String, val ref: String) {
    companion object {
        const val OPENED = "opened"
        const val SCREENSHOT = "screenshot"
        const val SAVED = "saved"
        const val REPLAYED = "replayed"
    }
}
