package com.adagiostream.android.util

import java.io.ByteArrayOutputStream
import java.net.URLEncoder

object UrlSanitizer {

    /** Names of login parameters, also at the end of a longer name (`apikey`). */
    private val loginParams = listOf(
        "username", "password", "passwd", "pass", "pwd", "user", "token", "key", "auth", "api_key", "sig", "signature", "jsessionid",
    )

    /** Too short or common to look for inside longer names (`host=`, `latest=`). */
    private val shortLoginParams = listOf("mac", "pw", "login", "usr", "user_name", "sid", "session", "hash", "st", "jwt")

    /** The end of a login parameter's name: any of [loginParams], or one of [shortLoginParams] not after a letter or digit. */
    private val loginName =
        """(?:${loginParams.joinToString("|", transform = Regex::escape)}|(?<![A-Za-z0-9])(?:${shortLoginParams.joinToString("|", transform = Regex::escape)}))"""

    private val queryParamPattern = Regex("""($loginName=)[^&\s]+""", RegexOption.IGNORE_CASE)

    private val loginParamName = Regex(""".*$loginName""", RegexOption.IGNORE_CASE)

    /** A login name itself, also after a symbol (`x_sid`, `access_token`); not one that only ends in one (`apikey`, `bypass`). */
    private val exactLoginParamName = Regex("""(?:.*[^A-Za-z0-9])?$loginName""", RegexOption.IGNORE_CASE)

    /** Whether a query parameter [name] holds a login: the same rule as the pattern that hides its value. */
    fun isLoginParam(name: String): Boolean = loginParamName.matches(name)

    /**
     * Whether [value] of query parameter [name] is a secret to hide by value: that of a login name however short, but
     * of a name that only ends in one at least [MIN_KEY] long, as `bypass=true` or `sortkey=name` hold no secret.
     * ponytail: a long value of such a name (`sortkey=title_asc`) is still hidden; a deny-list if one turns up.
     */
    fun isLoginParamValue(name: String, value: String): Boolean =
        isLoginParam(name) && (value.length >= MIN_KEY || exactLoginParamName.matches(name))

    private const val MIN_KEY = 8
    /**
     * Xtream `/<kind>/<user>/<pass>`, with or without the stream id after it.
     * ponytail: any /live/a/b is blanked, so a CDN path like /live/jazz/x.mp3 loses its two segments; accepted.
     */
    private val pathCredentialPattern = Regex(
        """/(live|movie|series|timeshift)/+[^/\s]+/+[^/\s?]+""",
        RegexOption.IGNORE_CASE,
    )

    /** The same with a `?` or a space in the login: only a stream id after it shows where it ends. */
    private val pathCredentialWithIdPattern = Regex(
        """/(live|movie|series|timeshift)/++[^/\r\n]++/++[^/\r\n]++(?=/++\d++(?![A-Za-z0-9]))""",
        RegexOption.IGNORE_CASE,
    )

    /** From a `/` to the query, as a `#` can be part of a password: [hideBarePath] looks for `<user>/<pass>/<id>` in it. */
    private val pathPattern = Regex("""/[^\s?]*""")

    /** A stream id: a number, with anything but a letter or digit after it (`123.ts.m3u8`, `123-hd`; not `100x100bb.jpg`). */
    private val streamIdPattern = Regex("""^\d++(?![A-Za-z0-9])""")

    /** A stream id with the end of its address in the same segment (`1.ts,http:`). Possessive, so a long number stays linear. */
    private val closedStreamIdPattern = Regex("""^\d++[\w.-]*+[^\w.-]""")

    /**
     * scheme://user:pass@host for any scheme. Greedy userinfo backtracks to the last `@` before the
     * path/query, so `@` inside a password is covered. The lookbehind keeps it linear on long letter runs (iOS gnm.3).
     */
    private val userInfoPattern = Regex("""(?<![a-zA-Z0-9+.-])([a-zA-Z][a-zA-Z0-9+.-]*://)[^/?#\s]+@""")

