package com.adagiostream.android.service.metadata

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * beads_adagio-ir7.7: a 200 without a `results` key (rate-limit/error body)
 * must be a failure, not an empty feed — an empty success blanks every
 * channel-list subtitle. Mirrors iOS SXMFeedResponse.results being required.
 */
class XMPlaylistApiFeedTest {

    private lateinit var server: MockWebServer
    private lateinit var api: XMPlaylistApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        api = XMPlaylistApi(client, baseUrl = server.url("/").toString().trimEnd('/'))
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun enqueue(body: String, code: Int = 200) =
        server.enqueue(MockResponse.Builder().code(code).body(body).build())

    @Test
    fun `feed body without results key is a failure`() = runTest {
        enqueue("""{"error":"rate limited"}""")
        assertTrue(api.getFeed().isFailure)

        enqueue("{}")
        assertTrue(api.getFeed().isFailure)
    }

    @Test
    fun `feed with empty results is an empty success`() = runTest {
        enqueue("""{"count":0,"results":[]}""")
        assertEquals(emptyMap<String, Any>(), api.getFeed().getOrThrow())
    }

    @Test
    fun `feed http error is a failure`() = runTest {
        enqueue("", code = 503)
        assertTrue(api.getFeed().isFailure)
    }

    @Test
    fun `feed with a track decodes it by channel`() = runTest {
        enqueue("""{"results":[{"channelId":"siriusxmhits1","track":{"title":"Song","artists":["A","B"]}}]}""")
        val feed = api.getFeed().getOrThrow()
        assertEquals("Song", feed["siriusxmhits1"]?.title)
        assertEquals("A, B", feed["siriusxmhits1"]?.artist)
    }

    @Test
    fun `station body without results key is a failure, not a cleared track`() = runTest {
        enqueue("""{"error":"rate limited"}""")
        assertTrue(api.getRecentTrack("siriusxmhits1").isFailure)
    }
}
