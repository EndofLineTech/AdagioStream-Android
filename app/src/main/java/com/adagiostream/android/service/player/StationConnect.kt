package com.adagiostream.android.service.player

import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * parity-ijd: a live station that won't connect, as on iOS (AudioPlayerService+Reconnect
 * probeAndRetryStream, streamErrorMessage; AudioPlayerService retryAfterBufferingTimeout).
 * [now]: a monotonic clock in ms.
 */
internal class StationConnect(private val now: () -> Long) {
    /** The server's answers so far; the 5th ends the next failure. Zeroed by a new start and by sustained play. */
    var retries = 0
    private var lastStatus: Int? = null

    /**
     * After a failed connection: asks the server every 2 s until it answers, for up to 45 s, then waits
     * 1, 2, 4, 8 or 8 s. null = connect again now; else the message to give up with.
     */
    suspend fun retryAfterFailure(probe: suspend () -> Int?): String? {
        val start = now()
        while (true) {
            if (now() - start > PROBE_LIMIT_MS) return UNREACHABLE_MESSAGE
            if (retries >= MAX_RETRIES) return exhaustedMessage(lastStatus)
            val status = probe()
            if (status == null) {
                delay(PROBE_EVERY_MS)
                continue
            }
            if (status == 401 || status == 403) return AUTH_FAILED_MESSAGE
            lastStatus = status
            retries++
            delay(minOf(1L shl (retries - 1), 8L) * 1_000)
            return null
        }
    }

    companion object {
        const val MAX_RETRIES = 5
        const val PROBE_EVERY_MS = 2_000L
        const val PROBE_LIMIT_MS = 45_000L
        /** Connecting this long without a byte: once more with [REDUCED_BUFFER_SECONDS], then [NO_DATA_MESSAGE]. */
        const val NO_DATA_MS = 20_000L
        const val REDUCED_BUFFER_SECONDS = 3

        const val AUTH_FAILED_MESSAGE = "Authentication failed — check your provider credentials."
        const val UNREACHABLE_MESSAGE = "Unable to connect — check your network connection."
        const val NO_DATA_MESSAGE = "Unable to connect — no data received after multiple attempts. Check your network or provider status."

        /** Retries used up: what the server last answered. The code alone, never the URL. */
        fun exhaustedMessage(status: Int?) = when (status) {
            null -> "Stream unavailable — try again or switch channels."
            200 -> "Server responded but sent no stream data — the source may be down. Try again later."
            401, 403 -> AUTH_FAILED_MESSAGE
            404 -> "Stream not found — the channel may have been removed by the provider."
            in 500..599 -> "Server error (HTTP $status) — the provider may be having issues. Try again later."
            else -> "Stream unavailable (HTTP $status) — try again or switch channels."
        }

        /** The status code only: never the URL. */
        fun statusForLog(status: Int?) = status?.let { "HTTP $it" } ?: "no answer"

        /** A HEAD of [url] with a 5 s limit, as iOS's probe. null: no answer (or not http). Cancelling cancels the request. */
        suspend fun headStatus(client: OkHttpClient, url: String, userAgent: String): Int? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            val request = Request.Builder().url(parsed).head().header("User-Agent", userAgent)
            // OkHttp ignores user:pass@ in a URL; libVLC and our capture send it.
            if (parsed.username.isNotEmpty()) request.header("Authorization", Credentials.basic(parsed.username, parsed.password))
            val call = client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(request.build())
            return suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = cont.resume(null)
                    override fun onResponse(call: Call, response: Response) = cont.resume(response.use { it.code })
                })
            }
        }
    }
}
