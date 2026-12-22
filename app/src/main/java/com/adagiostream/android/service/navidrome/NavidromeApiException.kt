package com.adagiostream.android.service.navidrome

import com.adagiostream.android.service.account.channelLoadErrorMessage

/**
 * Typed errors from [NavidromeApi], mirroring the iOS `APIError` enum.
 *
 * Each case maps to a distinct failure mode in the Subsonic REST protocol so
 * the UI layer can show precise error copy without matching on raw codes. Messages are shown as they are,
 * so none holds an address.
 */
sealed class NavidromeApiException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {

    /** The constructed request URL was invalid. */
    class InvalidUrl(val url: String) :
        NavidromeApiException("Invalid server URL")

    /** Cannot reach the server (DNS failure / connection refused / no network). */
    class Unreachable(cause: Throwable) :
        NavidromeApiException(channelLoadErrorMessage(cause), cause)

    /** The request exceeded the timeout threshold. */
    object TimedOut :
        NavidromeApiException("The request timed out. Check your server address and network.")

    /** HTTP response was non-2xx. */
    class ServerError(val statusCode: Int) :
        NavidromeApiException("Server error (HTTP $statusCode).")

    /**
     * HTTP 200 but the body is not a Subsonic envelope (HTML error page,
     * wrong server, etc.).
     */
    object NotSubsonicServer :
        NavidromeApiException("The server did not return a Subsonic response. Verify the server URL.")

    /**
     * The server returned `status == "failed"` with a Subsonic error code
     * and message.
     */
    class SubsonicError(val code: Int, override val message: String) :
        NavidromeApiException("Subsonic error $code: $message")

    /**
     * Subsonic error codes 40 or 41 — wrong credentials.
     *
     * Surfaced as a distinct case so the UI can show "wrong credentials" copy
     * without matching on raw numeric codes.
     */
    object AuthFailed :
        NavidromeApiException("Authentication failed. Check your username and password.")

    /** Successfully received a Subsonic envelope but the inner payload did not decode. */
    class DecodingError(cause: Throwable) :
        NavidromeApiException("Data error: The server sent an unexpected response.", cause)
}

// -------------------------------------------------------------------------
// User-facing message, shared by every screen and loadErrorMessage (PR #123 review)
// -------------------------------------------------------------------------

/**
 * Maps a [NavidromeApiException] to a short user-facing message suitable for
 * display in error states. A Subsonic error shows the server's own text only when
 * [serverText] lets it through (no address, login or password of [api]'s account);
 * otherwise just its code.
 */
internal fun NavidromeApiException.userMessage(api: NavidromeApi?): String =
    when (this) {
        is NavidromeApiException.AuthFailed ->
            "Authentication failed. Check your username and password in Settings → Accounts."
        is NavidromeApiException.Unreachable ->
            "Cannot reach the server. Check your network and server address."
        is NavidromeApiException.TimedOut ->
            "The request timed out. Check your network connection."
        is NavidromeApiException.ServerError ->
            "Server error (HTTP $statusCode). Try again later."
        is NavidromeApiException.NotSubsonicServer ->
            "The server didn't respond as expected. Verify the server URL in Settings."
        is NavidromeApiException.SubsonicError ->
            serverText(api)?.let { "Subsonic error $code: $it" } ?: "Subsonic error $code."
        is NavidromeApiException.InvalidUrl ->
            "Invalid server URL. Check the address in Settings → Accounts."
        is NavidromeApiException.DecodingError ->
            "Unexpected server response. The server may need updating."
    }

/**
 * Anything that looks like a query, address or host, a URL-encoded character, a user
 * named by the server ("User bob is not authorized", but not Navidrome's standard
 * "User not authorized for the given operation"; `+` counts as a space, as in form-encoded
 * text), or something already hidden.
 * ponytail: a plain word host such as `localhost` passes; good enough while every login and dotted name is caught.
 */
private val addressOrLogin = Regex(
    """@|://|=|%[0-9A-Fa-f]{2}|(?i:\buser(?:name)?[\s+:'"]+(?!(?:is[\s+]+)?not\b)\w)|\*\*\*\*|\(hidden\)|[\w-]\.[A-Za-z]{2,}|\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f]*:[0-9A-Fa-f]*:|\w:\d{2,5}\b""",
)

/**
 * The server's error text when it is safe and short enough to show; null otherwise
 * (beads_adagio-mod1, -qvab). Checked against [api], the account that got the error,
 * so after an account switch it is still that account's login and password.
 */
internal fun NavidromeApiException.SubsonicError.serverText(api: NavidromeApi?): String? =
    message.trim().takeIf {
        it.isNotEmpty() && it.length <= 200 && !addressOrLogin.containsMatchIn(it) && api?.holdsCredentials(it) != true
    }