    /**
     * The same with an unencoded `/`, `?` or `#` in the password. Not `host:8080/x@y`: digits up to a `/` or `?`
     * are a port, unless the `@` is followed by a host and then `/`, `?`, `#` or `:` (`alice:123/s3cret@h/x`).
     * Digits up to a `#` are always a password. The password is capped like in [bareUserInfoPattern].
     * ponytail: `h:8080/x@y.example/z` is taken for a login too; `alice:123/s3cret@h` with nothing after the host is not.
     */
    private val looseUserInfoPattern = Regex(
        """(?<=://)[^/?#\s:@]+:(?:(?!\d{1,5}(?:[/?\s]|$))\S{0,256}@|\d{1,5}[/?]\S{0,256}@(?=[\w.-]+[/?#:]))""",
    )

    /**
     * Scheme-less `user:pass@host`. Must start a token (after start, whitespace, `=`, `,`, `;`, `|` or an opening
     * quote/bracket) so `ssh deploy@host:path` and `Object@1a2b` are left alone. The password is capped at
     * 256 chars so a long `(a:(a:...` run stays linear; greedy, so `@` inside the password is covered.
     */
    private val bareUserInfoPattern = Regex("""(?<![^\s=,;|("'<\[])[\w.%~+@-]+:[^\s/?#]{0,256}@(?=[\w\[])""")

    /** Whitespace-delimited token, scanned for `%` in code: a regex like `\S*%\S*` is quadratic on long runs. */
    private val tokenPattern = Regex("""\S+""")

    private val basicAuthHeaderPattern = Regex(
        """(Authorization:\s*Basic\s+)\S+""",
        RegexOption.IGNORE_CASE,
    )
    private val bearerPattern = Regex("""(Bearer\s+)\S+""", RegexOption.IGNORE_CASE)

