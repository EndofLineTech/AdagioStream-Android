package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * iOS's LoginRedactionTests (beads_mobilemusic-1l6h), so both apps' logs are held to the same examples
 * (beads_adagio-524f, parity-k31). Where Android hides more than iOS, the case says so. All logins are made up.
 * Not ported: iOS's Error.redactedForLog and its log-call scan, which Android covers in UrlSanitizerTest's own scans.
 */
class LoginRedactionTest {
    private val secrets = listOf("alice", "ALICE", "s3cret", "S3CRET", "cret", "hunter2", "eyJ", "YWxp")

    @Before
    fun forgetSecrets() = UrlSanitizer.rememberSecrets(emptyList())

    private fun assertHidden(vararg texts: String) {
        for (text in texts) {
            val result = UrlSanitizer.redactLog(text)
            for (secret in secrets) if (secret in result) fail("leaked $secret in: ${result.take(300)}, from: ${text.take(300)}")
        }
    }

    private fun assertBecomes(vararg cases: Pair<String, String>) {
        for ((input, expected) in cases) assertEquals(input, expected, UrlSanitizer.redactLog(input))
    }

    private fun assertUnchanged(vararg texts: String) = assertBecomes(*texts.map { it to it }.toTypedArray())

    // --- Logged addresses ---

    @Test
    fun `a logged address is scheme, host, port and a known extension`() {
        for ((address, expected) in listOf(
            "http://tv.example:8080/live/alice/s3cret/1.ts" to "http://tv.example:8080 (.ts)",
            "https://h/list.M3U8?token=s3cret#x" to "https://h (.m3u8)",
            "https://h/a/alice.s3cret" to "https://h",
            "https://h/?file=alice.ts" to "https://h",
            "https://h" to "https://h",
            "http://[::1]:8080/x.mp3" to "http://[::1]:8080 (.mp3)",
            "http://alice:hunter2@h:80/x.aac" to "http://h:80 (.aac)",
            "http://alice@h/x" to "http://h",
            "http://h:8080/alice/s3#cret/123.ts" to "http://h:8080",
            "file:///var/mobile/alice.mp3" to "file:// (.mp3)",
            "adagiostream://oauth?code=s3cret" to "adagiostream://oauth",
            // Where a password ends is unclear, so nothing is kept.
            "http://alice:8080/s3cret@h/x" to "http://***",
            "http://alice:s3cret" to "http://***",
            "mailto:alice" to "***",
            "/live/alice/s3cret" to "***",
        )) {
            assertEquals(address, expected, UrlSanitizer.address(address))
            assertEquals(expected, UrlSanitizer.redactLog(expected))
        }
    }

    @Test
    fun `a logged address with a space in it keeps no host (Android stricter than iOS)`() {
        // iOS keeps `http://alice` here; Android has always hidden it.
        assertEquals("http://***", UrlSanitizer.address("http://alice s3cret/x"))
    }

    // --- The cleaner behind it ---

