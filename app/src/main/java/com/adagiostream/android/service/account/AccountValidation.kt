package com.adagiostream.android.service.account

import com.adagiostream.android.model.Channel
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Thrown when an M3U/Xtream account fails its pre-save check; the message is user-facing. */
class AccountValidationException(message: String) : Exception(message)

/**
 * Pre-save check for M3U/Xtream accounts, mirroring iOS ProviderManager.validateProvider:
 * load the channels (two attempts, 2 s apart) and reject an empty list. Messages are
 * "<name>: <error>" and "<name>: playlist returned no channels". The error text is redacted
 * and nothing here logs addresses or credentials.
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
    throw AccountValidationException("$name: ${UrlSanitizer.redact(lastError?.message ?: "Unknown error")}")
}
