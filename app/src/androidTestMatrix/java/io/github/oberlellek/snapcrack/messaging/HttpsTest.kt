package io.github.oberlellek.snapcrack.messaging

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Test
import org.junit.runner.RunWith
import org.matrix.rustcomponents.sdk.ClientBuilder

/**
 * The Matrix SDK checks HTTPS certificates through Android's trust store, which needs extra
 * setup (org.matrix.rustsdk.Android). The flow test talks plain HTTP to the CI server, so this
 * test makes one real HTTPS request through the SDK to a public homeserver.
 */
@RunWith(AndroidJUnit4::class)
class HttpsTest {
    @Test
    fun sdkCanTalkHttps() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Messenger(context, "https-check") // sets up the SDK like the app does
        val client = ClientBuilder().homeserverUrl("https://matrix-client.matrix.org").inMemoryStore().build()
        try {
            val details = client.homeserverLoginDetails()
            assertTrue("the server offers some way to log in", details.supportsPasswordLogin() || details.supportsOauthLogin())
        } catch (e: Exception) {
            val text = e.toString().lowercase()
            if (listOf("rustls", "certificate", "verifier", "tls").any { it in text }) throw AssertionError("HTTPS does not work: $e", e)
            assumeNoException("matrix.org not reachable from here", e) // no internet: not this test's business
        }
    }
}
