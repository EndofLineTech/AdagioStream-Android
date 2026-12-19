package com.adagiostream.android.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/** A non-2xx answer. The message (iOS wording) is user-facing and never holds the address. */
internal class HttpStatusException(code: Int) : IOException("Server error (HTTP $code)")

/**
 * Runs [request] and [read]s its response on the IO dispatcher. Cancelling the coroutine returns at
 * once and cancels the OkHttp call, which aborts a blocked connect, header wait or body read.
 *
 * execute() rather than enqueue(): a non-IOException thrown by OkHttp reaches the caller instead of
 * crashing an OkHttp thread.
 */
internal suspend fun <T> OkHttpClient.fetch(request: Request, read: (Response) -> T): T =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        Dispatchers.IO.asExecutor().execute {
            cont.resumeWith(runCatching { call.execute().use(read) })
        }
    }
