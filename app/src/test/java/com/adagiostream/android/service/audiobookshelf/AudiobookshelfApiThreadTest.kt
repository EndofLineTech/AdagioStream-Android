package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.testutil.testHttpClient
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

/**
 * beads_adagio-e47: the app calls this API on Main, where reading a reply that has not all arrived yet
 * throws. Every reply is read and closed on another thread.
 */
class AudiobookshelfApiThreadTest {
    private val touchedOn = mutableSetOf<Thread>()

    private fun ResponseBody.watched(): ResponseBody = object : ForwardingSource(source()) {
        override fun read(sink: Buffer, byteCount: Long): Long { touchedOn += Thread.currentThread(); return super.read(sink, byteCount) }
        override fun close() { touchedOn += Thread.currentThread(); super.close() }
    }.buffer().asResponseBody(contentType(), contentLength())

    @Test
    fun `no reply is read or closed on the caller's thread`() = runBlocking {
        val calls = mapOf<String, suspend (AudiobookshelfApi) -> Unit>(
            "status" to { it.getStatus() },
            "libraries" to { it.getLibraries() },
            "item" to { it.getItem("i") },
            "progress" to { it.getEpisodeProgress("i", "e") },
            "play" to { it.openPlaybackSession("i", deviceId = "d") },
            "sync" to { it.syncSession("s", 1.0, 1.0, 1.0) },
            "close" to { it.closeSession("s") },
            "batch" to { it.batchUpdateProgress(listOf(AbsProgressUpdate.of("i", currentTime = 1.0, duration = 2.0, lastUpdate = 1L))) },
        )
        MockWebServer().use { server ->
            server.start()
            val client = testHttpClient().newBuilder().addInterceptor { chain ->
                chain.proceed(chain.request()).let { it.newBuilder().body(it.body.watched()).build() }
            }.build()
            val host = server.url("/").toString().trimEnd('/')
            val api = AudiobookshelfApi(client, host, AudiobookshelfAuth(client, host, "u", "p", AudiobookshelfAuth.Tokens("a", "r")))
            for ((name, call) in calls) {
                touchedOn.clear()
                server.enqueue(MockResponse.Builder().code(200).body("""{"id":"i"}""").build())
                call(api)
                assertTrue("$name was watched", touchedOn.isNotEmpty())
                assertFalse("$name on the caller's thread", Thread.currentThread() in touchedOn)
            }
        }
    }

    @Test
    fun `a failed load says why, without an address or login`() {
        val secret = "http://u:pw@secret.example:13378/x?token=t"
        val connect = ConnectException("Failed to connect to secret.example/10.0.0.5:13378")
        val json = IllegalArgumentException("Unexpected JSON token: {\"accessToken\":\"t\"} $secret")
        val expected = mapOf(
            AudiobookshelfApiException.Unreachable(connect) to "Network error: Could not connect to the server.",
            NavidromeApiException.Unreachable(connect) to "Network error: Could not connect to the server.",
            AudiobookshelfApiException.DecodingError(json) to "Data error: The server sent an unexpected response.",
            NavidromeApiException.DecodingError(json) to "Data error: The server sent an unexpected response.",
            AudiobookshelfApiException.InvalidUrl(secret) to "Invalid server URL",
            NavidromeApiException.InvalidUrl(secret) to "Invalid server URL",
            AudiobookshelfApiException.ServerError(502) to "Server error (HTTP 502).",
            IOException("unexpected end of stream on $secret") to "Network error: The request failed.",
            IllegalStateException(secret) to "Unexpected error (IllegalStateException)",
        )
        for ((e, message) in expected) assertEquals(message, loadErrorMessage(e))
    }
}
