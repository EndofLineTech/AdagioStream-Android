@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.adagiostream.android.service.parsing

import androidx.annotation.VisibleForTesting
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.network.HttpStatusException
import com.adagiostream.android.network.fetch
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromStream
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The server rejected the login, or the account is expired, banned or disabled. Fixed text; the server's own is never shown. */
internal class XtreamAuthException(status: String?) : Exception(
    when (status?.lowercase()) {
        "expired" -> "This account has expired."
        "banned" -> "This account is banned."
        "disabled" -> "This account is disabled."
        else -> "Authentication failed. Check your username and password."
    },
)

private val REFUSED_STATUSES = setOf("expired", "banned", "disabled")
private val NO_ERROR = setOf("", "false", "0")

/** Some panels send false, 0 or "" for a channel without a guide; as an id, those channels would share one. */
private fun guideId(value: String?): String? = value?.takeUnless { it.isBlank() || it == "0" || it == "false" }

// Short-guide limits, the same as iOS XtreamCodesAPI.
private const val MAX_SHORT_EPG_BYTES = 1_000_000L
private const val MAX_SHORT_EPG_ENTRIES = 100
private const val MAX_TITLE_LENGTH = 200
private const val MAX_DESCRIPTION_LENGTH = 2_000
private const val MAX_PROGRAMME_SECONDS = 48 * 3_600L

/** Unix seconds as a number or text, between 2000 and 2100; milliseconds or junk are rejected (iOS unixSeconds). */
private fun unixSeconds(value: JsonElement?): Double? =
    (value as? JsonPrimitive)?.content?.trim()?.toDoubleOrNull()?.takeIf { it > 946_684_800.0 && it < 4_102_444_800.0 }

/** The first [max] characters as the user sees them, so an emoji or accent is never cut in half (Swift prefix). */
private fun String.takeCharacters(max: Int): String {
    val breaks = java.text.BreakIterator.getCharacterInstance().also { it.setText(this) }
    var end = 0
    repeat(max) { end = breaks.next().takeIf { it != java.text.BreakIterator.DONE } ?: return this }
    return substring(0, end)
}

/** Text with base64 undone and trimmed, as iOS decodeBase64Text. */
private fun JsonElement?.text(decode: (String) -> String): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { decode(it).trim() }

/** A 5xx on a first try: retried. */
private class RetryableServerError : Exception()

class XtreamCodesApi(private val client: OkHttpClient, private val retryDelayMs: Long = 2_000) {

    // Lenient: some panels send ids, ports and names as bare numbers (parity-t68.51).
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * [preSaveCheck]: also fail on an HTTP error for the category or stream list, which a normal
     * refresh treats as an empty list.
     */
    suspend fun getChannels(config: AccountType.XtreamCodes, preSaveCheck: Boolean = false): List<Channel> =
        withContext(Dispatchers.IO) {
            val baseUrl = config.host.trimEnd('/')
            UrlSanitizer.requireHttpUrl(baseUrl)

            // Authenticate first to get allowed output formats
            val authResponse = authenticate(baseUrl, config.username, config.password)
            val status = authResponse.userInfo?.status
            if (authResponse.error.orEmpty() !in NO_ERROR ||
                // As on iOS. Checked first: panels can still send `auth: 1` for these.
                status?.lowercase() in REFUSED_STATUSES ||
                (authResponse.userInfo?.auth?.content != "1" && status != "Active")
            ) {
                throw XtreamAuthException(status)
            }
            val allowedFormats = authResponse.userInfo.allowedOutputFormats
            val preferredExt = when {
                allowedFormats.contains("m3u8") -> "m3u8"
                allowedFormats.contains("ts") -> "ts"
                allowedFormats.isNotEmpty() -> allowedFormats.first()
                else -> "ts"
            }

            val categories = fetchCategories(baseUrl, config.username, config.password, preSaveCheck)
            val streams = fetchLiveStreams(baseUrl, config.username, config.password, preSaveCheck)

            val categoryMap = categories.associate { it.categoryId to it.categoryName }

            streams.map { stream ->
                val group = categoryMap[stream.categoryId] ?: "Uncategorized"
                val ext = if (stream.containerExtension.isNullOrBlank()) preferredExt else stream.containerExtension
                // Encoded: a login can hold `/`, `@` or `#`. Not before beads_adagio-bxtw: favourites were saved by address.
                val streamUrl = "$baseUrl/live/${pathSegment(config.username)}/${pathSegment(config.password)}/${stream.streamId}.$ext"

                Channel(
                    id = stream.streamId.toString(),
                    name = stream.name ?: "Unknown",
                    streamURL = streamUrl,
                    logoURL = stream.streamIcon?.ifBlank { null }?.takeIf { UrlSanitizer.isHttpUrl(it) },
                    group = group,
                    epgChannelID = guideId(stream.epgChannelId),
                    xtreamStreamId = stream.streamId,
                )
            }
        }

