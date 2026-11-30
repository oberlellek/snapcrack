package io.github.oberlellek.snapcrack.messaging

import io.github.oberlellek.snapcrack.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

/** An error answer of the homeserver, with a German message for the UI. */
class MatrixApiException(val status: Int, val errcode: String, message: String) : IOException(message)

/**
 * The few Matrix client-server API calls the SDK does not offer (or not the way we need them):
 * registration with a token, streaming media up- and download, the device list, and push
 * gateway discovery. Everything else (sync, encryption, rooms) goes through the Matrix SDK.
 */
class MatrixRest(serverUrl: String, private val accessToken: () -> String? = { null }, private val http: OkHttpClient = ApiClient.defaultHttp) {
    val baseUrl: String = normalize(serverUrl)
    private val json = Json { ignoreUnknownKeys = true }

    data class Device(val id: String, val name: String, val lastSeen: Long)

    /** Server answers to the start of a registration; used to check the address before anything else. */
    suspend fun checkServer() {
        val response = call("GET", "_matrix/client/versions", null, auth = false)
        if (response["versions"] == null) throw IOException("Das ist kein Matrix-Server")
    }

    /**
     * Creates an account. Synapse asks for the registration token (and possibly a dummy step)
     * through "user-interactive authentication"; this walks through those steps.
     */
    suspend fun register(username: String, password: String, registrationToken: String) {
        val base = buildJsonObject {
            put("username", username)
            put("password", password)
            put("inhibit_login", true) // the SDK logs in afterwards and creates the device
        }
        var answer = uia("POST", "_matrix/client/v3/register", base, null) ?: return
        repeat(4) {
            val session = answer["session"]?.jsonPrimitive?.content
            val done = answer["completed"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val stage = answer["flows"]?.jsonArray
                ?.map { flow -> flow.jsonObject.getValue("stages").jsonArray.map { it.jsonPrimitive.content } }
                ?.firstOrNull { stages -> stages.all { it in SUPPORTED_STAGES } }
                ?.firstOrNull { it !in done }
                ?: throw IOException("Der Server verlangt einen Registrierungsschritt, den die App nicht kann")
            val auth = buildJsonObject {
                put("type", stage)
                if (session != null) put("session", session)
                if (stage == "m.login.registration_token") put("token", registrationToken)
            }
            answer = uia("POST", "_matrix/client/v3/register", base, auth) ?: return
        }
        throw IOException("Registrierung nicht abgeschlossen")
    }

    /** Uploads an (already encrypted) file and returns its mxc:// URI. */
    suspend fun upload(file: File): String {
        val url = "${baseUrl}_matrix/media/v3/upload".toHttpUrl().newBuilder().addQueryParameter("filename", "snap").build()
        val request = Request.Builder().url(url).post(file.asRequestBody(OCTET))
        return execute(request, auth = true)["content_uri"]?.jsonPrimitive?.content ?: throw IOException("Upload ohne Adresse")
    }

    /** Downloads media by its mxc:// URI (authenticated media) into [target]. */
    suspend fun download(mxc: String, target: File) {
        val (server, mediaId) = parseMxc(mxc)
        val url = "${baseUrl}_matrix/client/v1/media/download".toHttpUrl().newBuilder()
            .addPathSegment(server).addPathSegment(mediaId).build()
        withContext(Dispatchers.IO) {
            http.newCall(authorized(Request.Builder().url(url).get())).execute().use { response ->
                if (!response.isSuccessful) throw error(response.code, response.body.string())
                target.outputStream().use { response.body.byteStream().copyTo(it) }
            }
        }
    }

    suspend fun devices(): List<Device> =
        call("GET", "_matrix/client/v3/devices", null)["devices"]?.jsonArray.orEmpty().map {
            val o = it.jsonObject
            Device(
                id = o.getValue("device_id").jsonPrimitive.content,
                name = o["display_name"]?.jsonPrimitive?.content ?: o.getValue("device_id").jsonPrimitive.content,
                lastSeen = o["last_seen_ts"]?.jsonPrimitive?.longOrNull ?: 0,
            )
        }

    /** Signs out another device of this account (needs the password again). */
    suspend fun deleteDevice(deviceId: String, userId: String, password: String) {
        val path = "_matrix/client/v3/devices/${encode(deviceId)}"
        val answer = uia("DELETE", path, buildJsonObject {}, null) ?: return
        val auth = buildJsonObject {
            put("type", "m.login.password")
            answer["session"]?.jsonPrimitive?.content?.let { put("session", it) }
            putJsonObject("identifier") {
                put("type", "m.id.user")
                put("user", userId)
            }
            put("password", password)
        }
        uia("DELETE", path, buildJsonObject {}, auth)?.let { throw IOException("Gerät nicht abgemeldet") }
    }

    /**
     * Sends an empty (unencrypted) to-device message to one device. Used to wake this device's own
     * encryption sync, which then sends what the SDK has queued.
     */
    suspend fun sendToDevice(userId: String, deviceId: String, eventType: String) {
        val body = buildJsonObject {
            putJsonObject("messages") { putJsonObject(userId) { putJsonObject(deviceId) {} } }
        }
        call("PUT", "_matrix/client/v3/sendToDevice/${encode(eventType)}/${java.util.UUID.randomUUID()}", body)
    }

    /** Does the account have a cross-signing identity (master key) on the server? */
    suspend fun hasCrossSigningIdentity(userId: String): Boolean {
        val body = buildJsonObject { putJsonObject("device_keys") { put(userId, kotlinx.serialization.json.JsonArray(emptyList())) } }
        val answer = call("POST", "_matrix/client/v3/keys/query", body)
        return (answer["master_keys"] as? JsonObject)?.containsKey(userId) == true
    }

    /**
     * Finds the Matrix push gateway for a UnifiedPush endpoint. ntfy (also self-hosted) offers
     * one at /_matrix/push/v1/notify on the same host; otherwise the public UnifiedPush gateway
     * is used.
     */
    suspend fun pushGateway(endpoint: String): String {
        val url = endpoint.toHttpUrl()
        val own = url.newBuilder().encodedPath("/_matrix/push/v1/notify").query(null).build().toString()
        val offered = runCatching {
            val answer = execute(Request.Builder().url(own).get(), auth = false)
            answer["unifiedpush"]?.jsonObject?.get("gateway")?.jsonPrimitive?.content == "matrix"
        }.getOrDefault(false)
        return if (offered) own else PUBLIC_GATEWAY
    }

    // --- plumbing ---

    /** One user-interactive-auth round: null when done, otherwise the 401 answer with the next steps. */
    private suspend fun uia(method: String, path: String, body: JsonObject, auth: JsonObject?): JsonObject? {
        val full = if (auth == null) body else JsonObject(body + ("auth" to auth))
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(baseUrl + path).method(method, full.toString().toRequestBody(JSON))
            http.newCall(authorized(request)).execute().use { response ->
                val text = response.body.string()
                when {
                    response.isSuccessful -> null
                    response.code == 401 -> {
                        val answer = parseObject(text)
                        // A 401 with an error code means this step failed (wrong token or password).
                        if (answer.containsKey("errcode")) throw error(response.code, text)
                        answer
                    }
                    else -> throw error(response.code, text)
                }
            }
        }
    }

