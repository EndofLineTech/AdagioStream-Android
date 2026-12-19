package com.adagiostream.android.util

import java.io.ByteArrayOutputStream

object UrlSanitizer {

    private val queryParamPattern = Regex(
        """((?:username|password|passwd|pass|pwd|user|token|key|auth|api_key|sig|signature|jsessionid)=)[^&\s]+""",
        RegexOption.IGNORE_CASE,
    )
    /**
     * Xtream `/<kind>/<user>/<pass>`, with or without the stream id after it.
     * ponytail: any /live/a/b is blanked, so a CDN path like /live/jazz/x.mp3 loses its two segments; accepted.
     */
    private val pathCredentialPattern = Regex(
        """/(live|movie|series|timeshift)/+[^/\s]+/+[^/\s?#]+""",
        RegexOption.IGNORE_CASE,
    )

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

    /**
     * Scheme-less `user:pass@host`. Must start a token (after start, whitespace, `=`, `,`, `;` or an opening
     * quote/bracket) so `ssh deploy@host:path` and `Object@1a2b` are left alone. The password is capped at
     * 256 chars so a long `(a:(a:...` run stays linear; greedy, so `@` inside the password is covered.
     */
    private val bareUserInfoPattern = Regex("""(?<![^\s=,;("'<\[])[\w.%~+-]+:[^\s/?#]{0,256}@(?=[\w\[])""")

    /** Whitespace-delimited token, scanned for `%` in code: a regex like `\S*%\S*` is quadratic on long runs. */
    private val tokenPattern = Regex("""\S+""")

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
    private val subsonicAuthParamPattern = Regex("""([?&])(u|t|s|p)=([^&\s]*)""", RegexOption.IGNORE_CASE)

    private val sharableStreamSchemes = setOf("http", "https", "rtsp", "rtmp", "mms")

    /**
     * Percent-encoding: decode-then-match. Plain patterns run first; then every token containing `%` is
     * decoded and redacted again, and replaced by its decoded, redacted form only if that removed something.
     * Matching encoded variants would double every pattern and still miss mixed encodings. Tokens without
     * credentials keep their original encoding. Nested encodings are decoded up to [MAX_DECODE_DEPTH] deep.
     */
    fun redact(text: String): String = redact(text, 0)

    private const val MAX_DECODE_DEPTH = 3

    private fun redact(text: String, depth: Int): String {
        val plain = redactPlain(text)
        if (depth >= MAX_DECODE_DEPTH || '%' !in plain) return plain
        return tokenPattern.replace(plain) { m ->
            val token = m.value
            val decoded = if ('%' in token) percentDecode(token) else token
            if (decoded == token) return@replace token
            val redacted = redact(decoded, depth + 1)
            if (redacted == decoded) token else redacted
        }
    }

    /**
     * Lenient: valid `%XX` runs are UTF-8 decoded, anything else (a stray `%`, `%zz`, a cut-off `%2`) stays
     * literal, so one bad escape cannot shield the rest of the token. `+` is kept literal: these are URLs, not
     * form bodies. Never throws. Decoded control chars are escaped so a `%0A` cannot forge a log line.
     */
    private fun percentDecode(s: String): String {
        val out = StringBuilder(s.length)
        val bytes = ByteArrayOutputStream()
        fun flush() {
            if (bytes.size() == 0) return
            for (c in String(bytes.toByteArray(), Charsets.UTF_8)) out.append(neutralise(c))
            bytes.reset()
        }
        var i = 0
        while (i < s.length) {
            val hi = if (s[i] == '%' && i + 2 < s.length) HEX.indexOf(s[i + 1].lowercaseChar()) else -1
            val lo = if (hi >= 0) HEX.indexOf(s[i + 2].lowercaseChar()) else -1
            if (lo >= 0) {
                bytes.write(hi * 16 + lo)
                i += 3
            } else {
                flush()
                out.append(s[i])
                i++
            }
        }
        flush()
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"

    /**
     * Escapes are built only from `\`, `u` and hex digits: no pattern delimiter (`/ ? # @ : & =`, whitespace),
     * so a neutralised byte cannot cut a credential match short. Invalid UTF-8 decodes to U+FFFD, which is
     * printable and kept as is.
     */
    private fun neutralise(c: Char): String = when {
        c == '\n' -> "\\n"
        c == '\r' -> "\\r"
        c == '\t' -> "\\t"
        c.isISOControl() -> "\\u%04x".format(c.code)
        else -> c.toString()
    }

    private fun redactPlain(text: String): String {
        var result = text
        result = userInfoPattern.replace(result) { "${it.groupValues[1]}****@" }
        result = bareUserInfoPattern.replace(result, "****@")
        result = queryParamPattern.replace(result) { "${it.groupValues[1]}****" }
        result = pathCredentialPattern.replace(result) { "/${it.groupValues[1]}/****/****" }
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

    /** Free text shared in from another app: one URL and nothing else (no title or note after it). */
    fun isSharedStreamUrlText(text: String): Boolean =
        text.trim().let { t -> t.none { it.isWhitespace() } && isSharableStreamUrl(t) }

    /**
     * `scheme://` at the very start plus a non-empty authority, no control characters anywhere. Not
     * java.net.URI: it rejects a space, `|`, `^` or a bare `%` that OkHttp and the player accept (2jx).
     * Anchored and ASCII-only, so leading whitespace, a scheme behind junk (`x|file://`) or a lookalike
     * scheme matches nothing; the allowlists above stay the only gate.
     */
    private val schemePattern = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://[^/?#]""")

    private fun schemeOf(url: String): String? {
        if (url.any { it.isISOControl() }) return null
        return schemePattern.find(url)?.groupValues?.get(1)?.lowercase()
    }
}
