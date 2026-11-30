package io.github.oberlellek.snapcrack.messaging

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import kotlin.random.Random

/**
 * Registration with token, encrypted media up/download and the device list against a real
 * Synapse. Skipped unless SNAPCRACK_TEST_MATRIX (homeserver URL) and SNAPCRACK_TEST_MATRIX_TOKEN
 * (registration token) are set, e.g. by the CI job that deploys Synapse with the Ansible role.
 */
class MatrixRestTest {
    private val server = System.getenv("SNAPCRACK_TEST_MATRIX").orEmpty()
    private val token = System.getenv("SNAPCRACK_TEST_MATRIX_TOKEN").orEmpty()
    private val http = OkHttpClient()
    private val password = "correct horse battery"

    @get:Rule
    val tmp = TemporaryFolder()

    private fun login(username: String, deviceId: String): String {
        val body = """{"type":"m.login.password","identifier":{"type":"m.id.user","user":"$username"},"password":"$password","device_id":"$deviceId"}"""
        val request = Request.Builder().url(MatrixRest.normalize(server) + "_matrix/client/v3/login")
            .post(body.toRequestBody("application/json".toMediaType())).build()
        return http.newCall(request).execute().use { response ->
            val text = response.body.string()
            if (!response.isSuccessful) fail("login failed: $text")
            Json.parseToJsonElement(text).jsonObject.getValue("access_token").jsonPrimitive.content
        }
    }

    @Test
    fun registrationMediaAndDevices() = runBlocking {
        assumeTrue("no Matrix test server configured", server.isNotEmpty())
        val rest = MatrixRest(server)
        rest.checkServer()
        val name = "rest_" + UUID.randomUUID().toString().take(6)

        // Wrong token, then right token, then the name is taken.
        try {
            rest.register(name, password, "wrong-token-123")
            fail("registered with a wrong token")
        } catch (e: MatrixApiException) {
            assertEquals("Registrierungs-Token ungültig", e.message)
        }
        rest.register(name, password, token)
        try {
            rest.register(name, password, token)
            fail("registered the same name twice")
        } catch (e: MatrixApiException) {
            assertEquals("Dieser Benutzername ist schon vergeben", e.message)
        }

        // Encrypted upload and authenticated download give back the same bytes.
        val accessToken = login(name, "PHONE1")
        val authed = MatrixRest(server, accessToken = { accessToken })
        val plain = Random(7).nextBytes(300_000)
        val input = File(tmp.root, "p").apply { writeBytes(plain) }
        val encrypted = File(tmp.root, "e")
        val keys = MatrixAttachment.encrypt(input, encrypted)
        val mxc = authed.upload(encrypted)
        assertTrue(mxc, mxc.startsWith("mxc://"))
        val downloaded = File(tmp.root, "d")
        authed.download(mxc, downloaded)
        val out = File(tmp.root, "o")
        MatrixAttachment.decrypt(keys, downloaded, out)
        assertArrayEquals(plain, out.readBytes())

        // Two devices; the second one is signed out with the password.
        login(name, "PHONE2")
        assertEquals(setOf("PHONE1", "PHONE2"), authed.devices().map { it.id }.toSet())
        try {
            authed.deleteDevice("PHONE2", "@$name:x", "wrong password")
            fail("deleted a device with a wrong password")
        } catch (e: MatrixApiException) {
            assertTrue(e.message, e.status == 401 || e.status == 403)
        }
        val userId = "@$name:" + mxc.removePrefix("mxc://").substringBefore('/')
        authed.deleteDevice("PHONE2", userId, password)
        assertEquals(listOf("PHONE1"), authed.devices().map { it.id })

        // Waking the own device's sync: an empty to-device message is accepted.
        authed.sendToDevice(userId, "PHONE1", "io.github.oberlellek.snapcrack.wake")
        // A brand-new account has no cross-signing identity until a client creates one.
        assertEquals(false, authed.hasCrossSigningIdentity(userId))

        // Without an own gateway the public UnifiedPush gateway is used.
        assertEquals(MatrixRest.PUBLIC_GATEWAY, rest.pushGateway("http://127.0.0.1:9/upTopic?up=1"))
    }

    @Test
    fun mxcParsing() {
        assertEquals("example.org" to "abc123", MatrixRest.parseMxc("mxc://example.org/abc123"))
        listOf("https://x/y", "mxc://example.org", "mxc:///x").forEach {
            try {
                MatrixRest.parseMxc(it)
                fail("accepted $it")
            } catch (_: IllegalArgumentException) {
            }
        }
    }
}
