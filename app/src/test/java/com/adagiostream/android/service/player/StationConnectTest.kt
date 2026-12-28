package com.adagiostream.android.service.player

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket

/** parity-ijd: a station that won't connect, as iOS probeAndRetryStream / streamErrorMessage. */
@OptIn(ExperimentalCoroutinesApi::class)
class StationConnectTest {
    private fun TestScope.connect() = StationConnect { currentTime }

    @Test
    fun `a server that answers is retried 5 times, after 1, 2, 4, 8 and 8 s, then the reply's message`() = runTest {
        val connect = connect()
        val waits = (1..5).map {
            val start = currentTime
            assertNull(connect.retryAfterFailure { 200 })
            currentTime - start
        }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L), waits)
        val start = currentTime
        assertEquals("Server responded but sent no stream data — the source may be down. Try again later.", connect.retryAfterFailure { 200 })
        assertEquals("no probe, no wait", start, currentTime)
    }

    @Test
    fun `the message is the last reply's`() = runTest {
        val messages = mapOf(
            200 to "Server responded but sent no stream data — the source may be down. Try again later.",
            404 to "Stream not found — the channel may have been removed by the provider.",
            500 to "Server error (HTTP 500) — the provider may be having issues. Try again later.",
            503 to "Server error (HTTP 503) — the provider may be having issues. Try again later.",
            405 to "Stream unavailable (HTTP 405) — try again or switch channels.",
        )
        for ((status, message) in messages) {
            val connect = connect()
            repeat(4) { connect.retryAfterFailure { 200 } }
            connect.retryAfterFailure { status }
            assertEquals(message, connect.retryAfterFailure { 200 })
        }
        assertEquals("Stream unavailable — try again or switch channels.", StationConnect.exhaustedMessage(null))
    }

    @Test
    fun `401 and 403 stop at once`() = runTest {
        for (status in listOf(401, 403)) {
            val connect = connect()
            assertNull(connect.retryAfterFailure { 200 })
            val start = currentTime
            assertEquals("Authentication failed — check your provider credentials.", connect.retryAfterFailure { status })
            assertEquals(start, currentTime)
        }
    }

    @Test
    fun `an unreachable server is asked every 2 s, and after 45 s it is given up`() = runTest {
        val asked = mutableListOf<Long>()
        val message = connect().retryAfterFailure { asked += currentTime; null }
        assertEquals("Unable to connect — check your network connection.", message)
        assertEquals((0..22).map { it * 2_000L }, asked)
        assertEquals(46_000L, currentTime)
    }

    @Test
    fun `a server that answers late is retried after its backoff, and each failure has its own 45 s`() = runTest {
        val connect = connect()
        var answers = 0
        assertNull(connect.retryAfterFailure { if (currentTime >= 40_000) 200.also { answers++ } else null })
        assertEquals(41_000L, currentTime)
        val start = currentTime
        assertNull(connect.retryAfterFailure { if (currentTime - start >= 44_000) 200 else null })
        assertEquals(1, answers)
    }

    @Test
    fun `the probe is a HEAD that sends the URL's login and reports the status, or null without an answer`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().code(403).build())
            server.start()
            val url = server.url("/live").newBuilder().username("me").password("pw").build().toString()
            val client = OkHttpClient()
            assertEquals(403, StationConnect.headStatus(client, url, "UA"))
            val request = server.takeRequest()
            assertEquals("HEAD", request.method)
            assertEquals("UA", request.headers["User-Agent"])
            assertEquals(okhttp3.Credentials.basic("me", "pw"), request.headers["Authorization"])
            server.close()
            assertNull(StationConnect.headStatus(client, url, "UA"))
        }
        assertNull(StationConnect.headStatus(OkHttpClient(), "rtsp://127.0.0.1/x", "UA"))
    }

    @Test
    fun `cancelling the probe closes its connection at once`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val check = launch(Dispatchers.IO) { StationConnect.headStatus(OkHttpClient(), "http://127.0.0.1:${server.localPort}/live", "UA") }
            server.accept().use { socket -> // never answers
                socket.soTimeout = 2_000
                val started = System.nanoTime()
                check.cancelAndJoin()
                val input = socket.getInputStream()
                while (input.read() != -1) Unit // the request, then the close
                assertTrue("closed within 2 s, not after the 5 s limit", System.nanoTime() - started < 2_000_000_000)
            }
        }
    }
}
