package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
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
}