    @Test
    fun `addresses in a text`() {
        assertBecomes(
            "open http://h:8080/alice/s3cret/7.m3u8 failed" to "open http://h:8080 (.m3u8) failed",
            """it\u0027s \u003cb\u003e""" to "it's <b>",
        )
        assertHidden(
            "http://h/live/alice/s3cret", "http://h//live//alice//s3cret//1.ts", "RTSP://h/ALICE/S3CRET/123.TS",
            "[http://h/alice/s3cret/1,http://h/alice/s3cret/2]", "(http://h/alice/s3cret/123/)", "http://h/a?alice/s3cret",
            "rtsp://alice:p@s3cret@h/s", "http://alice:pw/s3cret@h/x", "http://alice:pw?s3cret@h/x", "http://alice:12#s3cret@h/x",
            "http://h:8080/alice/s3#cret/123.ts", "http://h/live/alice/s3?cret/123.ts", "http://h/live/alice/s3 cret/123.ts",
            "http://h/movie/al ice/s3 cret/123.mkv?x=1", "/timeshift/alice/s3 cret/120/2024-01-01:10-00/77.ts",
            // Broken escapes and JSON.
            """http:\u002f\u002Fh\u002flive\u002falice\u002fs3cret""", """http:\\\/\\\/h\\\/alice\\\/s3cret""",
            """http://alice\u003as3cret\u0040h/x""",
            // Gson's ' < > (parity-13i, as Android i950).
            """\u0027alice:s3cret@h\u0027""", """\u003calice:s3cret@h\u003e""", """\u003CALICE:S3CRET@h\u003E""",
            """\\u0027alice:s3cret@h\\u0027""",
            "http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts", "http%253A%252F%252Fh%252Flive%252Falice%252Fs3cret%252F1.ts",
            "http%3A%2F%2Fh%2Falice%2Fs3%20cret%2F123", "http%3A%2F%2Fh%2Falice%2Fs3%0Acret%2F123",
            "bad %zz http%3A%2F%2Fh%2Flive%2Falice%2F%FFs3cret%2F1.ts%", "https%3A%2F%2Falice%3Ahunter2%40h%2Fx",
            "http%3A%5C%2F%5C%2Fh%5C%2Flive%5C%2Falice%5C%2Fs3cret",
            // A combining accent after a "/".
            "http://h/\u0301alice/\u0301s3cret/1.ts", "http://h%2F%CC%81alice/s3cret",
        )
    }

    @Test
    fun `addresses without a scheme`() {
        assertHidden(
            "h:8080/alice/s3cret/123.ts", "GET /alice/s3cret/123.ts HTTP/1.1", "/alice/s3cret/123-hd", "h/alice/s3#cret/123",
            "h/alice//s3cret/123/", "GET /live/alice/s3cret/1.ts HTTP/1.1", "/LIVE/alice/s3cret", "/series/alice/s3 cret/9.mkv",
            "%2Falice%2Fs3cret%2F123", "alice:s3cret@h/stream", "url=alice:p@s3cret@h/x", "(alice:s3cret@h)",
            "alice@corp.example:s3cret@h/x", "a|alice:pw/s3cret@h/x",
        )
    }

    @Test
    fun `parameters, fields and headers`() {
        assertBecomes(
            "x?username=alice&action=get" to "x?username=***&action=get",
            "/rest/ping.view?u=alice&t=abc&s=def&p=enc:7365&id=42" to "/rest/ping.view?u=***&t=***&s=***&p=***&id=42",
            """{"username":"alice","password":"s3cret","port":"80"}""" to """{"username":"***","password":"***","port":"80"}""",
            """{"password":12345}""" to """{"password":***}""",
            """{"user":{"id":1}}""" to """{"user":{"id":1}}""",
            "Authorization: Bearer eyJabc.def-ghi" to "Authorization: Bearer ***",
        )
        for (name in listOf(
            "username", "PASSWORD", "passwd", "pass", "pwd", "user", "token", "access_token", "key", "api_key", "apikey",
            "auth", "sig", "signature", "jsessionid", "X-Plex-Token", "u", "T", "s", "p", "code", "code_verifier",
            "mac", "pw", "login", "usr", "user_name", "sid", "session", "hash", "st", "jwt",
        )) {
            assertHidden("x?$name=s3cret", "x?a=1&$name=s3cret&b=2", "x?a=1&amp;$name=s3cret", "x%3F$name%3Ds3cret",
                """x?a=1\u0026$name\u003ds3cret""")
        }
        assertHidden(
            """["Authorization": "Basic YWxpY2U6czNjcmV0"]""", "Authorization: Basic YWxpY2U6czNjcmV0", "header bearer eyJabc sent",
            """{"user":{"accessToken": "s3cret"},"refreshToken" : "s3cret"}""", """{\"password\":\"s3cret\"}""",
            """{"password":"x\"s3cret"}""", """{"Password":"a b s3cret""", """{"mac":"s3cret","jwt":"s3cret"}""",
        )
    }