    private suspend fun call(method: String, path: String, body: JsonElement?, auth: Boolean = true): JsonObject {
        val request = Request.Builder().url(baseUrl + path).method(method, body?.toString()?.toRequestBody(JSON))
        return execute(request, auth)
    }

    private suspend fun execute(request: Request.Builder, auth: Boolean): JsonObject = withContext(Dispatchers.IO) {
        http.newCall(if (auth) authorized(request) else request.build()).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) throw error(response.code, text)
            parseObject(text)
        }
    }

    private fun authorized(request: Request.Builder): Request {
        accessToken()?.let { request.header("Authorization", "Bearer $it") }
        return request.build()
    }

    private fun parseObject(text: String): JsonObject =
        runCatching { json.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }

    private fun error(status: Int, text: String): MatrixApiException {
        val answer = parseObject(text)
        val code = answer["errcode"]?.jsonPrimitive?.content.orEmpty()
        val serverMessage = answer["error"]?.jsonPrimitive?.content.orEmpty()
        return MatrixApiException(status, code, describe(status, code, serverMessage))
    }

    companion object {
        const val PUBLIC_GATEWAY = "https://matrix.gateway.unifiedpush.org/_matrix/push/v1/notify"
        private val SUPPORTED_STAGES = setOf("m.login.registration_token", "m.login.dummy")
        private val JSON = "application/json".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()

        /** "matrix.example.org" -> "https://matrix.example.org/" */
        fun normalize(input: String): String = ApiClient.normalizeServerUrl(input)

        fun parseMxc(mxc: String): Pair<String, String> {
            require(mxc.startsWith("mxc://")) { "Not an mxc URI: $mxc" }
            val rest = mxc.removePrefix("mxc://")
            val slash = rest.indexOf('/')
            require(slash > 0 && slash < rest.length - 1) { "Not an mxc URI: $mxc" }
            return rest.substring(0, slash) to rest.substring(slash + 1)
        }

        private fun encode(segment: String) = java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

        fun describe(status: Int, code: String, serverMessage: String): String = when (code) {
            "M_USER_IN_USE" -> "Dieser Benutzername ist schon vergeben"
            "M_INVALID_USERNAME" -> "Ungültiger Benutzername"
            "M_EXCLUSIVE" -> "Dieser Benutzername ist reserviert"
            "M_WEAK_PASSWORD" -> "Das Passwort ist zu schwach (mindestens 8 Zeichen)"
            "M_FORBIDDEN" -> if (serverMessage.contains("password", ignoreCase = true)) "Benutzername oder Passwort falsch" else "Nicht erlaubt: $serverMessage"
            "M_UNAUTHORIZED" -> if (serverMessage.contains("token", ignoreCase = true)) "Registrierungs-Token ungültig" else "Nicht erlaubt: $serverMessage"
            "M_LIMIT_EXCEEDED" -> "Zu viele Versuche, bitte kurz warten"
            "M_TOO_LARGE" -> "Die Datei ist zu groß für den Server"
            "M_NOT_FOUND" -> "Nicht gefunden"
            "M_UNKNOWN_TOKEN" -> "Abgemeldet: bitte neu anmelden"
            else -> "Serverfehler $status${if (serverMessage.isNotEmpty()) ": $serverMessage" else ""}"
        }
    }
}
