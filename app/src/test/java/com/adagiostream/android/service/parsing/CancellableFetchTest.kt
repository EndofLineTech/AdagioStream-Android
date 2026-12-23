package com.adagiostream.android.service.parsing

import com.adagiostream.android.model.AccountType
import com.adagiostream.android.testutil.testHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** beads_adagio-cyh: cancelling must abort the HTTP call itself, not wait for the 30 s read timeout. */
@OptIn(ExperimentalCoroutinesApi::class)
class CancellableFetchTest {
    private val server = MockWebServer()
    private val client = testHttpClient()

    @Before
    fun setUp() = server.start()

    @After
    fun tearDown() = server.close()

    private fun base() = server.url("/").toString().trimEnd('/')
    private fun xtream() = AccountType.XtreamCodes(host = base(), username = "u", password = "p")
    private val m3u = "#EXTM3U\n" + (1..2000).joinToString("\n") { "#EXTINF:-1,Ch $it\nhttps://s.example/$it" }

    private fun silent() = MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
    private fun stalledBody(body: String) =
        MockResponse.Builder().code(200).body(body).onResponseBody(SocketEffect.Stall).build()

    private fun assertCancelsPromptly(load: suspend () -> Any) = runBlocking {
        val job = CoroutineScope(Dispatchers.Default).async { load() }
        assertNotNull(server.takeRequest(10, TimeUnit.SECONDS))
        delay(300) // let the client get into the blocking read
        job.cancel()
        assertNotNull("still blocked after cancel", withTimeoutOrNull(5_000) { job.join() })
        assertTrue(job.getCompletionExceptionOrNull() is CancellationException)
        withTimeout(5_000) { while (client.dispatcher.runningCallsCount() > 0) delay(10) }
        assertEquals(1, server.requestCount) // nothing further was requested
    }

    @Test
    fun `M3U cancel with a server that never answers`() {
        server.enqueue(silent())
        assertCancelsPromptly { M3UParser(client).parse("${base()}/list.m3u") }
    }

    @Test
    fun `M3U cancel while the body is stalled`() {
        server.enqueue(stalledBody(m3u))
        assertCancelsPromptly { M3UParser(client).parse("${base()}/list.m3u") }
    }

    @Test
    fun `Xtream cancel with a server that never answers`() {
        server.enqueue(silent())
        assertCancelsPromptly { XtreamCodesApi(client).getChannels(xtream()) }
    }

    @Test
    fun `Xtream cancel while the stream list body is stalled`() {
        val streams = (1..2000).joinToString(",", "[", "]") { """{"stream_id":$it,"name":"Ch $it"}""" }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.queryParameter("action")) {
                null -> MockResponse.Builder().body("""{"user_info":{"status":"Active"}}""").build()
                "get_live_categories" -> MockResponse.Builder().body("[]").build()
                else -> stalledBody(streams)
            }
        }
        runBlocking {
            val job = CoroutineScope(Dispatchers.Default).async { XtreamCodesApi(client).getChannels(xtream()) }
            repeat(3) { assertNotNull(server.takeRequest(10, TimeUnit.SECONDS)) }
            delay(300)
            job.cancel()
            assertNotNull("still blocked after cancel", withTimeoutOrNull(5_000) { job.join() })
            assertTrue(job.getCompletionExceptionOrNull() is CancellationException)
            withTimeout(5_000) { while (client.dispatcher.runningCallsCount() > 0) delay(10) }
        }
    }

    @Test
    fun `short EPG cancel is not turned into an empty guide`() {
        server.enqueue(silent())
        assertCancelsPromptly { XtreamCodesApi(client).getShortEPG(1, xtream(), nowMs = 0) }
    }

    @Test
    fun `guide cancel with a server that never answers`() {
        server.enqueue(silent())
        assertCancelsPromptly { EPGParser(client).parse("${base()}/guide.xml") }
    }

    @Test
    fun `a guide HTTP error releases the connection`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(500).body("x".repeat(200_000)).build())
        runCatching { EPGParser(client).parse("${base()}/guide.xml") }
        assertEquals(client.connectionPool.connectionCount(), client.connectionPool.idleConnectionCount())
    }
}
