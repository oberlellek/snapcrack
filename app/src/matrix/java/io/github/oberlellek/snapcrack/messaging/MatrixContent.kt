package io.github.oberlellek.snapcrack.messaging

import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Snapcrack messages as standard Matrix room messages (m.room.message), so the SDK encrypts,
 * syncs and shows them like any other message. Snapcrack's own details (timer, loop, receipts)
 * sit in an extra field that other Matrix clients simply ignore:
 *
 * - text: m.text
 * - snap: m.image / m.video with an encrypted "file", plus timer and loop
 * - receipt (opened, screenshot, saved, replayed): m.notice with a readable body
 *
 * Every message carries an id chosen by the sender; receipts refer to snaps by it, and the
 * sender's other devices use it to recognise their own messages.
 */
object MatrixContent {
    const val FIELD = "io.github.oberlellek.snapcrack"
    const val VERSION = 1

    sealed interface Message {
        val id: String
    }

    data class Text(override val id: String, val body: String) : Message

    data class Snap(
        override val id: String,
        val mediaType: String,
        val file: JsonObject,
        val size: Long,
        val seconds: Int?,
        val loop: Boolean,
    ) : Message {
        val isVideo: Boolean get() = mediaType.startsWith("video/")
    }

    /** [device]: which device of the sender sent it (its other devices act on it, it does not). */
    data class Receipt(override val id: String, val kind: String, val ref: String, val device: String?) : Message

    private val json = Json { ignoreUnknownKeys = true }

    fun text(id: String, body: String): String = buildJsonObject {
        put("msgtype", "m.text")
        put("body", body)
        putJsonObject(FIELD) {
            put("v", VERSION)
            put("id", id)
        }
    }.toString()

    fun snap(id: String, mediaType: String, file: JsonObject, size: Long, seconds: Int?, loop: Boolean): String {
        val video = mediaType.startsWith("video/")
        return buildJsonObject {
            put("msgtype", if (video) "m.video" else "m.image")
            put("body", if (video) "Video-Snap" else "Snap")
            put("file", file)
            putJsonObject("info") {
                put("mimetype", mediaType)
                put("size", size)
            }
            putJsonObject(FIELD) {
                put("v", VERSION)
                put("id", id)
                if (seconds != null) put("seconds", seconds)
                put("loop", loop)
            }
        }.toString()
    }

    fun receipt(id: String, kind: String, ref: String, device: String): String = buildJsonObject {
        put("msgtype", "m.notice")
        put("body", receiptText(kind))
        putJsonObject(FIELD) {
            put("v", VERSION)
            put("id", id)
            putJsonObject("receipt") {
                put("kind", kind)
                put("ref", ref)
                put("device", device)
            }
        }
    }.toString()

    private fun receiptText(kind: String) = when (kind) {
        ReceiptPayload.OPENED -> "hat den Snap angesehen"
        ReceiptPayload.SCREENSHOT -> "hat einen Screenshot gemacht"
        ReceiptPayload.SAVED -> "hat den Snap gespeichert"
        ReceiptPayload.REPLAYED -> "hat den Snap nochmal angesehen"
        else -> "Snapcrack: $kind"
    }

    /**
     * Reads a decrypted event, either the whole event ({"type": ..., "content": {...}}) or only
     * its content. [eventId] is used as id for messages from other Matrix clients.
     */
    fun parse(eventJson: String, eventId: String): Message? {
        val root = runCatching { json.parseToJsonElement(eventJson).jsonObject }.getOrNull() ?: return null
        val type = root["type"]?.jsonPrimitive?.content
        if (type != null && type != "m.room.message") return null
        val content = (root["content"] as? JsonObject) ?: if (type == null) root else return null
        if (content.containsKey("m.new_content")) return null // edits are not supported
        val own = content[FIELD] as? JsonObject
        val id = own?.get("id")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.length <= 100 } ?: eventId
        return when (content["msgtype"]?.jsonPrimitive?.content) {
            "m.text" -> Text(id, content["body"]?.jsonPrimitive?.content.orEmpty())
            "m.image", "m.video" -> {
                val file = content["file"] as? JsonObject ?: return null // unencrypted media is not accepted
                val info = content["info"] as? JsonObject
                val video = content["msgtype"]?.jsonPrimitive?.content == "m.video"
                val mime = info?.get("mimetype")?.jsonPrimitive?.content
                    ?.takeIf { it.startsWith("image/") || it.startsWith("video/") }
                    ?: if (video) "video/mp4" else "image/jpeg"
                Snap(
                    id = id,
                    mediaType = mime,
                    file = file,
                    size = info?.get("size")?.jsonPrimitive?.longOrNull ?: 0,
                    seconds = own?.get("seconds")?.jsonPrimitive?.intOrNull?.coerceIn(1, 60),
                    loop = own?.get("loop")?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
            "m.notice" -> {
                val receipt = own?.get("receipt") as? JsonObject ?: return null
                Receipt(
                    id = id,
                    kind = receipt["kind"]?.jsonPrimitive?.content ?: return null,
                    ref = receipt["ref"]?.jsonPrimitive?.content ?: return null,
                    device = receipt["device"]?.jsonPrimitive?.content,
                )
            }
            else -> null
        }
    }
}