    @Test
    fun `ordinary text stays readable`() {
        assertUnchanged(
            "Wrong username or password", "Invalid session: sign in again", "Error in callback", "No session",
            "buffer 50% full", "bad %zz escape", "mail bob@example.com", "ssh deploy@example.com:org/repo.git",
            "at 12:34:56.789 ok", "one\ntwo\n\nthree\n", "one\r\ntwo\r\n", "{\n  \"host\": \"h\",\n  \"path\": \"/a/b\"\n}",
            "reached end of queue (12/12)", "",
        )
        // Android stricter: lines joined over a break look like `<user>/<pass>/<id>` (`.../nginx/1.24.0</...`); iOS keeps
        // this page as it is.
        assertBecomes(
            "<html>\r\n<head><title>502 Bad Gateway</title></head>\r\n<body>\r\n<center><h1>502 Bad Gateway</h1></center>\r\n" +
                "<hr><center>nginx/1.24.0</center>\r\n</body>\r\n</html>\r\n" to
                "<html>\r\n<head><title>502 Bad Gateway</title></head>\r\n<body>\r\n<center><h1>502 Bad Gateway</***\r\n",
        )
        // Android stricter: a short login name after a space or symbol is hidden too (iOS keeps this line as it is).
        assertBecomes(
            "session=playback/default, outputs=[Speaker], state=playing" to "session=*** outputs=[Speaker], state=playing",
        )
    }

    // --- Long texts ---

    @Test
    fun `long texts are fast and still hidden`() {
        fun times(text: String, length: Int = 500_000) = text.repeat(length / text.length)
        val inputs = listOf(
            times("a"), times("a "), times("\\"), times("\\/"), times("/1"), "/a/b/1" + times("/"), "/live/a" + times("/"),
            "/a/b/" + times("1"), times("http://h/a/b/1,"), times("a\n"), times("\n"), times("\r\n"), times(" "), times("/live/"),
            times("/live/ "), times("\"password\":\""), "\"password" + times("\\"), "\"password\":\"" + times("s3cret"),
            "\"password\":\"" + times("s3cret "), "\"password\":\"" + times("\\\""), times("http://a:b"), times("://a:b/"),
            times("=a:"), times("a@"), times("a:"), "http://alice:" + times("s3cret") + "@h/x", "/live/alice/" + times("s3cret") + "/1.ts",
            "/alice/" + times("s3cret") + "/1.ts", "x?token=" + times("s3cret"), times("?u="), times("bearer "), times("%2F\n"),
            times("%41"), "%" + times("25"), times("%0"), times("/\u0301"), times("é/"),
        )
        for (input in inputs) {
            val start = System.nanoTime()
            // As long as a line may get before it's cut. Without its login, which may have lost its stream id.
            val uncut = input.replace("s3cret", "secr3t").replace("alice", "a").take(15_900)
            assertHidden(input, "$input /live/alice/s3cret/1.ts?token=hunter2", "$input/alice/s3cret/123",
                "$uncut /live/alice/s3cret/1.ts?token=hunter2", "$uncut/alice/s3cret/123")
            val seconds = (System.nanoTime() - start) / 1e9
            assertTrue("${input.take(20)}: ${seconds}s", seconds < 10)
        }
    }

    @Test
    fun `a long line is cut at a space and the next line stays`() {
        val long = "word ".repeat(10_000)
        val result = UrlSanitizer.redactLog("$long\nnext line")
        assertTrue(result.startsWith("word word "))
        assertTrue(result.endsWith("\nnext line"))
        assertTrue(result.contains(" … (cut)"))
        assertTrue(result.length < long.length)
    }

    @Test
    fun `a cleaner that fails hides the text`() {
        assertEquals("***", UrlSanitizer.hideOnFailure { throw StackOverflowError() })
    }

    // --- Android's rules the log keeps on top (Android stricter than iOS) ---

    @Test
    fun `a login split over a line break is still hidden`() {
        // iOS cleans each line alone and would show "cret".
        assertHidden("http://h/live/alice/s3\ncret/1.ts", "http://h/x?token=s3\ncret&b=1")
    }
}
