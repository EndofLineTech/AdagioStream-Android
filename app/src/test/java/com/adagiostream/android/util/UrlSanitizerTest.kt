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
        val stack = DebugLogger.crashStack(ex)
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

    /** Every line of src/main that calls a logger, as "File.kt: line". */
    private fun logLines(): List<Pair<String, String>> {
        val files = java.io.File("src/main").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("found ${files.size} files", files.size > 50)
        return files.flatMap { f ->
            f.readLines().filter { Regex("""\b(log|Log\.\w)\(""").containsMatchIn(it) }.map { f.name to it.trim() }
        }
    }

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

    @org.junit.After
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
            val out = UrlSanitizer.redact(text)
            for (secret in listOf("al ice", "al%20ice", "al+ice", "123/s3cret", "s3?cret", "pa\"ss#1", "al%2520ice")) {
                assertFalse("'$secret' in $out", out.contains(secret))
            }
        }
        assertEquals("http://h/****/x.ts", UrlSanitizer.redact("http://h/al%20ice/x.ts"))
    }

    @Test
    fun `a saved secret is hidden only as a whole word, and short ones are left to the patterns (w002)`() {
        UrlSanitizer.rememberSecrets(listOf("tune", "ab", ""))
        assertEquals("tunes /****/ fortune ab", UrlSanitizer.redact("tunes /tune/ fortune ab"))
    }

    @Test
    fun `a saved secret with regex characters is matched as it is written (PR 112)`() {
        val secret = "a(b).*\$\\E[c]+?"
        UrlSanitizer.rememberSecrets(listOf(secret))
        assertEquals("pw ****", UrlSanitizer.redact("pw $secret"))
        assertEquals("pw ab.*", UrlSanitizer.redact("pw ab.*"))
    }
}
