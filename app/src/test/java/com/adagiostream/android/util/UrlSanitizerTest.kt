package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlSanitizerTest {

    // --- redact() tests (pure string operations) ---

    @Test
    fun `redact replaces username query param`() {
        val input = "http://example.com?username=admin&action=get"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?username=****&action=get", result)
    }

    @Test
    fun `redact replaces password query param`() {
        val input = "http://example.com?password=secret123"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?password=****", result)
    }

    @Test
    fun `redact replaces token query param`() {
        val input = "http://example.com?token=abc123"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?token=****", result)
    }

    @Test
    fun `redact replaces key query param`() {
        val input = "http://example.com?key=myapikey"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?key=****", result)
    }

    @Test
    fun `redact replaces multiple sensitive params`() {
        val input = "http://example.com?username=admin&password=secret"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?username=****&password=****", result)
    }

    @Test
    fun `redact replaces path credentials`() {
        val input = "http://example.com/live/user1/pass1/12345.ts"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com/live/****/****/12345.ts", result)
    }

    @Test
    fun `redact is case insensitive for query params`() {
        val input = "http://example.com?USERNAME=admin&Password=secret"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?USERNAME=****&Password=****", result)
    }

    @Test
    fun `redact leaves safe URLs unchanged`() {
        val input = "http://example.com/stream.m3u"
        val result = UrlSanitizer.redact(input)
        assertEquals(input, result)
    }

    @Test
    fun `redact handles pass query param`() {
        val input = "http://example.com?user=admin&pass=secret"
        val result = UrlSanitizer.redact(input)
        assertEquals("http://example.com?user=****&pass=****", result)
    }

    @Test
    fun `redact leaves non-sensitive query params intact`() {
        val input = "http://example.com?action=get_live_streams&type=m3u"
        val result = UrlSanitizer.redact(input)
        assertEquals(input, result)
    }

    // --- Subsonic auth params (baw.1.9) ---

    @Test
    fun `redact redacts Subsonic u param but preserves other single-char params`() {
        // u= should be redacted; id= should NOT (it doesn't match the [?&](u|t|s)= pattern)
        val input = "http://navidrome.example.com/rest/ping.view?u=alice&t=abc123&s=def456&id=42"
        val result = UrlSanitizer.redact(input)
        assertEquals(
            "http://navidrome.example.com/rest/ping.view?u=****&t=****&s=****&id=42",
            result,
        )
    }

    @Test
    fun `redact redacts Subsonic u t s params appearing after amp`() {
        val input = "http://example.com/rest/stream.view?c=AdagioStream&u=bob&t=tokenXYZ&s=saltABC&f=json"
        val result = UrlSanitizer.redact(input)
        assertEquals(
            "http://example.com/rest/stream.view?c=AdagioStream&u=****&t=****&s=****&f=json",
            result,
        )
    }

    @Test
    fun `redact does not over-match params that start with u t or s but are longer`() {
        // "type=", "size=", "url=" should NOT be redacted — only exact [?&](u|t|s)= matches
        val input = "http://example.com?type=newest&size=10&url=foo"
        val result = UrlSanitizer.redact(input)
        assertEquals(input, result)
    }

    @Test
    fun `redact handles Subsonic URL starting with question-mark u param`() {
        val input = "http://example.com/rest/ping.view?u=alice&v=1.16.1"
        val result = UrlSanitizer.redact(input)
        assertEquals(
            "http://example.com/rest/ping.view?u=****&v=1.16.1",
            result,
        )
    }

    // --- requireHttpUrl() tests ---

    @Test
    fun `requireHttpUrl accepts http`() {
        UrlSanitizer.requireHttpUrl("http://example.com")
    }

    @Test
    fun `requireHttpUrl accepts https`() {
        UrlSanitizer.requireHttpUrl("https://example.com")
    }

    @Test
    fun `requireHttpUrl rejects ftp`() {
        assertThrows(IllegalArgumentException::class.java) {
            UrlSanitizer.requireHttpUrl("ftp://example.com")
        }
    }

    @Test
    fun `requireHttpUrl rejects empty string`() {
        assertThrows(IllegalArgumentException::class.java) {
            UrlSanitizer.requireHttpUrl("")
        }
    }

    // --- isHttpUrl() tests ---

    @Test
    fun `isHttpUrl returns true for http`() {
        assertTrue(UrlSanitizer.isHttpUrl("http://example.com/logo.png"))
    }

    @Test
    fun `isHttpUrl returns true for https`() {
        assertTrue(UrlSanitizer.isHttpUrl("https://example.com/logo.png"))
    }

    @Test
    fun `isHttpUrl returns false for ftp`() {
        assertFalse(UrlSanitizer.isHttpUrl("ftp://example.com/file"))
    }

    @Test
    fun `isHttpUrl returns false for file scheme`() {
        assertFalse(UrlSanitizer.isHttpUrl("file:///etc/passwd"))
    }

    @Test
    fun `isHttpUrl returns false for content scheme`() {
        assertFalse(UrlSanitizer.isHttpUrl("content://com.example/data"))
    }

    @Test
    fun `isHttpUrl returns false for empty string`() {
        assertFalse(UrlSanitizer.isHttpUrl(""))
    }

    @Test
    fun `isHttpUrl returns false for garbage input`() {
        assertFalse(UrlSanitizer.isHttpUrl("not a url at all"))
    }

    // --- ir7.8 credential shapes (port of iOS gnm.3) ---

    private fun assertNoSecrets(result: String, vararg secrets: String) {
        secrets.forEach { assertFalse("leaked '$it' in: $result", result.contains(it)) }
    }

    @Test
    fun `redact strips bare Xtream path credentials but keeps host and stream id`() {
        val r = UrlSanitizer.redact("url=http://tv.example.com:8080/alice/sesame/12345.ts ok")
        assertEquals("url=http://tv.example.com:8080/****/****/12345.ts ok", r)
        assertNoSecrets(UrlSanitizer.redact("http://tv.example.com/alice/sesame/12345"), "alice", "sesame")
        assertNoSecrets(UrlSanitizer.redact("open failed: http://h/alice/sesame/7.m3u8: 403"), "alice", "sesame")
        assertNoSecrets(UrlSanitizer.redact("[http://h/alice/sesame/1,http://h/alice/sesame/2]"), "alice", "sesame")
    }

    @Test
    fun `redact strips live movie and series path credentials`() {
        for (kind in listOf("live", "movie", "series")) {
            val r = UrlSanitizer.redact("http://tv.example.com:8080/$kind/alice/sesame/99.mkv")
            assertEquals("http://tv.example.com:8080/$kind/****/****/99.mkv", r)
        }
    }

    @Test
    fun `redact strips userinfo for any scheme`() {
        for (url in listOf(
            "rtsp://alice:hunter2@cam.example/stream",
            "https://alice:hunter2@h.example/list.m3u",
            "rtmp://alice:hunter2@h.example:1935/live",
            "mms://alice:hunter2@h.example/x",
        )) {
            val r = UrlSanitizer.redact("connect $url done")
            assertNoSecrets(r, "alice", "hunter2")
            assertTrue(r, r.contains("@"))
        }
        assertEquals("rtsp://****@cam.example/stream", UrlSanitizer.redact("rtsp://alice:hunter2@cam.example/stream"))
    }

    @Test
    fun `redact strips Subsonic p param`() {
        assertEquals(
            "http://nd.example/rest/ping.view?u=****&p=****&v=1.16.1",
            UrlSanitizer.redact("http://nd.example/rest/ping.view?u=alice&p=enc:736573616d65&v=1.16.1"),
        )
    }

    @Test
    fun `redact covers every credential shape inside a stack trace`() {
        val cause = RuntimeException("rtsp://bob:hunter2@cam.example/x?u=carol&t=tok1&s=salt1&p=pw9")
        val ex = java.io.IOException(
            "Failed http://tv.example.com:8080/alice/sesame/123.ts and " +
                "http://tv.example.com/movie/dave/pw2/5.mkv?password=pw3",
            cause,
        )
        val stack = UrlSanitizer.redactLog(ex.stackTraceToString())
        assertTrue(stack.contains("java.io.IOException"))
        assertTrue(stack.contains("tv.example.com:8080"))
        assertTrue(stack.contains("123.ts"))
        assertNoSecrets(stack, "alice", "sesame", "bob", "hunter2", "carol", "tok1", "salt1", "pw9", "dave", "pw2", "pw3")
    }

    @Test
    fun `redact keeps plain URLs useful`() {
        for (url in listOf(
            "https://cdn.example.com/lists/radio.m3u",
            "http://example.com/stream/42.mp3",
            "rtsp://cam.example:554/stream1",
            "https://h.example/rest/getCoverArt.view?id=42&size=300",
        )) {
            assertEquals(url, UrlSanitizer.redact(url))
        }
    }

    @Test
    fun `redact is linear on long scheme-like runs`() {
        val input = "a".repeat(50_000)
        val start = System.nanoTime()
        UrlSanitizer.redact(input)
        assertTrue((System.nanoTime() - start) < 1_000_000_000L)
    }

    // --- ir7.8 review round ---

    @Test
    fun `redact strips bare path credentials before any trailing punctuation`() {
        for (input in listOf(
            "failed to open http://h:8080/alice/SECRET/123.",
            "{url=http://h/alice/SECRET/123}",
            "boom http://h/alice/SECRET/123!",
            "a|http://h/alice/SECRET/123|b",
            "http://h/alice/SECRET/123&x",
            "HTTP://h/alice/SECRET/123",
            "Https://h/alice/SECRET/123.ts.",
        )) {
            assertNoSecrets(UrlSanitizer.redact(input), "alice", "SECRET")
        }
        assertEquals("ok http://h:8080/****/****/123.", UrlSanitizer.redact("ok http://h:8080/alice/SECRET/123."))
    }

    @Test
    fun `redact bare path does not touch longer or non-numeric paths`() {
        for (url in listOf(
            "http://h/a/b/123/more",
            "http://h/a/b/123abc",
            "http://h/a/b/c",
            "https://cdn.example.com/2024/01/15/radio.mp3",
            "http://h/a/b/123.ts/more",
        )) {
            assertEquals(url, UrlSanitizer.redact(url))
        }
    }

    @Test
    fun `redact strips userinfo when the password contains at-signs`() {
        assertEquals("rtsp://****@h/s", UrlSanitizer.redact("rtsp://alice:p@ss@h/s"))
        assertNoSecrets(UrlSanitizer.redact("x https://alice:a@b@c@h.example/list.m3u y"), "alice", "a@b", "b@c")
        // a later @ in the path must not be swallowed
        assertEquals("http://****@h/x@y", UrlSanitizer.redact("http://alice:pw@h/x@y"))
        assertEquals("http://h?q=a@b", UrlSanitizer.redact("http://h?q=a@b"))
    }

    @Test
    fun `redact userinfo stays linear on long at-free runs`() {
        val input = "http://" + "a".repeat(50_000) + " " + "rtsp://" + "b".repeat(50_000)
        val start = System.nanoTime()
        UrlSanitizer.redact(input)
        assertTrue((System.nanoTime() - start) < 1_000_000_000L)
    }

    @Test
    fun `redact strips bearer tokens and pwd params`() {
        assertEquals("Authorization: Bearer ****", UrlSanitizer.redact("Authorization: Bearer eyJabc.def-ghi"))
        assertNoSecrets(UrlSanitizer.redact("header bearer tok123 sent"), "tok123")
        assertEquals("http://h/x?pwd=****&passwd=****&a=1", UrlSanitizer.redact("http://h/x?pwd=s1&passwd=s2&a=1"))
    }

    // --- n12 hardening: probes from the PR #40 review ---

    @Test
    fun `redact strips Xtream path credentials cut off before the stream id`() {
        assertEquals("http://h/live/****/****", UrlSanitizer.redact("http://h/live/alice/s3cret"))
        assertEquals("open http://h:8080/movie/****/**** failed", UrlSanitizer.redact("open http://h:8080/movie/alice/s3cret failed"))
        assertEquals("http://h/series/****/****?x=1", UrlSanitizer.redact("http://h/series/alice/s3cret?x=1"))
        // timeshift uses the same user/pass layout; the rest of the path stays visible
        assertEquals(
            "http://h/timeshift/****/****/120/2024-01-01:10-00/77.ts",
            UrlSanitizer.redact("http://h/timeshift/alice/s3cret/120/2024-01-01:10-00/77.ts"),
        )
    }

    @Test
    fun `redact strips credentials from a fully percent-encoded URL`() {
        val r = UrlSanitizer.redact("http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts")
        assertNoSecrets(r, "alice", "s3cret")
        assertEquals("http://h/live/****/****/1.ts", r)
        // lowercase hex, embedded as a query value, and userinfo
        assertNoSecrets(
            UrlSanitizer.redact("GET http://proxy/x?url=http%3a%2f%2fh%2flive%2falice%2fs3cret%2f1.ts&b=2"),
            "alice", "s3cret",
        )
        assertNoSecrets(UrlSanitizer.redact("https%3A%2F%2Falice%3Ahunter2%40h%2Fx"), "alice", "hunter2")
        // double-encoded
        assertNoSecrets(UrlSanitizer.redact("http%253A%252F%252Fh%252Flive%252Falice%252Fs3cret%252F1.ts"), "alice", "s3cret")
    }

    @Test
    fun `redact leaves percent-encoded text without credentials untouched`() {
        for (s in listOf(
            "buffer 50% full",
            "http://h/a%20b/c.mp3",
            "https%3A%2F%2Fcdn.example.com%2Fradio.m3u",
            "http://h/x?q=a%40b",
            "bad %zz escape",
        )) {
            assertEquals(s, UrlSanitizer.redact(s))
        }
    }

    @Test
    fun `redact decodes credentials in tokens that also hold a stray percent`() {
        for (s in listOf(
            "url=http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts%",
            "http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts&pct=50%",
            "{\"u\":\"http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret\",\"p\":\"5%\"}",
            "bad %zz http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts%zz",
            "http%3A%2F%2Falice%3Ahunter2%40h%2Fx%2",
        )) {
            assertNoSecrets(UrlSanitizer.redact(s), "alice", "s3cret", "hunter2")
        }
        assertEquals(
            "http://h/live/****/****/1.ts&pct=50%",
            UrlSanitizer.redact("http%3A%2F%2Fh%2Flive%2Falice%2Fs3cret%2F1.ts&pct=50%"),
        )
    }

    @Test
    fun `redact never writes decoded control characters into the log`() {
        val r = UrlSanitizer.redact("x%0Aforged%3Ftoken%3Dz")
        assertEquals("x\\nforged?token=****", r)
        val r2 = UrlSanitizer.redact("a%0D%00%1B%C2%85%7F%FF?token%3Dz")
        assertFalse(r2, r2.any { it.isISOControl() })
        assertEquals("a\\r\\u0000\\u001b\\u0085\\u007f\uFFFD?token=****", r2)
    }

    // Neutralised bytes must not become a pattern delimiter (`?` used to), or the match stops short and leaks.
    @Test
    fun `redact strips Xtream path with an invalid byte before the password`() {
        assertEquals("/live/****/****/1.ts", UrlSanitizer.redact("%2Flive%2Falice%2F%FFs3cret%2F1.ts"))
    }

    @Test
    fun `redact strips Xtream path with a NUL before the password`() {
        assertEquals("/live/****/****", UrlSanitizer.redact("%2Flive%2Falice%2F%00s3cret"))
    }

    @Test
    fun `redact strips Xtream path with a C1 control before the password`() {
        assertEquals("/live/****/****", UrlSanitizer.redact("%2Flive%2Falice%2F%C2%85s3cret"))
    }

    @Test
    fun `redact strips userinfo with a NUL before the user`() {
        assertEquals("http://****@h/x", UrlSanitizer.redact("http%3A%2F%2F%00alice%3Apw%40h%2Fx"))
    }

    @Test
    fun `redact strips userinfo with an invalid byte in the password`() {
        assertEquals("http://****@h/x", UrlSanitizer.redact("http%3A%2F%2Falice%3Apw%FF%40h%2Fx"))
    }

    @Test
    fun `redact strips userinfo with a truncated multi-byte sequence`() {
        assertEquals("http://****@h/x", UrlSanitizer.redact("http%3A%2F%2F%E2alice%3Apw%40h%2Fx"))
    }

    @Test
    fun `redact strips credentials holding multi-byte UTF-8`() {
        val r = UrlSanitizer.redact("http%3A%2F%2Fh%2Flive%2Fal%C3%A9x%2Fs3cr%C3%A9t%2F1.ts")
        assertEquals("http://h/live/****/****/1.ts", r)
        assertEquals("http://****@h/x", UrlSanitizer.redact("http%3A%2F%2Fal%C3%A9x%3Apw%C3%A9%40h%2Fx"))
    }

    @Test
    fun `redact strips credentials holding a multi-byte sequence split by a literal char`() {
        assertEquals("/live/****/****/1.ts", UrlSanitizer.redact("%2Flive%2Falice%2Fs3%C3x%A9cret%2F1.ts"))
        assertEquals("http://****@h/x", UrlSanitizer.redact("http%3A%2F%2Falice%3Apw%C3x%A9%40h%2Fx"))
    }

    @Test
    fun `redact strips Xtream path credentials in any case and with repeated slashes`() {
        assertEquals("http://h/LIVE/****/****/1.ts", UrlSanitizer.redact("http://h/LIVE/alice/s3cret/1.ts"))
        assertEquals("http://h/Movie/****/****/2.mkv", UrlSanitizer.redact("http://h/Movie/alice/s3cret/2.mkv"))
        assertNoSecrets(UrlSanitizer.redact("http://h//live//alice//s3cret//1.ts"), "alice", "s3cret")
    }

    @Test
    fun `redact strips uppercase Subsonic auth params`() {
        assertEquals("http://h/rest/ping.view?U=****&P=****", UrlSanitizer.redact("http://h/rest/ping.view?U=alice&P=pw"))
        assertEquals("?U=****&T=****&S=****&v=1", UrlSanitizer.redact("?U=alice&T=tok&S=salt&v=1"))
    }

    @Test
    fun `redact strips scheme-less userinfo`() {
        assertEquals("****@h/stream", UrlSanitizer.redact("alice:s3cret@h/stream"))
        assertEquals("connect ****@h.example:554/stream now", UrlSanitizer.redact("connect alice:s3cret@h.example:554/stream now"))
        assertEquals("url=****@h/x", UrlSanitizer.redact("url=alice:p@ss@h/x"))
        assertNoSecrets(UrlSanitizer.redact("(alice:s3cret@h)"), "alice", "s3cret")
    }

    @Test
    fun `redact scheme-less userinfo leaves ordinary text alone`() {
        for (s in listOf(
            "mail bob@example.com",
            "ssh deploy@example.com:org/repo.git",
            "java.lang.Object@1a2b3c",
            "at 12:34:56.789 ok",
            "http://h:8080/x@y",
        )) {
            assertEquals(s, UrlSanitizer.redact(s))
        }
    }

    @Test
    fun `redact strips sig and jsessionid tokens`() {
        assertEquals("http://h/x.m3u8?sig=****&e=1", UrlSanitizer.redact("http://h/x.m3u8?sig=abc123&e=1"))
        assertEquals("http://h/x?signature=****", UrlSanitizer.redact("http://h/x?signature=abc123"))
        assertEquals("http://h/x;jsessionid=****", UrlSanitizer.redact("http://h/x;jsessionid=0A1B2C3D"))
        assertEquals("JSESSIONID=****", UrlSanitizer.redact("JSESSIONID=0A1B2C3D"))
    }

    /**
     * Declined probe: `https://h/alice/s3cret/abc.ts`. Xtream stream ids are integers (XtreamCodesApi builds
     * `/live/<user>/<pass>/<Long id>.<ext>`), and a host/a/b/name.ext path with a non-numeric name is the
     * ordinary shape of radio and CDN URLs. Matching it would blank the useful directories of every such URL.
     */
    @Test
    fun `redact bare path keeps non-numeric stream names visible`() {
        for (url in listOf(
            "https://radio.example.com/radio/8000/radio.mp3",
            "https://cdn.example.com/hls/jazz/playlist.m3u8",
            "https://h/alice/s3cret/abc.ts",
        )) {
            assertEquals(url, UrlSanitizer.redact(url))
        }
    }

    // --- n12: already-handled shapes that must keep working ---

    @Test
    fun `redact keeps handling Xtream URLs in prose parens quotes and punctuation`() {
        assertEquals("see (http://h/live/****/****/1.ts).", UrlSanitizer.redact("see (http://h/live/alice/s3cret/1.ts)."))
        assertEquals("url=\"http://h/****/****/12.ts\",", UrlSanitizer.redact("url=\"http://h/alice/s3cret/12.ts\","))
        assertNoSecrets(UrlSanitizer.redact("'http://h/live/alice/s3cret/1.ts'"), "alice", "s3cret")
        assertNoSecrets(UrlSanitizer.redact("(http://h/alice/s3cret/12)"), "alice", "s3cret")
    }

    @Test
    fun `redact keeps handling userinfo with percent-encoded at and access_token`() {
        assertEquals("http://****@h/x", UrlSanitizer.redact("http://alice%40corp.com:pw@h/x"))
        assertEquals("https://h/cb?access_token=****&x=1", UrlSanitizer.redact("https://h/cb?access_token=eyJ.abc&x=1"))
        assertEquals("HTTP://****@h/x", UrlSanitizer.redact("HTTP://alice:pw@h/x"))
    }

    @Test
    fun `redact stays fast on long pathological inputs`() {
        val input = listOf(
            "a".repeat(20_000),
            "/live/".repeat(5_000),
            "%41".repeat(10_000),
            "%" + "25".repeat(10_000),
            "=a:".repeat(10_000),
            "(a:".repeat(10_000),
            "a:" + "b".repeat(20_000),
            "?u=".repeat(5_000),
            "http://h/" + "x/".repeat(10_000),
            "/live//".repeat(5_000),
            "%" + "%0".repeat(10_000),
        ).joinToString(" ")
        val start = System.nanoTime()
        UrlSanitizer.redact(input)
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took ${ms}ms", ms < 1_000)
    }

    // --- hgd: JSON escapes, line breaks, more bare-path forms ---

    private fun assertHidden(vararg texts: String) = texts.forEach {
        assertNoSecrets(UrlSanitizer.redact(it), "alice", "ALICE", "s3cret", "S3CRET")
    }

    @Test
    fun `redact strips logins from JSON-escaped addresses (hgd)`() {
        assertEquals("http://h/live/****/****/1.ts", UrlSanitizer.redact("""http:\/\/h\/live\/alice\/s3cret\/1.ts"""))
        assertEquals("http://h:8080/****/****/123", UrlSanitizer.redact("""http:\/\/h:8080\/alice\/s3cret\/123"""))
        assertHidden(
            """{"a":"http:\/\/h:8080\/alice\/s3cret\/123","b":"x\/y"}""",
            """{"a":"http:\/\/h:8080\/alice\/s3cret\/123\/","b":"x\/y"}""",
            """{\"a\":\"http:\\\/\\\/h\\\/live\\\/alice\\\/s3cret\\\/1.ts\"}""",
            """http:\u002f\u002Fh\u002flive\u002falice\u002fs3cret""",
            """http:\/\/alice:s3cret@h\/x""",
            """http://alice\u003as3cret\u0040h/x""",
            """x?c=1\u0026u=alice\u0026p\u003ds3cret""",
            """http%3A%5C%2F%5C%2Fh%5C%2Flive%5C%2Falice%5C%2Fs3cret""",
        )
    }

    @Test
    fun `redact strips login fields from a JSON body (hgd)`() {
        assertEquals(
            """{"username":"****","password":"****","port":"80"}""",
            UrlSanitizer.redact("""{"username":"alice","password":"s3cret","port":"80"}"""),
        )
        assertHidden(
            """{"user":{"accessToken": "s3cret"},"refreshToken" : "s3cret"}""",
            """{\"password\":\"s3cret\"}""",
            """{"password":"x\"s3cret"}""",
            """{"Password":"a b s3cret""",
        )
        assertEquals("""{"password":****}""", UrlSanitizer.redact("""{"password":12345}"""))
        assertEquals("""{"user":{"id":1}}""", UrlSanitizer.redact("""{"user":{"id":1}}"""))
    }

    @Test
    fun `redact strips logins split over a line break (hgd)`() {
        assertEquals("/live/****/****", UrlSanitizer.redact("/live/alice\n/s3cret"))
        assertHidden(
            "http://h/live/\r\nalice/s3cret/1.ts",
            "http://h/live/al\nice/s3cret/1.ts",
            "open http://h/live/alice/\n  s3cret/1.ts failed",
            "http://h\n/alice/\ns3cret/\n123.ts",
            "http://h/alice/s3cret/\n123",
            "http://alice:\ns3cret@h/x",
            "http://h/x?password=\ns3cret",
            "http%3A%2F%2Fh%2Flive%2Falice\n%2Fs3cret%2F1.ts",
        )
        assertFalse(UrlSanitizer.redact("http://h/live/alice/s3\ncret/1.ts").contains("cret"))
        assertFalse(UrlSanitizer.redact("http://h/x?token=s3\ncret&b=1").contains("cret"))
    }

    @Test
    fun `redact keeps ordinary line breaks (hgd)`() {
        for (s in listOf(
            "one\ntwo\n\nthree\n",
            "http://h/x.m3u\nhttp://h/y.m3u\n",
            "{\n  \"host\": \"h\",\n  \"path\": \"/a/b\"\n}",
        )) assertEquals(s, UrlSanitizer.redact(s))
        assertEquals(
            "[12:00] http://h/x?token=****\n[12:01] next",
            UrlSanitizer.redact("[12:00] http://h/x?token=abc\n[12:01] next"),
        )
        assertEquals(
            "E: http://h/x?token=****\n\tat a.b(C.kt:1)\nCaused by: x",
            UrlSanitizer.redact("E: http://h/x?token=abc\n\tat a.b(C.kt:1)\nCaused by: x"),
        )
    }

    @Test
    fun `redact strips more bare-path forms (hgd)`() {
        assertEquals("http://h/****/****/123/", UrlSanitizer.redact("http://h/alice/s3cret/123/"))
        assertEquals("http://h/****/****/123-hd", UrlSanitizer.redact("http://h/alice/s3cret/123-hd"))
        assertEquals("http://h/****/****/123.ts.m3u8?x=1", UrlSanitizer.redact("http://h/alice/s3cret/123.ts.m3u8?x=1"))
        assertEquals("rtmp://h:1935/****/****/123", UrlSanitizer.redact("rtmp://h:1935/alice/s3cret/123"))
        assertEquals("h:8080/****/****/123.ts", UrlSanitizer.redact("h:8080/alice/s3cret/123.ts"))
        assertEquals("http://h/tv/****/****/123.ts", UrlSanitizer.redact("http://h/tv/alice/s3cret/123.ts"))
        assertHidden(
            "RTSP://h/ALICE/S3CRET/123.TS",
            "mms://h/alice/s3cret/123",
            "GET /alice/s3cret/123.ts HTTP/1.1",
            "h/alice/s3cret/123/.",
            "(http://h/alice/s3cret/123/)",
            "http://h//alice//s3cret//123//",
            "h:80//alice/s3cret/123",
            "h:80/alice/s3cret/1,h:80/alice/s3cret/2",
            "http://h/alice/s3cret/123_hd",
            "http%3A%2F%2Fh%2Falice%2Fs3cret%2F123%2F",
            "http://h/al%69ce/s3cret/123-hd",
        )
        // Numeric user name and password: the last number is the stream id.
        assertEquals("http://h/****/****/789.ts", UrlSanitizer.redact("http://h/123/456/789.ts"))
    }

    @Test
    fun `redact strips userinfo with a slash, a question mark or an at-sign in it (hgd)`() {
        assertHidden(
            "http://alice:pw/s3cret@h/x",
            "http://alice:pw?s3cret@h/x",
            "http://alice:pw#s3cret@h/x",
            "alice@corp.example:s3cret@h/x",
            "a|alice:s3cret@h/x",
            "HTTP://ALICE:S3CRET@H/X",
        )
        assertEquals("http://h:8080/x@y", UrlSanitizer.redact("http://h:8080/x@y"))
    }

    @Test
    fun `redact strips Subsonic and Audiobookshelf params in any notation (hgd)`() {
        assertHidden(
            "http://h/rest/stream.view?c=A&amp;u=alice&amp;t=s3cret&amp;s=s3cret&amp;p=s3cret",
            "http://h/rest/stream.view?U=alice&T=s3cret&S=s3cret&P=enc%3As3cret",
            "http://h/rest/x%3Fu%3Dalice%26t%3Ds3cret%26s%3Ds3cret%26p%3Ds3cret",
            "http://h/api/items/1/file/2?token=s3cret",
            "http://h/api/items/1/file/2?TOKEN%3Ds3cret",
            "adagiostream://oauth?state=1&code=s3cret",
            "http://h/auth/openid/callback?code_verifier=s3cret",
        )
    }

    @Test
    fun `redact stays fast on long hostile lines (hgd)`() {
        val inputs = mapOf(
            "backslashes" to "\\".repeat(200_000),
            "escaped slashes" to "\\/".repeat(100_000),
            "numeric path" to "/1".repeat(100_000),
            "urls in one token" to "http://h/a/b/1,".repeat(20_000),
            "short lines" to "a\n".repeat(100_000),
            "breaks" to "\n".repeat(200_000),
            "spaces before a break" to (" ".repeat(50_000) + "\n").repeat(4),
            "live and breaks" to "/live/\n".repeat(30_000),
            "json keys" to "\"password\":\"".repeat(20_000),
            "json key, backslashes" to "\"password" + "\\".repeat(200_000),
            "json value, escaped quotes" to "\"password\":\"" + "\\\"".repeat(100_000),
            "userinfo" to "http://a:b".repeat(20_000),
            "userinfo, slashes" to "://a:b/".repeat(30_000),
            "at signs" to "a@".repeat(100_000),
            "one long word" to "a".repeat(500_000),
            "digits" to "/a/b/" + "1".repeat(500_000),
            "percent and breaks" to "%2F\n".repeat(50_000),
        )
        for ((name, input) in inputs) {
            val start = System.nanoTime()
            UrlSanitizer.redact(input)
            val ms = (System.nanoTime() - start) / 1_000_000
            assertTrue("$name took ${ms}ms", ms < 2_000)
        }
    }

    @Test
    fun `redact strips a bare path with a hash in the login (hgd)`() {
        assertEquals("http://h:8080/****/****/123.ts", UrlSanitizer.redact("http://h:8080/alice/s3#cret/123.ts"))
        assertEquals("http://h:8080/****/****/123.ts", UrlSanitizer.redact("http://h:8080/al#ice/s3cret/123.ts"))
        assertEquals("http://h:8080/****/****/123.ts#t=1", UrlSanitizer.redact("http://h:8080/alice/s3cret/123.ts#t=1"))
        assertEquals("http://h/a/radio.mp3#x", UrlSanitizer.redact("http://h/a/radio.mp3#x"))
    }

    @Test
    fun `redact strips all of a live, movie or series password with a special character (hgd)`() {
        for (kind in listOf("live", "movie", "series")) {
            for (password in listOf("s3?cret", "s3#cret", "s3 cret", "s3 c?r#et s3cret")) {
                assertEquals("open http://h:8080/$kind/****/****/12.ts failed", UrlSanitizer.redact("open http://h:8080/$kind/alice/$password/12.ts failed"))
            }
        }
        assertEquals("/live/****/****/12", UrlSanitizer.redact("/live/al ice/s3cret/12"))
        assertEquals("http://h/live/****/****", UrlSanitizer.redact("http://h/live/alice/s3#cret"))
        assertEquals("http://h/live/****/****/12.ts", UrlSanitizer.redact("http%3A%2F%2Fh%2Flive%2Falice%2Fs3%20cret%2F12.ts"))
        // Two addresses on a line: neither login shields the other.
        assertEquals(
            "http://h/live/****/**** http://h/live/****/****/1.ts",
            UrlSanitizer.redact("http://h/live/alice/s3cret http://h/live/bob/s3cret/1.ts"),
        )
    }

    @Test
    fun `redact strips a password that starts with digits like a port (fy56)`() {
        assertEquals("http://****@h/get.php?type=m3u", UrlSanitizer.redact("http://alice:1234#s3cret@h/get.php?type=m3u"))
        assertEquals("http://****@h/x", UrlSanitizer.redact("http://alice:123/s3cret@h/x"))
        assertEquals("http://****@h:8080/x", UrlSanitizer.redact("http://alice:123?s3cret@h:8080/x"))
        // A real port with an '@' later in the path or query stays.
        for (text in listOf("http://h:8080/x@y", "http://h:8080/get.php?email=a@b.example", "http://h:8080?email=a@b.example&x=1")) {
            assertEquals(text, UrlSanitizer.redact(text))
        }
    }

    @Test
    fun `redact leaves ordinary paths with spaces and ratios alone (fy56)`() {
        for (text in listOf(
            "/storage/emulated/0/Music/Pink Floyd/01 - Time.mp3",
            "http://h/My Music/Artist/01 - Song.mp3",
            "http://h/a/b retry 1/3",
            "http://h/x/list page 3/10",
        )) {
            assertEquals(text, UrlSanitizer.redact(text))
        }
    }

    @Test
    fun `redact fails closed when cleaning throws (fy56)`() {
        assertEquals("(hidden)", UrlSanitizer.hideOnFailure { throw RuntimeException("regex stack overflow") })
        assertEquals("(hidden)", UrlSanitizer.hideOnFailure { throw StackOverflowError() })
        assertEquals("ok", UrlSanitizer.hideOnFailure { "ok" })
        assertEquals("(hidden)", UrlSanitizer.hideOnFailure { throw OutOfMemoryError() })
        assertEquals("(hidden)", UrlSanitizer.hideOnFailure { throw Error("any other failure") })
    }

    @Test
    fun `redact cuts very long text before any pattern runs, and hides what the cut may have split (w002)`() {
        // Spaces break it into short runs, so only a length cap keeps ICU's backtrack stack from overflowing.
        val long = "keep\n\npassword\":\"" + "a b ".repeat(100_000)
        val result = UrlSanitizer.redact(long)
        assertTrue(result.length.toString(), result.length <= 70_000)
        assertTrue(result, result.startsWith("keep"))
        assertTrue(result, result.endsWith("(hidden)"))
    }

    @Test
    fun `redact hides a run without spaces that is too long to clean, and the rest of the text from its line group (fy56)`() {
        val long = "http://h/" + "a/".repeat(10_000) + "alice/s3cret/1.ts"
        assertEquals("(hidden)", UrlSanitizer.redact("before $long after"))
        // A login split over lines is hidden with the long run it is joined to (fy56 F1).
        val x = "x".repeat(9_000)
        assertEquals("(hidden)", UrlSanitizer.redact("open http://alice:s3cr\net@h/$x failed"))
        assertEquals("(hidden)", UrlSanitizer.redact("open http://alice:s3cr \n et@h/x\n$x failed"))
        // Lines the cleaner never joins to the one above stay: after a blank line, a new log entry or a stack frame.
        assertEquals("keep http://h/a.mp3\n\n(hidden)", UrlSanitizer.redact("keep http://h/a.mp3\n\nopen $x\nnext"))
        assertEquals("[1] ok\n(hidden)", UrlSanitizer.redact("[1] ok\n[2] open $x\n[3] next"))
        assertEquals("E: boom\n\tat a.B(C.kt:1)\n(hidden)", UrlSanitizer.redact("E: boom\n\tat a.B(C.kt:1)\n\tat $x\n\tat d.E"))
    }

    @Test
    fun `redact shows nothing after a long run, also a value across a space (fy56 review 4)`() {
        val pad = "{\"a\":\"" + "x".repeat(9_000) + "\","
        for (text in listOf(
            pad + "\"password\":\"correct horse battery staple\"}",
            pad + "\"password\": \"correct horse battery staple\"}",
            "http://h/" + "a/".repeat(5_000) + "live/alice/s3 cret/43.ts",
            // Android's regex engine counts U+00A0 and U+2028 as spaces.
            pad + "\u00A0\"password\":\"correct horse\"}",
            pad + "\u2028\"password\":\"correct horse\"}",
            // A key at the end of the long run, its value lines further on.
            pad + "\"password\"\n\n:\n\n\"correct horse\"}",
        )) {
            val out = UrlSanitizer.redact(text)
            assertEquals(text.take(40), "(hidden)", out)
        }
        // U+00A0 doesn't end a run: one run of 10,001 characters.
        assertEquals("(hidden)", UrlSanitizer.redact("y".repeat(5_000) + "\u00A0" + "z".repeat(5_000)))
    }

    @Test
    fun `redact counts a CRLF as one line break when hiding a long run (fy56 review 4)`() {
        val x = "x".repeat(9_000)
        // The login's halves are joined over the CRLF, so both go with the long run; the blank line before stays.
        assertEquals("keep\r\n\r\n(hidden)", UrlSanitizer.redact("keep\r\n\r\nopen http://alice:s3cr\r\net@h/x $x"))
        assertEquals("keep\r\n\r\n(hidden)", UrlSanitizer.redact("keep\r\n\r\nhttp://alice:s3cr\r\n$x"))
        // A CR alone is a line break too.
        assertEquals("keep\r\r(hidden)", UrlSanitizer.redact("keep\r\ropen http://alice:s3cr\ret@h/x $x"))
        assertEquals("[1] ok\r(hidden)", UrlSanitizer.redact("[1] ok\r[2] open $x\r[3] next"))
    }

    @Test
    fun `redact strips more login params (hgd)`() {
        for (name in listOf("mac", "pw", "login", "usr", "user_name", "sid", "session", "hash", "st", "jwt", "JWT")) {
            assertEquals("http://h/x?a=1&$name=****&b=2", UrlSanitizer.redact("http://h/x?a=1&$name=00:1A:79:s3cret&b=2"))
            assertEquals("http://h/x?$name=****", UrlSanitizer.redact("http://h/x?$name=s3cret"))
        }
        // Only as whole names.
        val harmless = "http://h/x?host=a&list=b&latest=c&request=d&inside=e"
        assertEquals(harmless, UrlSanitizer.redact(harmless))
    }

    // --- address() tests: what of an address may be logged ---

    @Test
    fun `address gives scheme, host, port and a known extension (hgd)`() {
        for ((url, expected) in mapOf(
            "http://h.example:8080/live/alice/s3cret/12.ts" to "http://h.example:8080 (ts)",
            "https://h.example/alice/s3cret/index.M3U8?token=s3cret" to "https://h.example (m3u8)",
            "HTTP://h/alice/radio.mp3#s3cret" to "http://h (mp3)",
            "https://h/s3cret.aac" to "https://h (aac)",
            "rtsp://alice:s3cret@cam.example:554/s3cret" to "rtsp://cam.example:554",
            "http://alice@corp.example:s3@cret@h:80/x" to "http://h:80",
            "http://[2001:db8::1]:8080/alice/12.ts" to "http://[2001:db8::1]:8080 (ts)",
            "http://h" to "http://h",
            "http://h:8080?u=alice" to "http://h:8080",
            "http://h/alice/12.s3cret" to "http://h",
            "file:///sdcard/alice/a.mp3" to "file:// (mp3)",
        )) assertEquals(url, expected, UrlSanitizer.address(url))
    }

    @Test
    fun `address gives no host when part of a login could be taken for it (hgd)`() {
        for (url in listOf(
            "http://alice:s3cret/x", "http://alice:12/s3cret@h/x", "http://alice:s3/cret@h/x", "http://alice:s3?cret@h/x",
            "http://alice:s3#cret@h/x", "http://alice:12#s3cret@h", "http://alice%3As3cret%40h/x", "http://alice s3cret/x",
        )) assertEquals(url, "http://(hidden)", UrlSanitizer.address(url))
        for (text in listOf("alice:s3cret@h/x", "h:8080/alice/s3cret/12", "/live/alice/s3cret/12.ts", "", " ")) {
            assertEquals(text, "(hidden)", UrlSanitizer.address(text))
        }
        assertEquals("none", UrlSanitizer.address(null))
    }

    /** ponytail: looks at names only, one line at a time. An address under another name slips through. */
    @Test
    fun `no log call writes an address as it is (hgd)`() {
        val address = Regex("""(?i)\$\{?[\w.?!()]*(ur[il]|address|location)\b""")
        val safe = Regex("""\$\{UrlSanitizer\.address\(.*?\)\}""")
        val hits = logLines().filter { (_, line) -> address.containsMatchIn(safe.replace(line, "")) }
        assertEquals(hits.joinToString("\n"), 0, hits.size)
    }

    /**
     * A channel, entry or account name can hold a login (old custom-playlist names did, and users type them):
     * log ids instead. Song titles and artists are fine; a channel's media item title or station is its name.
     * ponytail: same name-only, one-line scan as above.
     */
    @Test
    fun `no log call writes a channel or entry name (hjae)`() {
        // For a station item, metadata artist is the channel name (guide on) or its group, so it's flagged too.
        val name = Regex("""(?i)\$(\{[\w.?!()\[\]]*?(\.name|\.station|\.username|\.password|\.accountname|mediametadata\.(title|artist)|meta\.(title|artist))\b|\{?\w*(channel|stream|account|entry|playlist)name\b|\{?(name|station|username|password)\b)""")
        for (t in listOf("\${channel.name}", "\${_currentChannel.value?.name}", "\$channelName", "\${it.mediaMetadata.title}", "\${meta.station}", "\$name",
            "\${meta.artist}", "\${it.mediaMetadata.artist}", "\$username", "\$userName", "\$password", "\${account.username}",
            "\${creds.password}", "\${channel.accountName}", "\${_currentChannel.value?.accountName}",
        )) {
            assertTrue(t, name.containsMatchIn(t))
        }
        for (t in listOf("\${track.title}", "\${track.artist}", "\${channel.id}", "\${names.size}")) assertFalse(t, name.containsMatchIn(t))
        val hits = logLines().filter { (_, line) -> name.containsMatchIn(line) }
        assertEquals(hits.joinToString("\n"), 0, hits.size)
    }

    /**
     * rko5: search text, Cast device names (often a person's) and browse parent ids (an IPTV group name) are
     * logged as a length, not at all, or through browseIdForLog. ponytail: same name-only, one-line scan.
     */
    @Test
    fun `no log call writes search text, a Cast device name or a raw parent id (rko5)`() {
        val typed = Regex("""\$(query|parentId)\b|\$\{(query|parentId)}|friendlyName""")
        for (t in listOf("query='\$query'", "\${query}", "parentId=\$parentId", "\${parentId}", "\${session.castDevice?.friendlyName}")) {
            assertTrue(t, typed.containsMatchIn(t))
        }
        for (t in listOf("\${query.length}", "\${browseIdForLog(parentId)}", "\$queryCount")) assertFalse(t, typed.containsMatchIn(t))
        val hits = logLines().filter { (_, line) -> typed.containsMatchIn(line) }
        assertEquals(hits.joinToString("\n"), 0, hits.size)
    }

    /**
     * 5x0g: a log call may write only values known to be safe; anything else fails here, whatever its name. Values
     * are each `$x` and `${...}` in the call's strings and each piece of code outside them (a `+ x`, a message
     * variable, a throwable), over any number of lines. Safe: constants, counts, ids, times, booleans, class names,
     * text through UrlSanitizer or a *ForLog helper, and the values listed in [safeLogValues] with why.
     */
    @Test
    fun `a log call writes only values known to be safe (5x0g)`() {
        val calls = logCalls()
        assertTrue("found ${calls.size} log calls", calls.size > 200)
        val used = mutableSetOf<String>()
        val hits = calls.flatMap { c ->
            c.values.filterNot { v -> isSafeLogValue(v) || "${c.file}: $v".let { k -> (k in safeLogValues).also { if (it) used += k } } }
                .map { "${c.where}: $it" }
        }
        assertEquals(hits.joinToString("\n"), 0, hits.size)
        val stale = safeLogValues.keys - used
        assertEquals("listed as safe but no longer logged: $stale", emptySet<String>(), stale)
    }

    @Test
    fun `the log scan fails on each kind of value the bead found it missing (5x0g)`() {
        fun flagged(src: String) = scanLogCalls("X.kt", src).flatMap { it.values }.filterNot(::isSafeLogValue)
        val d = "$"
        for ((src, value) in listOf(
            """DebugLogger.log("play ${d}channel", DebugLogger.Category.PLAYER)""" to "channel", // Channel.toString holds streamURL
            """DebugLogger.log("GET ${d}request")""" to "request",
            """DebugLogger.log("open ${d}mrl", AUTO)""" to "mrl",
            """DebugLogger.log("link ${d}{links.first()}")""" to "links.first()",
            """DebugLogger.log("names ${d}channelNames")""" to "channelNames", // plural names
            """DebugLogger.log("groups ${d}{groups.joinToString()}")""" to "groups.joinToString()",
            """DebugLogger.log("open " + url, DebugLogger.Category.VLC)""" to "url", // concatenation
            "DebugLogger.log(\n    \"Failed to open \" +\n        streamUrl,\n    DebugLogger.Category.PLAYER,\n)" to "streamUrl", // several lines
            "DebugLogger.log(\n    \"\"\"fetch ${d}{track.streamUrl}\"\"\".trimIndent(),\n)" to "track.streamUrl",
            """DebugLogger.log("failed: ${d}{e.message}")""" to "e.message",
            """DebugLogger.log("failed: ${d}e")""" to "e",
            """Log.e(TAG, "failed", e)""" to "e", // a throwable prints its messages
            """log("capture ${d}{UrlSanitizer.redact(a) + name}")""" to "UrlSanitizer.redact(a) + name",
            """DebugLogger.log(message)""" to "message", // built elsewhere: unknown
        )) {
            assertEquals(src, listOf(value), flagged(src))
        }
        val safe = """DebugLogger.log("ok ${d}{channel.id} ${d}{items.size} ${d}{e::class.simpleName} ${d}{e.javaClass.simpleName} """ +
            """${d}{UrlSanitizer.address(url)} ${d}{browseIdForLog(parentId)} ${d}{query.length} ${d}{positionMs}ms ${d}isPlaying """ +
            """${d}{x != null} ${d}MAX_RETRIES", category = DebugLogger.Category.PLAYER, tag = "T") // not ${d}url
            |private fun log(message: String) = Unit""".trimMargin()
        assertEquals(emptyList<String>(), flagged(safe))
        assertEquals(1, scanLogCalls("X.kt", safe).size) // a helper's declaration is not a call
        for (v in listOf("item.mediaId", "parentId")) assertFalse(v, isSafeLogValue(v)) // browse ids can be group names
    }

    @Test
    fun `the log scan is linear in the size of the code (5x0g)`() {
        val src = "DebugLogger.log(\"a ${'$'}{x.size}\" + \"b\", DebugLogger.Category.GENERAL)\n".repeat(20_000)
        val started = System.nanoTime()
        assertEquals(20_000, scanLogCalls("X.kt", src).size)
        assertTrue("took ${(System.nanoTime() - started) / 1_000_000} ms", System.nanoTime() - started < 2_000_000_000)
    }

    /**
     * 5x0g: ways to the system log the call scan above doesn't parse. printStackTrace and System.out/err write every
     * message of the chain (an OkHttp or SSL one can quote the address); an alias or a reference hides a log call.
     * Only DebugLogger, which redacts its crash stack, may print a stack.
     */
    @Test
    fun `no code writes to the system log around the scanned log calls (5x0g)`() {
        for (t in listOf("e.printStackTrace()", "t.printStackTrace(System.err)", "System.err.println(x)", "System.out.print(x)",
            "Log.println(Log.WARN, TAG, msg)", "import android.util.Log as L", "list.forEach(DebugLogger::log)",
        )) {
            assertTrue(t, unscannedLog.containsMatchIn(t))
        }
        for (t in listOf("Log.d(TAG, msg)", "DebugLogger.log(msg)", "printer.println(x)")) assertFalse(t, unscannedLog.containsMatchIn(t))
        val files = java.io.File("src/main").walkTopDown().filter { it.extension == "kt" && it.name != "DebugLogger.kt" }.toList()
        assertTrue("found ${files.size} files", files.size > 50)
        val hits = files.flatMap { f -> f.readLines().withIndex().filter { unscannedLog.containsMatchIn(it.value) }.map { "${f.name}:${it.index + 1}: ${it.value.trim()}" } }
        assertEquals(hits.joinToString("\n"), 0, hits.size)
    }

    private val unscannedLog = Regex("""\.printStackTrace\(|System\.(out|err)\.|Log\.println\(|import android\.util\.Log as|DebugLogger::log""")

    private class LogCall(val file: String, val line: Int, val text: String, val values: List<String>) {
        val where get() = "$file:$line"
    }

    /** Every log call in src/main. */
    private fun logCalls(): List<LogCall> {
        val files = java.io.File("src/main").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("found ${files.size} files", files.size > 50)
        return files.flatMap { scanLogCalls(it.name, it.readText()) }
    }

    /** For the name scans above: every log call as "File.kt" and its text on one line. */
    private fun logLines(): List<Pair<String, String>> = logCalls().map { it.file to it.text.replace(Regex("""\s*\n\s*"""), " ") }

    private val logCallStart = Regex("""(?<![\w.])(?:DebugLogger\.log|(?:android\.util\.)?Log\.(?:v|d|i|w|e|wtf)|log|println|print)\(""")

    /** One pass over [src] per call, from its `(` to the matching `)`. */
    private fun scanLogCalls(file: String, src: String): List<LogCall> {
        val calls = mutableListOf<LogCall>()
        var line = 1
        var counted = 0
        for (m in logCallStart.findAll(src)) {
            if (src.regionMatches(maxOf(0, m.range.first - 4), "fun ", 0, 4)) continue
            for (k in counted until m.range.first) if (src[k] == '\n') line++
            counted = m.range.first
            val p = LogCallParser(src)
            val args = p.args(m.range.last)
            assertNotNull("$file:$line: log call never closes", args)
            val values = args!!.flatMap { (code, inStrings) ->
                val rest = code.replace(Regex("""^\s*\w+\s*=(?!=)"""), "") // a named argument
                    .replace(Regex("""(""|'')(\.trim(Indent|Margin)\(\))?"""), "")
                inStrings + rest.split(Regex("""(?<!\+)\+(?![+=])""")).map { it.trim() }.filter { it.isNotEmpty() }
            }
            calls += LogCall(file, line, src.substring(m.range.first, p.i), values)
        }
        return calls
    }

    private class LogCallParser(val s: String) {
        var i = 0
        private val inStrings = mutableListOf<String>()

        /** From the `(` at [open]: each argument as its code outside strings, and the values in its strings. */
        fun args(open: Int): List<Pair<String, List<String>>>? {
            val args = mutableListOf<Pair<String, List<String>>>()
            val code = StringBuilder()
            var depth = 1
            i = open + 1
            while (i < s.length) {
                val c = s[i]
                when {
                    s.startsWith("//", i) -> i = s.indexOf('\n', i).let { if (it < 0) s.length else it }
                    s.startsWith("/*", i) -> i = s.indexOf("*/", i).let { if (it < 0) s.length else it + 2 }
                    c == '\'' -> { i = s.indexOf('\'', i + if (s.getOrNull(i + 1) == '\\') 3 else 2) + 1; if (i == 0) i = s.length; code.append("''") }
                    c == '"' -> { string(keep = true); code.append("\"\"") }
                    c == ',' && depth == 1 || c == ')' && depth == 1 -> {
                        args += code.toString() to inStrings.toList()
                        code.clear(); inStrings.clear(); i++
                        if (c == ')') return args
                    }
                    else -> { if (c in "([{") depth++ else if (c in ")]}") depth--; code.append(c); i++ }
                }
            }
            return null
        }

        /** At a `"`: on past the string, keeping each `$x` and `${...}` in it. */
        private fun string(keep: Boolean) {
            val raw = s.startsWith("\"\"\"", i)
            i += if (raw) 3 else 1
            while (i < s.length) {
                val c = s[i]
                val next = s.getOrNull(i + 1)
                when {
                    raw && s.startsWith("\"\"\"", i) -> { i += 3; while (s.getOrNull(i) == '"') i++; return }
                    !raw && c == '\\' -> i += 2
                    !raw && c == '"' -> { i++; return }
                    c == '$' && next == '{' -> {
                        i += 2
                        val from = i
                        template()
                        if (keep) inStrings += s.substring(from, i - 1).trim()
                    }
                    c == '$' && next != null && (next.isLetter() || next == '_') -> {
                        val from = ++i
                        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                        if (keep) inStrings += s.substring(from, i)
                    }
                    else -> i++
                }
            }
        }

        /** Inside `${`: on past its `}`. A string in it is part of the one value. */
        private fun template() {
            var depth = 1
            while (i < s.length) {
                when (s[i]) {
                    '"' -> string(keep = false)
                    '{' -> { depth++; i++ }
                    '}' -> { depth--; i++; if (depth == 0) return }
                    else -> i++
                }
            }
        }
    }

    /** Safe by its form, wherever it is logged. Browse ids (mediaId, parentId) can be an IPTV group name: not ids here. */
    private val safeLogForms = listOf(
        Regex("""[A-Z][A-Z0-9_]*|(DebugLogger\.)?Category\.\w+|\d+"""), // constants, literal numbers
        Regex("""[\w?!.\[\]]*(\.size|\.length|Count)"""), // counts
        Regex("""[\w?!.\[\]]*(::class\.simpleName|\.javaClass\??\.simpleName)"""), // a class name, never its message
        Regex("""[\w?!.\[\]]*(\.id|(?<!media)(?<!parent)Id)"""), // ids
        Regex("""[\w?!.\[\]]*(Ms|Seconds)(\(\))?"""), // times
        Regex("""([\w?!.]*\.)?(is|has)[A-Z]\w*|[\w?!.]+ [!=]= null"""), // booleans
        Regex("""[\w?!.]*\.(packageName|uid)"""), // which app is connected (Android Auto), not who
    )

    private val cleanedLogValue = Regex("""^(UrlSanitizer\.(redact|address|host)|([\w.]+\.)?\w+ForLog)\(""")

    /** By form, or the whole value is one call to UrlSanitizer or a *ForLog helper. */
    private fun isSafeLogValue(v: String): Boolean {
        if (safeLogForms.any { it.matches(v) }) return true
        val m = cleanedLogValue.find(v) ?: return false
        var depth = 0
        for (k in m.range.last until v.length) {
            if (v[k] == '(') depth++ else if (v[k] == ')' && --depth == 0) return k == v.length - 1
        }
        return false
    }

    /** "File.kt: value" safe only there, and why. A new log value goes here only with a reason a reviewer can check. */
    private val safeLogValues = mapOf(
        "DebugLogger.kt: category.label" to "a Category enum label",
        "DebugLogger.kt: redacted" to "the message after UrlSanitizer.redact, as written to the file",
        "DebugLogger.kt: stack" to "crashStack: stackForLog (classes and frames, no message, airg), through UrlSanitizer.redact",
        "TimeShiftBuffer.kt: message" to "the log(message) helper; its callers are scanned as log calls",
        "TimeShiftBuffer.kt: e.reason" to "GiveUp/NotBufferable: only our own texts, or an exception class name",
        "VLCPlayerWrapper.kt: event.reason" to "TimeShiftBuffer.Event.Direct: our own texts or an exception class name",
        "VLCPlayerWrapper.kt: reason" to "retryOrFail/playDirect/retryConnection: callers pass our own texts or event.reason",
        "VLCPlayerWrapper.kt: what" to "PlayerThread.run: callers pass literals (capture, close capture, command)",
        "AccountManager.kt: what" to "changeSaved: callers pass literals",
        "AudioPlaybackService.kt: what" to "tellCarAccountGone: callers pass \"book\" or \"episode\"",
        "AudioPlaybackService.kt: label" to "prefetchMusicList: callers pass \"playlist\" or \"album\"",
        "ESPNScoreService.kt: scoreLogLine" to "built two lines above from counts only",
        "AccountManager.kt: track.title" to "a song title (hjae)",
        "AccountManager.kt: track.artist" to "a song artist (hjae)",
        "DownloadWorker.kt: track.title" to "a song title (hjae)",
        "AudioPlaybackService.kt: track.title" to "a song title (hjae)",
        "VLCPlayerWrapper.kt: source.currentTrack.title" to "a song title (hjae)",
        "VLCPlayerWrapper.kt: source.bookTitle" to "an audiobook title, from the server like a song title (hjae)",
        "SXMMetadataService.kt: source.serialName" to "SXMMetadataSource enum constant",
        "SXMMetadataService.kt: newSource.serialName" to "SXMMetadataSource enum constant",
        "XMPlaylistApi.kt: deeplink" to "an SXM station id from the public station list, not a user's",
        "StellarTunerLogApi.kt: response.code" to "an HTTP status code",
        "XMPlaylistApi.kt: response.code" to "an HTTP status code",
        "CastManager.kt: error" to "a Cast status code (Int)",
        "DownloadWorker.kt: byStatus" to "a map of download status enum to count",
        "DownloadWorker.kt: result" to "a WorkManager Result: success, retry or failure",
        "AudioPlaybackService.kt: settings.carResume" to "CarResume enum",
        "AudioPlaybackService.kt: intent?.action" to "an intent action: ours or the system's media button",
        "AudioPlaybackService.kt: customCommand.customAction" to "our own custom command names",
        "AudioPlaybackService.kt: controller.controllerVersion" to "a Media3 library version number",
        "AudioPlaybackService.kt: if (plan.episodeId == null) \"book\" else \"episode\"" to "one of two literals",
        "AudioPlaybackService.kt: cached?.size ?: \"uncached\"" to "a count or a literal",
        "VLCPlayerWrapper.kt: event" to "TerminalEvent enum",
        "VLCPlayerWrapper.kt: action" to "TerminalAction enum",
        "VLCPlayerWrapper.kt: plan" to "TimeShiftPolicy.ResumePlan: objects, or Reopen(heardAtMs)",
        "VLCPlayerWrapper.kt: fired" to "SleepTimer: Off, Countdown(ms, minutes) or EndOfChapter(seconds)",
        "VLCSessionPlayer.kt: currentPlaybackState" to "a Media3 STATE_* Int",
        "VLCSessionPlayer.kt: seekCommand" to "a Media3 COMMAND_* Int",
        "VLCSessionPlayer.kt: repeatMode" to "a Media3 REPEAT_MODE_* Int",
        "AudiobookPlaybackCoordinator.kt: now.global" to "a position in seconds",
        "AudiobookDownloadQueue.kt: anyFailed" to "a boolean",
        "AudiobookDownloadManager.kt: pending" to "a count",
        "AudiobookDownloadManager.kt: result.given" to "a count",
        "AudiobookDownloadManager.kt: result.kept" to "a count",
        "DownloadWorker.kt: completed" to "a count",
        "DownloadWorker.kt: anyFailed" to "a boolean",
        "SXMMetadataService.kt: exactMatches" to "a count",
        "SXMMetadataService.kt: wordMatches" to "a count",
        "ESPNScoreService.kt: interval / 1000" to "seconds",
        "ESPNScoreService.kt: currentPollInterval / 1000" to "seconds",
        "ESPNScoreService.kt: epgMatched" to "a count",
        "TimeShiftBuffer.kt: end" to "a byte count",
        "VLCSessionPlayer.kt: currentPlayWhenReady" to "a boolean",
        "VLCSessionPlayer.kt: playWhenReady" to "a boolean",
        "VLCSessionPlayer.kt: ignoresPlay" to "a boolean",
        "VLCSessionPlayer.kt: shuffleModeEnabled" to "a boolean",
        "VLCSessionPlayer.kt: mediaItemIndex" to "an index",
        "VLCSessionPlayer.kt: playbackParameters.speed" to "a playback speed",
        "AudioPlaybackService.kt: plays" to "a boolean",
        "AudioPlaybackService.kt: fromFavorites" to "a boolean",
        "AudioPlaybackService.kt: flags" to "onStartCommand flags (Int)",
        "AudioPlaybackService.kt: page" to "a page number",
        "AudioPlaybackService.kt: pageSize" to "a page size",
        "VLCPlayerWrapper.kt: pct" to "a buffering percentage",
        "VLCPlayerWrapper.kt: readBytes" to "a byte count",
        "VLCPlayerWrapper.kt: playedAbuffers" to "a count",
        "VLCPlayerWrapper.kt: subItems" to "a count",
        "VLCPlayerWrapper.kt: playlistExpansions" to "a count",
        "VLCPlayerWrapper.kt: now - shift.pausedAtMs" to "milliseconds",
        "VLCPlayerWrapper.kt: timeSinceTeardown" to "milliseconds",
        "VLCPlayerWrapper.kt: source.index" to "an index",
        "VLCPlayerWrapper.kt: rate" to "a playback rate",
        "VLCPlayerWrapper.kt: paused" to "a boolean",
        "VLCPlayerWrapper.kt: target" to "a position in milliseconds",
        "VLCPlayerWrapper.kt: index" to "an index",
    )

    // --- isSharableStreamUrl() tests ---

    @Test
    fun `isSharableStreamUrl accepts stream schemes`() {
        for (u in listOf("http://h/x", "https://h/x", "HTTPS://h/x", "rtsp://h/x", "rtmp://h/x", "mms://h/x")) {
            assertTrue(u, UrlSanitizer.isSharableStreamUrl(u))
        }
    }

    @Test
    fun `isSharableStreamUrl rejects other schemes`() {
        for (u in listOf(
            "ftp://h/x.mp3", "smb://h/share/x.mp3", "file:///etc/passwd",
            "content://com.example/data", "javascript:alert(1)", "", "not a url at all",
        )) {
            assertFalse(u, UrlSanitizer.isSharableStreamUrl(u))
        }
    }

    // --- beads_adagio-2jx: scheme check must not depend on java.net.URI syntax ---

    @Test
    fun `isHttpUrl and isSharableStreamUrl accept URLs OkHttp and the player accept (2jx)`() {
        for (u in listOf(
            "http://h/a b.m3u8", "http://h/live|User-Agent=VLC", "https://h/a^b", "http://h/100%", "http://h/%zz",
            "http://h/a{b}[c]", "http://h/p?q=a b&x=|^", "HTTP://h/a b", "http://u:p@h:8080/a|b", "http://h/\u00e9",
        )) {
            assertTrue(u, UrlSanitizer.isHttpUrl(u))
            assertTrue(u, UrlSanitizer.isSharableStreamUrl(u))
        }
        assertTrue(UrlSanitizer.isSharableStreamUrl("rtmp://h/a b"))
        UrlSanitizer.requireHttpUrl("http://h/a b|c^d%")
    }

    @Test
    fun `sharedStreamUrl takes the one URL out of the words around it (b9s8)`() {
        for (t in listOf(
            "http://h/stream", "  http://h/stream\n", "\u00a0http://h/stream\u00a0",
            "http://h/stream My Station", "http://h/stream\nMy Station", "http://h/stream\u00a0My Station",
            "My Station http://h/stream", "Listen to this:\n\nhttp://h/stream\n\nSent from my phone",
        )) assertEquals(t.replace("\n", "\\n"), "http://h/stream", UrlSanitizer.sharedStreamUrl(t))
        for (t in listOf("http://h/live|UA=VLC", "http://h/100%", "rtmp://h/a")) assertEquals(t, UrlSanitizer.sharedStreamUrl(t))
    }

    @Test
    fun `sharedStreamUrls lists each link once, so several can be told from none (4uvu)`() {
        assertEquals(listOf("http://h/a", "rtmp://h/b"), UrlSanitizer.sharedStreamUrls("Jazz http://h/a http://h/a or rtmp://h/b"))
        assertEquals(listOf("http://h/a"), UrlSanitizer.sharedStreamUrls("Jazz http://h/a"))
        assertEquals(emptyList<String>(), UrlSanitizer.sharedStreamUrls("Jazz, no link"))
    }

    @Test
    fun `sharedStreamUrl takes the same URL shared twice, and refuses one too long to keep (PR 117)`() {
        assertEquals("http://h/a", UrlSanitizer.sharedStreamUrl("http://h/a Jazz http://h/a"))
        val longest = "http://h/" + "a".repeat(UrlSanitizer.MAX_SHARED_URL_LENGTH - 9)
        assertEquals(longest, UrlSanitizer.sharedStreamUrl(longest))
        assertNull(UrlSanitizer.sharedStreamUrl(longest + "a"))
        assertNull(UrlSanitizer.sharedStreamUrl("http://" + "a".repeat(300_000)))
    }

    @Test
    fun `sharedStreamUrl refuses an address a URL parser can't read, as iOS does (4ug1)`() {
        // A raw / ? # in the password ends the host at the user name, and the password's start is no port.
        for (t in listOf(
            "http://bob:pa/ss@h.example/x", "http://bob:pa?ss@h.example/x", "http://bob:pa#ss@h.example/x",
            "Jazz http://bob:pa/ss@h.example/x", "http://h.example:abc/x", "http://[2001:db8::1]x/y",
        )) assertNull(t, UrlSanitizer.sharedStreamUrl(t))
        for (t in listOf(
            "http://h.example/x", "http://bob:s3cret@h.example:8080/x", "http://h.example/x?mail=a@b.c",
            "http://h.example:8080/p?mail=a@b.c", "http://[2001:db8::1]:8000/x", "http://[::1]/x", "http://h.example:/x",
            "http://me@x.com:abc@h.example/x", "http://bob:12/ss@h.example/x",
        )) assertEquals(t, t, UrlSanitizer.sharedStreamUrl(t))
    }

    @Test
    fun `the longest share made of at signs is checked quickly, with few login candidates (PR 136)`() {
        val url = "http://a:" + "@".repeat(UrlSanitizer.MAX_SHARED_URL_LENGTH - 9)
        assertEquals(url, UrlSanitizer.sharedStreamUrl(url))
        val started = System.nanoTime()
        assertTrue(com.adagiostream.android.service.playlist.CustomPlaylistManager.logins(url).size <= 258)
        assertTrue(com.adagiostream.android.service.playlist.CustomPlaylistManager.loginPieces(url, withPassword = true).size < 3_000)
        assertEquals("Shared Stream", com.adagiostream.android.sharedEntryName("a", url))
        assertTrue("too slow", System.nanoTime() - started < 5_000_000_000L)
    }

    @Test
    fun `sharedStreamUrl finds nothing in text with no URL or more than one (b9s8)`() {
        for (t in listOf(
            "", "My Station", "ftp://h/x", "see ftp://h/x", "http://h/a http://h/b", "One http://h/a\nTwo https://h/b",
        )) assertNull(t, UrlSanitizer.sharedStreamUrl(t))
    }

    @Test
    fun `OkHttp accepts the same odd URLs, so M3UParser parse() can fetch them (2jx)`() {
        for (u in listOf("http://h/a b|c^d%", "http://h/p?q=a b|^%zz")) {
            assertNotNull(u, okhttp3.HttpUrl.Companion.run { u.toHttpUrlOrNull() })
        }
    }

    @Test
    fun `odd characters never smuggle in a disallowed scheme (2jx)`() {
        for (u in listOf(
            "file:///a b", "file:///etc/passwd|http://h", "content://x/a b", "intent://x#Intent;scheme=http;end",
            "javascript:alert(1)", "javascript://%0Aalert(1)", "FILE:///x", "FiLe:///x", "ftp://h/a b",
            "vlc://a b", "fd://3", "data:text/html,a b",
            // scheme hidden behind leading whitespace, control characters, or other junk
            " http://h", "\thttp://h", "\nfile:///x", "\u0000http://h", "\u0001file:///x", "\u00a0http://h",
            "x|file:///x", "|http://h", "^http://h", "%68ttp://h", "ht tp://h", "http //h", "1http://h", "+http://h",
            "\uff48ttp://h",
            // no scheme at all
            "", " ", "not a url at all", "h/a b", "//h/a", "/sdcard/a b.mp3", "://h", "a|b:c",
            // http-ish but not an authority URL, or no host
            "http:", "http:/", "http://", "http:///x", "http://?x", "http://#x", "http:h/x", "https:",
            // control character inside the URL (log/line forging, header injection)
            "http://h/a\nfile:///x", "http://h/a\u0000b", "http://h/a\rb",
        )) {
            assertFalse(u.replace("\n", "\\n"), UrlSanitizer.isHttpUrl(u))
            assertFalse(u.replace("\n", "\\n"), UrlSanitizer.isSharableStreamUrl(u))
        }
        assertFalse(runCatching { UrlSanitizer.requireHttpUrl("file:///a b"); true }.getOrDefault(false))
    }

    @Test
    fun `scheme check stays linear on very long input (2jx)`() {
        val t0 = System.nanoTime()
        for (u in listOf(
            "http://h/" + "a b|^%".repeat(500_000), "a".repeat(2_000_000), "a".repeat(2_000_000) + "://h",
            " ".repeat(2_000_000) + "http://h", "http://" + "/".repeat(2_000_000),
        )) { UrlSanitizer.isHttpUrl(u); UrlSanitizer.isSharableStreamUrl(u) }
        assertTrue("took ${(System.nanoTime() - t0) / 1_000_000}ms", (System.nanoTime() - t0) / 1_000_000 < 2_000)
    }

    @Test
    fun `redact still hides credentials in URLs with spaces pipes carets and bare percent (2jx)`() {
        for (u in listOf(
            "http://user:secret@h/a b|c^d%",
            "http://h/get.php?username=bob&password=secret&x=a b|User-Agent=VLC",
            "http://h/live/bob/secret/12 3.ts|User-Agent=VLC",
            "http://h/bob/secret/123.ts|Referer=http://x^y%",
        )) {
            val r = UrlSanitizer.redact(u)
            assertFalse(u + " -> " + r, r.contains("secret") || r.contains("bob"))
        }
    }

    // --- host(): what a custom playlist row shows under the name (q0vo) ---

    @Test
    fun `host shows only the host of an Xtream address (q0vo)`() {
        assertEquals("tv.example.com", UrlSanitizer.host("http://tv.example.com:8080/live/alice/s3cret/12345.ts"))
        assertEquals("tv.example.com", UrlSanitizer.host("http://tv.example.com:8080/get.php?username=alice&password=s3cret&type=m3u_plus"))
    }

    @Test
    fun `host drops a user name and password before the host (q0vo)`() {
        assertEquals("iptv.example.com", UrlSanitizer.host("https://alice:s3cret@iptv.example.com/playlist.m3u8"))
        assertEquals("iptv.example.com", UrlSanitizer.host("http://alice@iptv.example.com/x.ts"))
    }

    @Test
    fun `host drops scheme port path query and fragment (q0vo)`() {
        assertEquals("192.168.1.20", UrlSanitizer.host("http://192.168.1.20:8000/stream?token=s3cret#frag"))
        assertEquals("radio.example.org", UrlSanitizer.host("rtsp://radio.example.org"))
        assertEquals("[2001:db8::1]", UrlSanitizer.host("http://[2001:db8::1]:8080/x"))
    }

    @Test
    fun `host is null when there is no host or the address is unclear (q0vo)`() {
        for (u in listOf(
            null, "", "not a url", "tv.example.com/live/alice/s3cret/1.ts", "file:///sdcard/a.mp3", "http://",
            // A / in the password: the part before it looks like a host.
            "http://alice:s3/cret@tv.example.com/x",
        )) assertEquals(u.toString(), null, UrlSanitizer.host(u))
    }

    @Test
    fun `host is null when an @ after the host may end a password (q0vo)`() {
        listOf(
            "http://alice:1234/x@tv.example.com/", "http://alice:1234/x@h/", "http://alice:12?x@h", "http://alice:1#x@h",
            "http://alice:1\\x@h", "http://token/x@h",
        ).associateWith { UrlSanitizer.host(it) }.filterValues { it != null }.let { assertEquals(emptyMap<String, String?>(), it) }
    }

    @Test
    fun `host reads past an @ inside the login (q0vo)`() {
        assertEquals("host", UrlSanitizer.host("http://user@pass@host/x"))
        assertEquals("host", UrlSanitizer.host("http://alice:p%40ss@host"))
    }

    // --- cleaning by value: the saved accounts' secrets (w002.4, x2vo) ---

    @org.junit.Before @org.junit.After
    fun forgetSecrets() = UrlSanitizer.rememberSecrets(emptyList())

    @Test
    fun `a saved secret is hidden in any form, also where no pattern finds it (w002, x2vo)`() {
        UrlSanitizer.rememberSecrets(listOf("al ice", "123/s3cret", "s3?cret", "pa\"ss#1"))
        for (text in listOf(
            "http://alice:123/s3cret@h",                // w002.5: nothing after the host
            "http://h/al ice/s3?cret/123.ts",           // fy56: a space in a bare-path user name
            "http://h/al ice/pass2/123/more",           // x2vo.1
            "http://h/al%20ice/x.ts", "http://h/al+ice/x.ts",
            "note: s3?cret and \"pa\\\"ss#1\"",
            "u=al%2520ice",                               // encoded twice
        )) {
            val out = UrlSanitizer.redactLog(text)
            for (secret in listOf("al ice", "al%20ice", "al+ice", "123/s3cret", "s3?cret", "pa\"ss#1", "al%2520ice")) {
                assertFalse("'$secret' in $out", out.contains(secret))
            }
        }
        assertEquals("http://h/****/x.ts", UrlSanitizer.redactLog("http://h/al%20ice/x.ts"))
    }

    @Test
    fun `a saved secret is hidden only as a whole word, and short ones are left to the patterns (w002)`() {
        UrlSanitizer.rememberSecrets(listOf("tune", "ab", ""))
        assertEquals("tunes /****/ fortune ab", UrlSanitizer.redactLog("tunes /tune/ fortune ab"))
    }

    @Test
    fun `a saved secret with regex characters is matched as it is written (PR 112)`() {
        val secret = "a(b).*\$\\E[c]+?"
        UrlSanitizer.rememberSecrets(listOf(secret))
        assertEquals("pw ****", UrlSanitizer.redactLog("pw $secret"))
        assertEquals("pw ab.*", UrlSanitizer.redactLog("pw ab.*"))
    }

    @Test
    fun `a saved secret is hidden by value in a log only, not in what a screen or export shows (i950)`() {
        UrlSanitizer.rememberSecrets(listOf("john", "hunter22"))
        assertEquals("https://john.example/x hunter22", UrlSanitizer.redact("https://john.example/x hunter22"))
        assertEquals("https://****.example/x ****", UrlSanitizer.redactLog("https://john.example/x hunter22"))
    }

    @Test
    fun `a saved secret that is also a key word leaves the patterns their context (i950)`() {
        UrlSanitizer.rememberSecrets(listOf("live", "token", "Bearer", "user", "Basic"))
        for (text in listOf(
            "http://h/live/alice/s3cret/1.ts",
            "http://h/x?token=s3cret&a=1",
            "Authorization: Bearer s3cret",
            "Authorization: Basic s3cret",
            "user=s3cret",
            "{\"token\":\"s3cret\"}",
        )) {
            val out = UrlSanitizer.redactLog(text)
            for (secret in listOf("alice", "s3cret", "live", "token", "Bearer", "Basic", "user")) {
                assertFalse("'$secret' in $out", out.contains(secret))
            }
        }
    }

    @Test
    fun `a saved secret is hidden next to a letter where it starts or ends with a symbol, and after a JSON escape (i950)`() {
        UrlSanitizer.rememberSecrets(listOf("#abc1", "xyz9!", "hunter22", "it's<b>"))
        for (text in listOf(
            "id x#abc1 end", "id xyz9!y end",
            "\"msg\\nhunter22\"", "\"msg\\thunter22\\r\"", "\"\\u00e9hunter22\"",
            "{\"note\":\"it\\u0027s\\u003cb\\u003e\"}",
        )) {
            val out = UrlSanitizer.redactLog(text)
            for (secret in listOf("abc1", "xyz9", "hunter22", "it's", "<b>", "u0027s")) {
                assertFalse("'$secret' in $out", out.contains(secret))
            }
        }
        assertEquals("fortune22 hunter222", UrlSanitizer.redactLog("fortune22 hunter222"))
    }

    @Test
    fun `Gson's escapes of quote and angle brackets are written plainly (i950)`() {
        assertEquals("it's <b>", UrlSanitizer.redact("it\\u0027s \\u003cb\\u003e"))
    }

    @Test
    fun `a saved secret cut in half at the 65,536 limit shows neither half (i950)`() {
        UrlSanitizer.rememberSecrets(listOf("hunter2secret"))
        for (start in 65_530..65_536) {
            val text = "[k]\n".repeat(start / 4) + " ".repeat(start % 4) + "hunter2secret tail"
            assertEquals(start, text.indexOf("hunter2secret"))
            val out = UrlSanitizer.redactLog(text)
            assertTrue(out.startsWith("[k]\n[k]\n"))
            assertFalse(start.toString(), out.contains("hunt") || out.contains("cret"))
        }
    }

    @Test
    fun `a cleaner for given secrets hides them and leaves the remembered ones as they are (i950)`() {
        UrlSanitizer.rememberSecrets(listOf("kept1234"))
        val clean = UrlSanitizer.logCleaner(listOf("gone1234", "live"))
        assertEquals("a **** kept1234", clean("a gone1234 kept1234"))
        assertEquals("http://h/****/****/****/1.ts", clean("http://h/live/alice/s3cret/1.ts"))
        assertEquals("a gone1234 ****", UrlSanitizer.redactLog("a gone1234 kept1234"))
    }

    @Test
    fun `a login parameter is the one the pattern hides, and only a long value of a name that just ends in one is a secret (i950)`() {
        for (name in listOf("x_sid", "a.mac", "x-st", "sid", "password", "apikey", "access_token", "bypass", "xsid", "host", "latest", "type")) {
            val hidden = UrlSanitizer.redact("?$name=zzzz") != "?$name=zzzz"
            assertEquals(name, hidden, UrlSanitizer.isLoginParam(name))
        }
        assertTrue(UrlSanitizer.isLoginParam("x_sid") && UrlSanitizer.isLoginParam("a.mac") && UrlSanitizer.isLoginParam("x-st"))
        assertFalse(UrlSanitizer.isLoginParam("xsid") || UrlSanitizer.isLoginParam("host"))
        assertFalse(UrlSanitizer.isLoginParamValue("bypass", "true"))
        assertFalse(UrlSanitizer.isLoginParamValue("sortkey", "name"))
        assertFalse(UrlSanitizer.isLoginParamValue("hotkey", "live"))
        assertFalse(UrlSanitizer.isLoginParamValue("host", "apiKey55apiKey55"))
        assertTrue(UrlSanitizer.isLoginParamValue("apikey", "apiKey55"))
        assertTrue(UrlSanitizer.isLoginParamValue("pass", "ab12"))
        assertTrue(UrlSanitizer.isLoginParamValue("x_sid", "abcd"))
    }

    @Test
    fun `a saved secret that starts with a shorter saved one is hidden whole (PR 149 round 2)`() {
        UrlSanitizer.rememberSecrets(listOf("p@ss", "p@ss-hunter2!", "p@ss!"))
        for (text in listOf("pw=p@ss-hunter2! end", "note p@ss-hunter2! end", "note p%40ss-hunter2%21 end", "note p@ss! end", "note p%40ss%21 end")) {
            val out = UrlSanitizer.redactLog(text)
            for (part in listOf("p@ss", "p%40ss", "hunter2", "!", "%21")) assertFalse("'$part' in $out", out.contains(part))
        }
        assertEquals("note **** end", UrlSanitizer.redactLog("note p@ss-hunter2! end"))
    }

    /** The by-value pattern as it was before cc8y: a word check on every alternative. The reference for the test below. */
    private fun oneCheckPerSecret(forms: List<String>) = Regex(
        forms.joinToString("|") { form ->
            (if (form.first().isLetterOrDigit()) """(?:(?<![A-Za-z0-9])|(?<=\\[nrtbf])|(?<=\\u[0-9A-Fa-f]{4}))""" else "") +
                Regex.escape(form) + if (form.last().isLetterOrDigit()) "(?![A-Za-z0-9])" else ""
        },
    )

    /** Saved forms as [UrlSanitizer.rememberSecrets] builds them: as written, URL-encoded, JSON-escaped, longest first. */
    private fun formsOf(secrets: List<String>) = secrets.filter { it.length >= 4 }.flatMap { s ->
        val encoded = java.net.URLEncoder.encode(s, "UTF-8")
        listOf(s, encoded, encoded.replace("+", "%20"), s.replace("\\", "\\\\").replace("\"", "\\\""))
    }.distinct().sortedByDescending { it.length }

    @Test
    fun `the by-value pattern hides exactly what one check per secret hid (cc8y)`() {
        val rnd = kotlin.random.Random(149)
        val chars = "aZ09_-@!.% \\\"é/:=&"
        val keyWords = listOf("live", "token", "pass", "user", "hunter2", "1234", "p@ss", "@@@@", "ab_c")
        fun piece() = when (rnd.nextInt(3)) {
            0 -> keyWords.random(rnd)
            else -> (1..rnd.nextInt(1, 7)).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        }
        var cases = 0
        repeat(3_000) {
            val secrets = mutableListOf<String>()
            repeat(rnd.nextInt(1, 9)) {
                val base = if (secrets.isNotEmpty() && rnd.nextBoolean()) secrets.random(rnd) else ""
                secrets += when (rnd.nextInt(3)) {
                    0 -> base + piece() // longer than one already saved
                    1 -> piece() + base
                    else -> (base + piece() + piece()).let { it.take(rnd.nextInt(1, it.length + 1)) } // a prefix
                }
            }
            val forms = formsOf(secrets)
            if (forms.isEmpty()) return@repeat
            val (words, others) = forms.partition { f -> f.all { it.isLetterOrDigit() || it == '_' } }
            val texts = (1..5).map {
                (1..rnd.nextInt(1, 12)).joinToString("") {
                    when (rnd.nextInt(6)) {
                        0, 1 -> forms.random(rnd).let { f -> if (rnd.nextBoolean()) f else f.take(rnd.nextInt(1, f.length + 1)) }
                        2 -> listOf("\\n", "\\t", "\\u00e9", " ", "x", "9", "%", "\\").random(rnd)
                        else -> piece()
                    }
                }
            }
            for (list in listOf(forms, words, others).filter { it.isNotEmpty() }) {
                val old = oneCheckPerSecret(list)
                val new = UrlSanitizer.secretAlternation(list)!!
                for (text in texts) {
                    assertEquals("$list over '$text'", old.replace(text, "****"), new.replace(text, "****"))
                    cases++
                }
            }
        }
        assertTrue("only $cases cases", cases > 20_000)
    }

    @Test
    fun `200 saved forms over 2 MB clean in well under a second (cc8y)`() {
        val rnd = kotlin.random.Random(7)
        val forms = (1..200).map { i ->
            (if (i % 3 == 0) "@" else "") + (1..rnd.nextInt(6, 14)).map { "abcdefghij0123_".random(rnd) }.joinToString("") +
                if (i % 2 == 0) "!" else ""
        }.distinct().sortedByDescending { it.length }
        val pattern = UrlSanitizer.secretAlternation(forms)!!
        val text = buildString { while (length < 2_000_000) append("GET /live/alice/x?token=abc123 HTTP/1.1 \"ok\" 200\n") }
        pattern.replace(text.take(10_000), "****") // warm up
        val start = System.nanoTime()
        pattern.replace(text, "****")
        val ms = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $ms ms", ms < 3_000) // ~13.9 s before cc8y; generous for slow CI
    }
}
