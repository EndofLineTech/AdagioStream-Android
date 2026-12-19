package com.adagiostream.android.service.account

import com.adagiostream.android.model.Channel
import com.adagiostream.android.network.HttpStatusException
import com.adagiostream.android.service.parsing.XtreamAuthException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Thrown when an M3U/Xtream account fails its pre-save check; the message is user-facing. */
class AccountValidationException(message: String) : Exception(message)

/**
 * User-facing text for a failed channel load, in iOS's wording. Java, OkHttp and JSON messages name the host,
 * the URL or the response, so only our own exceptions' messages are passed through.
 */
internal fun channelLoadErrorMessage(e: Throwable?): String = when (e) {
    is HttpStatusException, is XtreamAuthException -> e.message.orEmpty()
    is UnknownHostException -> "Network error: A server with the specified hostname could not be found."
    is SocketTimeoutException -> "Network error: The request timed out."
    is ConnectException -> "Network error: Could not connect to the server."
    is SSLException -> "Network error: A secure connection to the server could not be made."
    is IOException -> "Network error: The request failed."
    is SerializationException -> "Data error: The server sent an unexpected response." // before its parent IAE
    is IllegalArgumentException -> "Invalid server URL"
    else -> "Unknown error"
}

/**
 * Pre-save check for M3U/Xtream accounts, mirroring iOS ProviderManager.validateProvider:
 * load the channels (two attempts, 2 s apart) and reject an empty list. Messages are
 * "<name>: <error>" and "<name>: playlist returned no channels". The error text
 * comes from [channelLoadErrorMessage] and nothing here logs addresses or credentials.
 */
internal suspend fun validateChannelAccount(
    name: String,
    attempts: Int = 2,
    retryDelayMs: Long = 2_000,
    load: suspend () -> List<Channel>,
) {
    var lastError: Exception? = null
    for (attempt in 1..attempts) {
        try {
            if (load().isEmpty()) throw AccountValidationException("$name: playlist returned no channels")
            return
        } catch (e: AccountValidationException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = e
            if (attempt < attempts) delay(retryDelayMs)
        }
    }
    throw AccountValidationException("$name: ${channelLoadErrorMessage(lastError)}")
}