    /**
     * A login field of a JSON body, also inside an escaped one. The value runs to its closing quote, past up to
     * 20 escaped ones.
     */
    private val jsonFieldPattern = Regex(
        """((?:username|password|passwd|pass|pwd|user|token|auth|api_?key|secret)\\*+"\s*+:\s*+)""" +
            """(?:(\\*+")[^"\r\n]*+(?:(?<=\\)"[^"\r\n]*+){0,20}|[^"\s,{\[\]\}\\]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Matches Subsonic short-form auth params: u=, t=, s=, p= (legacy password), and the one-time code of a
     * single sign-on.
     *
     * Uses `[?&;](u|t|s|p)=` (`;` as in `&amp;`) to match only as a query param start — avoids
     * over-matching arbitrary params like `type=`, `size=`, `url=`, etc.
     *
     * The leading `[?&;]` is captured in group 1 so it can be preserved in
     * the replacement output.
     */
    private val subsonicAuthParamPattern = Regex("""([?&;])(u|t|s|p|code|code_verifier)=([^&\s]*)""", RegexOption.IGNORE_CASE)

    /** JSON's `\/`, escaped any number of times. The lookbehind keeps long backslash runs linear. */
    private val escapedSlashPattern = Regex("""(?<!\\)\\++/""")

    /** JSON's `\u0026` and the like for the characters the patterns here look for, `# % & / : = ? @`, and Gson's `' < >`. */
    private val escapedDelimiterPattern = Regex("""(?<!\\)\\++u00(2[3567f]|3[acdef]|40)""", RegexOption.IGNORE_CASE)

    private val lineBreakPattern = Regex("""[ \t]*+(?:\r\n|\r|\n)[ \t]*+""")

    /**
     * Text without spaces that goes on after a line break. Not into a new log entry, stack frame, cause or address.
     * ponytail: what follows a login on the next line is hidden with it; accepted.
     */
    private val splitTextPattern = Regex(
        """(?<!\S)\S++(?:[ \t]*+(?:\r\n|\r|\n)[ \t]*+(?!$NEW_ENTRY)\S++){1,7}""",
    )

    private const val NEW_ENTRY = """\[|at\s|Caused\s|[a-zA-Z][a-zA-Z0-9+.-]{0,20}://"""

    /** A line that starts like this is never joined to the one above. */
    private val newEntryPattern = Regex(NEW_ENTRY)

    private val sharableStreamSchemes = setOf("http", "https", "rtsp", "rtmp", "mms")

    /**
     * Percent-encoding: decode-then-match. Plain patterns run first; then every token containing `%` is
     * decoded and redacted again, and replaced by its decoded, redacted form only if that removed something.
     * Matching encoded variants would double every pattern and still miss mixed encodings. Tokens without
     * credentials keep their original encoding. Nested encodings are decoded up to [MAX_DECODE_DEPTH] deep.
     * JSON's escaped slashes and delimiters are always written plainly.
     * [cutOff]: the text was cut short (a limited read), so its last line group is hidden like a long run's.
     */
    fun redact(text: String, cutOff: Boolean = false): String = clean(text, cutOff, null)

    /**
     * For the log: as [redact], and the saved secrets hidden by value too, never for what a screen or export shows. Then
     * iOS's log rules on top (parity-k31): an address keeps only scheme, host, port and a known extension, and a long
     * line is cut. Android's rules run first, so the log never shows more than they leave.
     */
    fun redactLog(text: String, cutOff: Boolean = false): String = logRules(clean(text, cutOff, secrets))

    /**
     * A log line cleaner for [values] alone, which leaves what [redactLog] hides as it is: a line with none of them is
     * kept as it is, any other is cleaned whole.
     */
    fun logCleaner(values: Collection<String>): (String) -> String {
        val given = Secrets.of(values) ?: return { it }
        return { line -> if (given.foundIn(line)) logRules(clean(line, false, given)) else line }
    }

    private fun clean(text: String, cutOff: Boolean, secrets: Secrets?): String = hideOnFailure {
        val cut = text.length > MAX_TEXT
        redact(hideLongRuns(if (cut) text.take(MAX_TEXT) else text, cutOff || cut), 0, secrets)
    }

    /**
     * As long as the largest error body read (64 KB), far below the ~200k chars at which one match overflows ICU's
     * backtrack stack. Bounds the cost of a clean too. A log file is cleaned line by line.
     */
    private const val MAX_TEXT = 65_536

    /**
     * Android's regex engine (ICU) throws when its backtrack stack runs out, a JVM regex StackOverflowError: then,
     * or on any other failure, nothing of the text is shown.
     */
    internal fun hideOnFailure(clean: () -> String): String = try {
        clean()
    } catch (e: Throwable) {
        HIDDEN
    }

    private const val HIDDEN = "***"

    /** The saved accounts' secrets; null if none. Set by the account store, read by every log clean. */
    @Volatile
    private var secrets: Secrets? = null

    /**
     * Cleaning by value, for the log: every one of [values] is hidden wherever it stands as a whole word, as written,
     * URL-encoded or JSON-escaped. Replaces the previous set. Shorter than [MIN_SECRET] is left to the patterns:
     * hiding every `ab` would garble the log for a secret that guards nothing.
     */
    fun rememberSecrets(values: Collection<String>) {
        secrets = Secrets.of(values)
    }

    /**
     * [beforePatterns]: the forms with a symbol or space in them, hidden first, as a pattern could hide only part of
     * one. [afterPatterns]: the words (`live`, `token`, `hunter2`), hidden last, so that a key word still gives the
     * patterns their context, and a pattern hides a word whole or not at all.
     */
    private class Secrets(val beforePatterns: Regex?, val afterPatterns: Regex?) {
        fun foundIn(text: String) = beforePatterns?.containsMatchIn(text) == true || afterPatterns?.containsMatchIn(text) == true

        companion object {
            fun of(values: Collection<String>): Secrets? {
                val forms = values.filter { it.length >= MIN_SECRET }.flatMap { s ->
                    val encoded = URLEncoder.encode(s, "UTF-8")
                    listOf(s, encoded, encoded.replace("+", "%20"), s.replace("\\", "\\\\").replace("\"", "\\\""))
                }.distinct().sortedByDescending { it.length }
                if (forms.isEmpty()) return null
                val (words, others) = forms.partition { form -> form.all { it.isLetterOrDigit() || it == '_' } }
                return Secrets(secretAlternation(others), secretAlternation(words))
            }
        }
    }

    /**
     * A whole word where it starts or ends with a letter or digit: not after one, unless that is a JSON escape's
     * (`\nhunter2`), and not before one. [forms] longest first, so a longer secret wins over a shorter one it starts
     * with (alternation takes the first that matches, not the longest).
     * One [WORD_START] for all forms that start with a letter or digit, not one per form: checked at every char, it
     * made 200 forms over 2 MB take 14 s. Each form keeps its own end check, in the same order, and the two groups never
     * match at the same place (one starts with a letter or digit, the other not), so the same text is hidden.
     */
    internal fun secretAlternation(forms: List<String>): Regex? {
        if (forms.isEmpty()) return null
        fun alternatives(group: List<String>) = group.joinToString("|") { form ->
            Regex.escape(form) + if (form.last().isLetterOrDigit()) "(?![A-Za-z0-9])" else ""
        }
        val (words, symbols) = forms.partition { it.first().isLetterOrDigit() }
        return Regex(
            listOfNotNull(
                words.takeIf { it.isNotEmpty() }?.let { "$WORD_START(?:${alternatives(it)})" },
                symbols.takeIf { it.isNotEmpty() }?.let { alternatives(it) },
            ).joinToString("|"),
        )
    }

    private const val WORD_START = """(?:(?<![A-Za-z0-9])|(?<=\\[nrtbf])|(?<=\\u[0-9A-Fa-f]{4}))"""

    private const val MIN_SECRET = 4

    /** Longer than any address worth showing, far below what overflows ICU's stack (~300k chars). */
    private const val MAX_RUN = 8_192

    /**
     * A run without whitespace longer than [MAX_RUN] is hidden before cleaning, so no match can grow past it. With
     * it goes the rest of the text from the start of its line group: a value after a hidden key can follow it on
     * the same line (past a space) or on any later line (`"password"` `:` `"…"`, `Bearer` …), and each hidden line
     * can hold half a login joined to the next one. A line group starts at a line [splitTextPattern] never joins to
     * the line above: after a blank line, or one that starts a log entry, stack frame, cause or address. So the
     * text before it cleans as it would whole. One pass, nothing kept but two indexes.
     * Only ASCII space, tab, VT and FF end a run, so a run is never shorter than the regex engine's `\S+`.
     */
    private fun hideLongRuns(text: String, cutOff: Boolean): String {
        if (text.length <= MAX_RUN && !cutOff) return text
        var groupStart = 0
        var run = 0
        var blank = true
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                i += if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') 2 else 1
                var j = i
                while (j < text.length && (text[j] == ' ' || text[j] == '\t')) j++
                // A short slice, never a regex over the whole text per line: Android's matcher copies all of it each
                // time, quadratic on a shared log. NEW_ENTRY has no anchors or look-arounds and matches at most 24 chars.
                if (blank || newEntryPattern.matchesAt(text.substring(j, minOf(j + 32, text.length)), 0)) groupStart = i
                run = 0
                blank = true
                continue
            }
            if (c == ' ' || c == '\t' || c == '\u000B' || c == '\u000C') run = 0
            else if (++run > MAX_RUN) return text.substring(0, groupStart) + HIDDEN
            if (c != ' ' && c != '\t') blank = false
            i++
        }
        return if (cutOff) text.substring(0, groupStart) + HIDDEN else text
    }