    suspend fun getShortEPG(
        streamId: Long,
        config: AccountType.XtreamCodes,
        nowMs: Long,
    ): List<EPGEntry> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = config.host.trimEnd('/')
            UrlSanitizer.requireHttpUrl(baseUrl)
            val url = "$baseUrl/player_api.php?username=${config.username}&password=${config.password}&action=get_short_epg&stream_id=$streamId"
            val request = Request.Builder().url(url).build()
            val epgResponse = client.fetch(request) { response ->
                val body = response.body.source()
                // Over 1 MB is no guide at all: refused by its stated length, else request() reads at most that much.
                if (!response.isSuccessful || response.body.contentLength() > MAX_SHORT_EPG_BYTES ||
                    body.request(MAX_SHORT_EPG_BYTES + 1)
                ) null
                else json.decodeFromStream<JsonElement>(body.inputStream())
            } ?: return@withContext emptyList()

            // As iOS parseShortEPG: an unusable entry is skipped, never the whole reply. Ended programmes,
            // future ones over 48 hours, empty titles and repeats of a start time are dropped (the first
            // one stays), then the rest is sorted by start and capped.
            val now = nowMs / 1000.0
            val listings = ((epgResponse as? JsonObject)?.get("epg_listings") as? JsonArray).orEmpty()
            val starts = HashSet<Double>()
            listings.mapNotNull { item ->
                val listing = item as? JsonObject ?: return@mapNotNull null
                val start = unixSeconds(listing["start_timestamp"]) ?: return@mapNotNull null
                val end = unixSeconds(listing["stop_timestamp"]) ?: return@mapNotNull null
                if (end <= start || end <= now) return@mapNotNull null
                if (end - start > MAX_PROGRAMME_SECONDS && start > now) return@mapNotNull null
                val title = listing["title"].text(::decodeIfBase64)?.takeCharacters(MAX_TITLE_LENGTH)
                if (title.isNullOrEmpty() || !starts.add(start)) return@mapNotNull null
                val description = listing["description"].text(::decodeIfBase64)?.takeCharacters(MAX_DESCRIPTION_LENGTH)

                EPGEntry(
                    channelID = guideId((listing["epg_id"] as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content) ?: "stream:$streamId", // see Channel.epgKey
                    title = title,
                    description = description?.ifEmpty { null },
                    start = (start * 1000).toLong(), // API returns seconds, EPGEntry uses millis
                    end = (end * 1000).toLong(),
                )
            }.sortedBy { it.start }.take(MAX_SHORT_EPG_ENTRIES)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * As iOS XtreamCodesAPI.fetch: a 5xx or a reply that does not decode is tried once more after [retryDelayMs].
     * A 4xx or a network error is not.
     */
    private suspend fun <T> fetchRetrying(url: String, read: (Response) -> T): T {
        val request = Request.Builder().url(url).build()
        try {
            return client.fetch(request) { if (it.code in 500..599) throw RetryableServerError() else read(it) }
        } catch (e: Exception) {
            if (e !is RetryableServerError && e !is SerializationException) throw e // cancellation too
        }
        delay(retryDelayMs)
        return client.fetch(request, read)
    }

    private fun pathSegment(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private suspend fun authenticate(
        baseUrl: String,
        username: String,
        password: String,
    ): AuthResponse {
        val url = "$baseUrl/player_api.php?username=$username&password=$password"
        return fetchRetrying(url) { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            json.decodeFromStream<AuthResponse>(response.body.byteStream())
        }
    }

    private suspend fun fetchCategories(
        baseUrl: String,
        username: String,
        password: String,
        failOnHttpError: Boolean,
    ): List<XtreamCategory> {
        val url = "$baseUrl/player_api.php?username=$username&password=$password&action=get_live_categories"
        return fetchRetrying(url) { response ->
            when {
                response.isSuccessful -> json.decodeFromStream<List<XtreamCategory>>(response.body.byteStream())
                failOnHttpError -> throw HttpStatusException(response.code)
                else -> emptyList()
            }
        }
    }

    private suspend fun fetchLiveStreams(
        baseUrl: String,
        username: String,
        password: String,
        failOnHttpError: Boolean,
    ): List<XtreamStream> {
        val url = "$baseUrl/player_api.php?username=$username&password=$password&action=get_live_streams"
        return fetchRetrying(url) { response ->
            when {
                response.isSuccessful -> json.decodeFromStream<List<XtreamStream>>(response.body.byteStream())
                failOnHttpError -> throw HttpStatusException(response.code)
                else -> emptyList()
            }
        }
    }

    /**
     * Xtream short-EPG titles/descriptions are base64 of UTF-8 text, sometimes line-wrapped.
     * The value is kept as is when it is not padded base64 (spaces, quotes, %, "WWE"), when the bytes are
     * not valid UTF-8 ("Test") or hold control characters, or when a letters-only word decodes to a line
     * break or tab ("City").
     * ponytail: a plain word that decodes to printable text ("Kids", "Rick") is still decoded; telling it
     * apart needs a per-response check of whether the server encodes at all.
     */
    @VisibleForTesting
    internal fun decodeIfBase64(value: String): String {
        val text = value.trim().replace("\r", "").replace("\n", "")
        if (text.isEmpty() || text.length % 4 != 0) return value
        return try {
            val bytes = java.util.Base64.getDecoder().decode(text)
            val result = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            val allowed = if (text.all { it.isLetter() }) "" else "\n\r\t"
            if (result.any { it.isISOControl() && it !in allowed }) value else result
        } catch (_: Exception) {
            value
        }
    }

    @Serializable
    private data class AuthResponse(
        @SerialName("user_info") val userInfo: UserInfo? = null,
        @SerialName("server_info") val serverInfo: ServerInfo? = null,
        @SerialName("error") val error: String? = null,
    )

    @Serializable
    private data class UserInfo(
        @SerialName("username") val username: String? = null,
        @SerialName("status") val status: String? = null,
        // Panels send 1/0 as a number or a string.
        @SerialName("auth") val auth: JsonPrimitive? = null,
        @SerialName("allowed_output_formats") val allowedOutputFormats: List<String> = emptyList(),
    )

    @Serializable
    private data class ServerInfo(
        @SerialName("url") val url: String? = null,
        @SerialName("port") val port: String? = null,
        @SerialName("server_protocol") val serverProtocol: String? = null,
    )

    @Serializable
    private data class XtreamCategory(
        @SerialName("category_id") val categoryId: String,
        @SerialName("category_name") val categoryName: String,
    )

    @Serializable
    private data class XtreamStream(
        @SerialName("stream_id") val streamId: Long,
        @SerialName("name") val name: String? = null,
        @SerialName("stream_icon") val streamIcon: String? = null,
        @SerialName("epg_channel_id") val epgChannelId: String? = null,
        @SerialName("category_id") val categoryId: String? = null,
        @SerialName("container_extension") val containerExtension: String? = null,
    )
}
