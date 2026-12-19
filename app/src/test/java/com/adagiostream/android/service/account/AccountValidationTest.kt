package com.adagiostream.android.service.account

import com.adagiostream.android.testutil.TestFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLPeerUnverifiedException

/** parity-t68.30: iOS ProviderManager.validateProvider wording and retry behaviour for M3U/Xtream. */
@OptIn(ExperimentalCoroutinesApi::class)
class AccountValidationTest {

    @Test
    fun `non-empty channel list passes`() = runTest {
        validateChannelAccount("Mine") { listOf(TestFixtures.makeChannel()) }
    }

    @Test
    fun `empty channel list is rejected with iOS wording`() = runTest {
        val e = runCatching { validateChannelAccount("Mine") { emptyList() } }.exceptionOrNull()
        assertEquals("Mine: playlist returned no channels", e?.message)
    }

    @Test
    fun `failure is retried once after two seconds then reported with the account name`() = runTest {
        var calls = 0
        val e = runCatching {
            validateChannelAccount("Mine") { calls++; throw IOException("HTTP 503") }
        }.exceptionOrNull()
        assertEquals("Mine: Network error: The request failed.", e?.message)
        assertEquals(2, calls)
        assertEquals(2000L, currentTime)
    }

    @Test
    fun `a second attempt that succeeds passes`() = runTest {
        var calls = 0
        validateChannelAccount("Mine") {
            if (calls++ == 0) throw IOException("blip") else listOf(TestFixtures.makeChannel())
        }
    }

    @Test
    fun `no failure shows an address, host or credentials`() = runTest {
        val secret = "secret.example/get.php?username=bob&password=hunter2"
        val expected = mapOf(
            UnknownHostException("Unable to resolve host \"$secret\"") to
                "Network error: A server with the specified hostname could not be found.",
            SocketTimeoutException("failed to connect to $secret") to "Network error: The request timed out.",
            ConnectException("Failed to connect to $secret") to "Network error: Could not connect to the server.",
            SSLPeerUnverifiedException("Hostname $secret not verified") to
                "Network error: A secure connection to the server could not be made.",
            IOException("CLEARTEXT communication to $secret not permitted") to "Network error: The request failed.",
            SerializationException("JSON input: http://$secret") to "Data error: The server sent an unexpected response.",
            IllegalArgumentException("Invalid URL host: \"$secret\"") to "Invalid server URL",
            IllegalStateException(secret) to "Unknown error",
        )
        for ((error, message) in expected) {
            val e = runCatching { validateChannelAccount("Mine") { throw error } }.exceptionOrNull()
            assertEquals("Mine: $message", e?.message)
        }
    }

    @Test
    fun `cancellation is not turned into a validation error`() = runTest {
        val e = runCatching {
            validateChannelAccount("Mine") { throw kotlinx.coroutines.CancellationException("x") }
        }.exceptionOrNull()
        assertEquals(true, e is kotlinx.coroutines.CancellationException)
    }
}
