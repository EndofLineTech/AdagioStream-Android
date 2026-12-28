package com.adagiostream.android.service.parsing

import com.adagiostream.android.model.AccountType
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** parity-409: as iOS XtreamCodesAPI.fetch, each request is retried once on a 5xx or a reply that does not decode. */
class XtreamCodesApiRetryTest {
    private val login = AccountType.XtreamCodes(host = "http://example.com", username = "u", password = "p")
    private val auth = """{"user_info":{"status":"Active","auth":1,"allowed_output_formats":["ts"]}}"""
    private val actions = CopyOnWriteArrayList<String>()

    /** [reply] gives the code and body of the n-th request (from 1) of an action; null is a dropped connection. */
    private fun api(reply: (action: String, n: Int) -> Pair<Int, String>?): XtreamCodesApi {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val action = chain.request().url.queryParameter("action") ?: "auth"
            actions += action
            val (code, body) = reply(action, actions.count { it == action }) ?: throw IOException("dropped")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaTypeOrNull())).build()
        }).build()
        return XtreamCodesApi(client, retryDelayMs = 0)
    }

    private fun ok(action: String) = 200 to when (action) {
        "get_live_categories" -> """[{"category_id":"1","category_name":"News"}]"""
        "get_live_streams" -> """[{"stream_id":1,"name":"One","category_id":"1"}]"""
        else -> auth
    }

    @Test
    fun `a 5xx on any request is retried once`() = runBlocking {
        val channels = api { action, n -> if (n == 1) 503 to "" else ok(action) }.getChannels(login)
        assertEquals(1, channels.size)
        assertEquals(listOf("auth", "auth", "get_live_categories", "get_live_categories", "get_live_streams", "get_live_streams"), actions)
    }

    @Test
    fun `a garbled reply is retried once`() = runBlocking {
        val channels = api { action, n -> if (n == 1) 200 to "<html>busy" else ok(action) }.getChannels(login)
        assertEquals(1, channels.size)
        assertEquals(6, actions.size)
    }

    @Test
    fun `a second 5xx fails with the fixed wording`() {
        val e = assertThrows(IOException::class.java) { runBlocking { api { _, _ -> 500 to "" }.getChannels(login) } }
        assertEquals("Server error (HTTP 500)", e.message)
        assertEquals(listOf("auth", "auth"), actions)
    }

    @Test
    fun `a 4xx and a dropped connection are not retried`() {
        assertThrows(IOException::class.java) { runBlocking { api { _, _ -> 404 to "" }.getChannels(login) } }
        assertEquals(listOf("auth"), actions)
        actions.clear()
        assertThrows(IOException::class.java) { runBlocking { api { _, _ -> null }.getChannels(login) } }
        assertEquals(listOf("auth"), actions)
    }
}