    private const val MAX_DECODE_DEPTH = 3

    private fun redact(text: String, depth: Int, secrets: Secrets?): String {
        val beforePatterns = hide(secrets?.beforePatterns, unescapeJson(text))
        val plain = hide(secrets?.afterPatterns, redactPlain(hideSplitLogins(beforePatterns, depth, secrets)))
        if (depth >= MAX_DECODE_DEPTH || '%' !in plain) return plain
        return tokenPattern.replace(plain) { m ->
            val token = m.value
            val decoded = if ('%' in token) percentDecode(token) else token
            if (decoded == token) return@replace token
            val redacted = redact(decoded, depth + 1, secrets)
            if (redacted == decoded) token else redacted
        }
    }

    private fun hide(secret: Regex?, text: String): String = secret?.replace(text, HIDDEN) ?: text

    private fun unescapeJson(text: String): String {
        if ('\\' !in text) return text
        val plain = escapedDelimiterPattern.replace(text) { it.groupValues[1].toInt(16).toChar().toString() }
        return escapedSlashPattern.replace(plain, "/")
    }

    /** Lines are redacted first, so joining them can only hide more. Joined only if that did. */
    private fun hideSplitLogins(text: String, depth: Int, secrets: Secrets?): String {
        if ('\n' !in text && '\r' !in text) return text
        return splitTextPattern.replace(text) { m ->
            val joined = m.value.split(lineBreakPattern).joinToString("") { redact(it, depth, secrets) }
            val redacted = redact(joined, depth, secrets)
            if (redacted == joined) m.value else redacted
        }
    }

