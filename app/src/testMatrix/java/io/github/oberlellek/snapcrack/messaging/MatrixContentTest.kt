package io.github.oberlellek.snapcrack.messaging

import io.github.oberlellek.snapcrack.net.ReceiptPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatrixContentTest {
    private val file = buildJsonObject { put("url", "mxc://example.org/media"); put("v", "v2") }

    /** The timeline hands over the whole decrypted event, like "view source" in Element. */
    private fun event(content: String, type: String = "m.room.message") =
        """{"type":"$type","sender":"@anna:example.org","event_id":"${'$'}ev1","content":$content}"""

    @Test
    fun textRoundTrip() {
        val parsed = MatrixContent.parse(event(MatrixContent.text("id-1", "Hallo 😄")), "\$ev1")
        assertEquals(MatrixContent.Text("id-1", "Hallo 😄"), parsed)
    }

    @Test
    fun snapRoundTripKeepsTimerAndLoop() {
        val content = MatrixContent.snap("id-2", "video/mp4", file, 1234, seconds = null, loop = true)
        val json = Json.parseToJsonElement(content).jsonObject
        assertEquals("m.video", json.getValue("msgtype").jsonPrimitive.content) // other clients show a video
        val snap = MatrixContent.parse(event(content), "\$ev2") as MatrixContent.Snap
        assertEquals("id-2", snap.id)
        assertEquals("video/mp4", snap.mediaType)
        assertEquals(null, snap.seconds)
        assertTrue(snap.loop)
        assertEquals(1234L, snap.size)
        assertEquals(file, snap.file)

        val photo = MatrixContent.parse(MatrixContent.snap("id-3", "image/jpeg", file, 1, 5, false), "\$ev3") as MatrixContent.Snap
        assertEquals(5, photo.seconds)
        assertEquals(false, photo.isVideo)
    }

    @Test
    fun receiptRoundTrip() {
        val content = MatrixContent.receipt("id-4", ReceiptPayload.SCREENSHOT, "snap-id", "DEVICEA")
        assertEquals("m.notice", Json.parseToJsonElement(content).jsonObject.getValue("msgtype").jsonPrimitive.content)
        assertEquals(
            MatrixContent.Receipt("id-4", ReceiptPayload.SCREENSHOT, "snap-id", "DEVICEA"),
            MatrixContent.parse(event(content), "\$ev4"),
        )
    }

    @Test
    fun messagesFromOtherMatrixClients() {
        // A plain text or an encrypted image from Element: the event ID becomes the message ID.
        assertEquals(MatrixContent.Text("\$ev5", "hi"), MatrixContent.parse(event("""{"msgtype":"m.text","body":"hi"}"""), "\$ev5"))
        val image = MatrixContent.parse(
            event("""{"msgtype":"m.image","body":"a.png","file":{"url":"mxc://x/y"},"info":{"mimetype":"image/png"}}"""),
            "\$ev6",
        ) as MatrixContent.Snap
        assertEquals("\$ev6", image.id)
        assertEquals("image/png", image.mediaType)
        assertNull(image.seconds)
        // Unencrypted media, edits, other event types and plain notices are ignored.
        assertNull(MatrixContent.parse(event("""{"msgtype":"m.image","body":"a","url":"mxc://x/y"}"""), "e"))
        assertNull(MatrixContent.parse(event("""{"msgtype":"m.text","body":"* x","m.new_content":{"body":"x"}}"""), "e"))
        assertNull(MatrixContent.parse(event("""{"body":"x"}""", type = "m.reaction"), "e"))
        assertNull(MatrixContent.parse(event("""{"msgtype":"m.notice","body":"bot"}"""), "e"))
        assertNull(MatrixContent.parse("not json", "e"))
    }

    @Test
    fun acceptsContentWithoutEnvelope() {
        assertEquals(MatrixContent.Text("id-9", "x"), MatrixContent.parse(MatrixContent.text("id-9", "x"), "e"))
    }

    @Test
    fun timerIsClamped() {
        val content = """{"msgtype":"m.image","body":"Snap","file":{"url":"mxc://x/y"},"${MatrixContent.FIELD}":{"id":"a","seconds":9999}}"""
        assertEquals(60, (MatrixContent.parse(content, "e") as MatrixContent.Snap).seconds)
    }
}
