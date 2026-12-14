package com.adagiostream.android.util

import java.net.URI

object UrlSanitizer {

    private val queryParamPattern = Regex(
        """((?:username|password|passwd|pass|pwd|user|token|key|auth|api_key)=)[^&\s]+""",
        RegexOption.IGNORE_CASE,
    )
    private val pathCredentialPattern = Regex("""/(?:live|movie|series)/[^/]+/[^/]+/""")

    /**
     * Bare Xtream path: http://host:port/<user>/<pass>/<id>[.ext]. Host and stream id are kept.
     * The id must end the path: any char but a word char, `/` or `-` (date slugs like 15-news), and not `.ext`.
     * ponytail: any host/a/b/<number> shape matches; accepted over-redaction, same as iOS gnm.3.
     */
    private val barePathCredentialPattern = Regex(
        """(https?://[^/\s]+/)[^/\s?]+/[^/\s?]+/(\d+(?:\.\w+)?)(?![\w/-]|\.\w)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * scheme://user:pass@host for any scheme. Greedy userinfo backtracks to the last `@` before the
     * path/query, so `@` inside a password is covered. The lookbehind keeps it linear on long letter runs (iOS gnm.3).
     */
    private val userInfoPattern = Regex("""(?<![a-zA-Z0-9+.-])([a-zA-Z][a-zA-Z0-9+.-]*://)[^/?#\s]+@""")

    private val basicAuthHeaderPattern = Regex(
        """(Authorization:\s*Basic\s+)\S+""",
        RegexOption.IGNORE_CASE,
    )
    private val bearerPattern = Regex("""(Bearer\s+)\S+""", RegexOption.IGNORE_CASE)

    /**
     * Matches Subsonic short-form auth params: u=, t=, s=, p= (legacy password)
     *
     * Uses `[?&](u|t|s|p)=` to match only as a query param start — avoids
     * over-matching arbitrary params like `type=`, `size=`, `url=`, etc.
     *
     * The leading `[?&]` is captured in group 1 so it can be preserved in
     * the replacement output.
     */
    private val subsonicAuthParamPattern = Regex("""([?&])(u|t|s|p)=([^&\s]*)""")

    private val sharableStreamSchemes = setOf("http", "https", "rtsp", "rtmp", "mms")

    fun redact(text: String): String {
        var result = text
        result = userInfoPattern.replace(result) { "${it.groupValues[1]}****@" }
        result = queryParamPattern.replace(result) { "${it.groupValues[1]}****" }
        result = pathCredentialPattern.replace(result) {
            val type = it.value.substringAfter("/").substringBefore("/")
            "/$type/****/****/"
        }
        result = barePathCredentialPattern.replace(result) {
            "${it.groupValues[1]}****/****/${it.groupValues[2]}"
        }
        result = basicAuthHeaderPattern.replace(result) { "${it.groupValues[1]}****" }
        result = bearerPattern.replace(result) { "${it.groupValues[1]}****" }
        // Redact Subsonic short-form auth params: u=, t=, s=, p=
        result = subsonicAuthParamPattern.replace(result) {
            "${it.groupValues[1]}${it.groupValues[2]}=****"
        }
        return result
    }

    fun requireHttpUrl(url: String) {
        if (!isHttpUrl(url)) {
            throw IllegalArgumentException("Invalid URL scheme: only http and https are allowed")
        }
    }

    /** Returns true if the URL uses http or https scheme. Safe for logo/artwork URLs that should be silently dropped if invalid. */
    fun isHttpUrl(url: String): Boolean = schemeOf(url).let { it == "http" || it == "https" }

    /** Scheme allowlist for stream URLs shared in from other apps. Logo/artwork code keeps [isHttpUrl]. */
    fun isSharableStreamUrl(url: String): Boolean = schemeOf(url) in sharableStreamSchemes

    private fun schemeOf(url: String): String? =
        try { URI(url).scheme?.lowercase() } catch (_: Exception) { null }
}