    /**
     * Bare Xtream path `<user>/<pass>/<id>`, with or without a scheme or host before it: the two segments before
     * a stream id that ends the path. Host and stream id are kept.
     * ponytail: any a/b/<number> shape matches, dates (2024/01/15-news) too; accepted over-redaction.
     */
    private fun hideBarePath(path: String, afterScheme: Boolean): String {
        val segments = path.split('/').toMutableList()
        val dirs = ArrayList<Int>()
        var hostNext = afterScheme
        for ((i, segment) in segments.withIndex()) {
            if (segment.isEmpty()) {
                if (i > 0 && segments[i - 1].endsWith(':')) hostNext = true
                continue
            }
            if (hostNext) {
                hostNext = false
                dirs.clear()
                continue
            }
            if (dirs.size >= 2 && endsAddress(segments, i) && !isHiddenTimeshift(segments, dirs)) {
                segments[dirs[dirs.size - 2]] = HIDDEN
                segments[dirs[dirs.size - 1]] = HIDDEN
            }
            dirs += i
        }
        return segments.joinToString("/")
    }

    private fun endsAddress(segments: List<String>, i: Int): Boolean {
        if (!streamIdPattern.containsMatchIn(segments[i])) return false
        if (closedStreamIdPattern.containsMatchIn(segments[i])) return true
        var next = i + 1
        while (next < segments.size && segments[next].isEmpty()) next++
        return next == segments.size || !segments[next][0].let { it.isLetterOrDigit() || it in "-_.~%" } ||
            segments[next].none { it.isLetterOrDigit() }
    }

    /** `/timeshift/<user>/<pass>/<minutes>/<start>/<id>`, done by [pathCredentialPattern]: the rest stays visible. */
    private fun isHiddenTimeshift(segments: List<String>, dirs: List<Int>): Boolean =
        segments[dirs[0]].equals("timeshift", ignoreCase = true) && segments[dirs[1]] == HIDDEN

    /**
     * Lenient: valid `%XX` runs are UTF-8 decoded, anything else (a stray `%`, `%zz`, a cut-off `%2`) stays
     * literal, so one bad escape cannot shield the rest of the token. `+` is kept literal: these are URLs, not
     * form bodies. Never throws. Decoded control chars are escaped so a `%0A` cannot forge a log line.
     */
    private fun percentDecode(s: String, neutralise: (Char) -> String = ::neutralise): String {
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
        result = userInfoPattern.replace(result) { "${it.groupValues[1]}***@" }
        result = looseUserInfoPattern.replace(result, "***@")
        result = bareUserInfoPattern.replace(result, "***@")
        result = jsonFieldPattern.replace(result) { "${it.groupValues[1]}${it.groupValues[2]}***" }
        result = queryParamPattern.replace(result) { "${it.groupValues[1]}***" }
        result = pathCredentialWithIdPattern.replace(result) { "/${it.groupValues[1]}/***/***" }
        result = pathCredentialPattern.replace(result) { "/${it.groupValues[1]}/***/***" }
        val beforePaths = result
        result = pathPattern.replace(result) {
            hideBarePath(it.value, afterScheme = it.value.startsWith("//") && beforePaths.getOrNull(it.range.first - 1) == ':')
        }
        result = basicAuthHeaderPattern.replace(result) { "${it.groupValues[1]}***" }
        result = bearerPattern.replace(result) { "${it.groupValues[1]}***" }
        // Redact Subsonic short-form auth params: u=, t=, s=, p=
        result = subsonicAuthParamPattern.replace(result) {
            "${it.groupValues[1]}${it.groupValues[2]}=***"
        }
        return result
    }

    /** Scheme, an optional login and a host with an optional port, which must end there. */
    private val addressPattern = Regex(
        """^([a-z][a-z0-9+.-]*)://(?:[^/?#\\]*@)?((?:[a-z0-9._-]+|\[[0-9a-f:.]+])(?::\d{1,5})?)?(?=[/?#\\]|$)""",
        RegexOption.IGNORE_CASE,
    )

    /** [addressPattern]'s match, or null if an `@` follows it: then the host may be a user name, with a `/ ? # \` in the password. */
    private fun addressMatch(url: String): MatchResult? =
        addressPattern.find(url)?.takeIf { '@' !in url.substring(it.range.last + 1) }

