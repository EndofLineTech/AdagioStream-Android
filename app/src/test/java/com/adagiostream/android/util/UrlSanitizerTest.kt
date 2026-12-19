package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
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
            "https://news.example.com/2024/01/15-headlines.mp3",
            "http://h/a/b/123.ts/more",
            "http://h/a/b/123.ts.gz",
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
    fun `isSharedStreamUrlText rejects a URL followed by more text (2jx)`() {
        for (t in listOf(
            "http://h/stream My Station", "http://h/stream\nMy Station", "http://h/stream\u00a0My Station",
            "My Station http://h/stream", "http://h/a\tb",
        )) assertFalse(t.replace("\n", "\\n"), UrlSanitizer.isSharedStreamUrlText(t))
    }

    @Test
    fun `isSharedStreamUrlText accepts a clean URL, trimmed or odd (2jx)`() {
        for (t in listOf("http://h/stream", "  http://h/stream\n", "\u00a0http://h/stream\u00a0", "http://h/live|UA=VLC", "http://h/100%", "rtmp://h/a")) {
            assertTrue(t, UrlSanitizer.isSharedStreamUrlText(t))
        }
        assertFalse(UrlSanitizer.isSharedStreamUrlText("ftp://h/x"))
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
}