    /**
     * What the log may say of an address, as iOS's `loggedAddress`: `http://host:8080 (.ts)`. Never its user name, path,
     * query or fragment, as a login can be in any of them. No host either if an `@` follows it, or a space is in it: it
     * may be the user name, with a `/`, `?` or `#` in the password.
     */
    fun address(url: String?): String {
        if (url == null) return "none"
        val parts = logAddressParts.find(url)?.takeIf { url.none(Char::isWhitespace) }
            ?: return if ("://" in url) "http://$HIDDEN" else HIDDEN
        val (scheme, _, host, path) = parts.destructured
        if ('@' in url.substring(parts.groups[4]!!.range.first)) return "$scheme://$HIDDEN"
        val name = path.split('/').lastOrNull { it.isNotEmpty() }.orEmpty()
        return "$scheme://$host" + (knownExtensionPattern.find(name)?.let { " (${it.value.lowercase()})" } ?: "")
    }

    // --- iOS's log rules (DebugLogger.hideLogins, beads_mobilemusic-1l6h), for [redactLog] ---

    /** iOS's `AddressParts`: scheme, login, host and port, path; unclear where a password ends, no match. */
    private val logAddressParts = Regex(
        """^([a-z][a-z0-9+.-]*)://((?>[^/?#\s]*@)?+)((?:\[[0-9a-f:.]+]|[\w.*-]*+)(?::\d{1,5})?+)(?![\w@%]|:.)([^?#]*)""",
        RegexOption.IGNORE_CASE,
    )

    private val knownExtensionPattern = Regex(
        """\.(ts|m3u8?|mp[34]|mpd|aac|m4[abv]|mkv|ogg|opus|flac|wav|pls|xspf|asx|xml|json|php|png|jpe?g|gif|webp|svg)(?![a-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    private const val LOG_NAMES = "username|user_name|password|passwd|pass|pwd|pw|user|usr|login|token|auth|secret|jwt"
    private const val LOG_SHORT_NAMES = "u|t|s|p|st|code|code_verifier|mac|sid|session|hash"

    private fun logPattern(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    private val logParameterPattern =
        logPattern("""((?:(?:$LOG_NAMES|key|sig|signature|jsessionid)|[?&;](?:$LOG_SHORT_NAMES))=)[^&\s]+""")
    private val logJsonFieldPattern = logPattern(
        """((?:$LOG_NAMES|api_?key|mac|sid|session|hash)\\*+"\s*+:\s*+)""" +
            """(?:(\\*+")[^"\r\n]*+(?:(?<=\\)"[^"\r\n]*+){0,20}|[^"\s,{\[\]}\\]+)""",
    )

    /** Xtream's `/<kind>/<user>/<pass>/<id>`, up to the id also past spaces in the password; else the rest of the word. */
    private val logXtreamPathPattern = logPattern("""(/(?:live|movie|series|timeshift)/)(?:[^\r\n]{1,256}?/\d+(?![a-z0-9]))?\S*""")
    private val logAddressPattern = logPattern("""(?<![a-z0-9+.-])[a-z][a-z0-9+.-]*://\S*""")
    private val logBarePathPattern = logPattern("""(?<![^\s/])[^\s/]+/+[^\s/]+/+\d+(?![a-z0-9])\S*""")
    private val logUserInfoPattern = logPattern("""(?<![^\s=,;|("'<\[])[\w.%~+@-]+:\S{0,256}@(?=[\w\[])""")
    private val logHeaderPattern = logPattern("""((?:Authorization\W{1,10}Basic|Bearer)\s+)\S+""")

    /** iOS cuts a longer line: its regex engine gives up on some patterns past it. */
    private const val MAX_LINE = 16_000

    private fun logRules(text: String): String = hideOnFailure { cutLines(text) }

    /**
     * As iOS's `redactCredentials`: a text longer than [MAX_LINE] is cleaned in pieces that end at a line break, or at a
     * space with the rest of that line dropped (`… (cut)`), or the whole line dropped if it has no space.
     */
    private fun cutLines(text: String): String {
        if (text.length <= MAX_LINE) return hideLogins(text)
        fun isLineBreak(c: Char) = c == '\r' || c == '\n'
        val out = StringBuilder()
        var start = 0
        while (start < text.length) {
            val windowEnd = minOf(start + MAX_LINE, text.length)
            var end = windowEnd
            var next = end
            if (end < text.length) {
                val lineBreak = (windowEnd - 1 downTo start).firstOrNull { isLineBreak(text[it]) }
                if (lineBreak != null) {
                    end = lineBreak + 1
                    next = end
                } else {
                    val space = (windowEnd - 1 downTo start).firstOrNull {
                        text[it] == '\t' || Character.getType(text[it]) == Character.SPACE_SEPARATOR.toInt()
                    }
                    end = space ?: start
                    next = (windowEnd until text.length).firstOrNull { isLineBreak(text[it]) } ?: text.length
                }
            }
            out.append(hideLogins(text.substring(start, end)))
            if (next != end) out.append(" … (cut)")
            start = next
        }
        return out.toString()
    }

    /** iOS's `hideLogins`: a token with a `%` is decoded and looked at again, and replaced only if that hid something. */
    private fun hideLogins(text: String, depth: Int = 0): String {
        var result = unescapeJson(text)
        // First the fields, whose values can hold spaces: the patterns after it take the rest of a word.
        result = logJsonFieldPattern.replace(result) { "${it.groupValues[1]}${it.groupValues[2]}$HIDDEN" }
        result = logXtreamPathPattern.replace(result) { "${it.groupValues[1]}$HIDDEN" }
        result = logAddressPattern.replace(result) { address(it.value) }
        result = logUserInfoPattern.replace(result, "$HIDDEN@")
        result = logBarePathPattern.replace(result, HIDDEN)
        result = logParameterPattern.replace(result) { "${it.groupValues[1]}$HIDDEN" }
        result = logHeaderPattern.replace(result) { "${it.groupValues[1]}$HIDDEN" }
        if (depth >= MAX_DECODE_DEPTH || '%' !in result) return result
        return tokenPattern.replace(result) { token ->
            if ('%' !in token.value) return@replace token.value
            val decoded = logPercentDecode(token.value)
            val hidden = hideLogins(decoded, depth + 1)
            if (hidden == decoded) token.value else hidden
        }
    }

    /** iOS's percent-decoding: spaces and control characters written as `\u0020`. */
    private fun logPercentDecode(text: String): String =
        percentDecode(text) { c -> if (c.isISOControl() || c.isWhitespace()) "\\u%04x".format(c.code) else c.toString() }

    /**
     * What a screen may show of an address: its host alone (`tv.example.com`), as [addressPattern] reads it, without scheme
     * or port. Null if it has no host, or if an `@` after the host makes it unclear where a password ends.
     */
    fun host(url: String?): String? {
        if (url == null) return null
        val match = addressMatch(url) ?: return null
        val hostAndPort = match.groupValues[2]
        val host = if (hostAndPort.startsWith('[')) hostAndPort.substringBefore(']') + "]" else hostAndPort.substringBefore(':')
        return host.ifEmpty { null }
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

    /**
     * The stream URL in free text shared in from another app, with any words around it (a title, a note), or null
     * when there is no URL, more than one, or one longer than [MAX_SHARED_URL_LENGTH], as nothing says which was meant
     * (b9s8).
     * ponytail: split on blanks, so a URL with a space in it, or one with a full stop typed after it, is not found
     * as the sender meant; parse like Patterns.WEB_URL if shares like that turn up.
     */
    /** The longest URL taken from a share: 8 KB, about what servers accept, and small enough to keep in saved state. */
    const val MAX_SHARED_URL_LENGTH = 8192

    fun sharedStreamUrl(text: String): String? = sharedStreamUrls(text).singleOrNull()?.takeIf(::hasDigitPort)

    /** Each stream URL in a share, once: more than one and the share can't say which was meant (4uvu). */
    fun sharedStreamUrls(text: String): List<String> =
        sharedWords(text).filter { it.length <= MAX_SHARED_URL_LENGTH && isSharableStreamUrl(it) }.distinct()

    /** A share's text split on blanks, as [sharedStreamUrl] reads it. */
    fun sharedWords(text: String): List<String> = text.split(Regex("(?U)\\s+")).filter { it.isNotEmpty() }

    /**
     * Whether [url]'s port, if any, is digits, as a URL parser reads it: the authority ends at the first `/ ? #` and
     * the host starts after its last `@`. So a raw `/ ? #` in a password (`bob:pa/ss@h`) makes no address, and iOS,
     * whose URL won't parse it, refuses the share (4ug1).
     */
    private fun hasDigitPort(url: String): Boolean {
        val host = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val port = if (host.startsWith('[')) host.substringAfter(']', "?").removePrefix(":") else host.substringAfter(':', "")
        return port.all { it in '0'..'9' }
    }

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
