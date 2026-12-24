package com.adagiostream.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareReceiverNameTest {

    @Test
    fun `a shared stream is named after its host alone, never its login (tkxx)`() {
        for ((url, expected) in mapOf(
            "http://iptv.example.com:8080/live/alice/s3cret/12.ts" to "iptv.example.com",
            "http://iptv.example.com:8080/get.php?username=alice&password=s3cret&type=m3u_plus" to "iptv.example.com",
            "https://alice:s3cret@iptv.example.com/playlist.m3u8" to "iptv.example.com",
            "http://192.168.1.20:8000/stream?token=x" to "192.168.1.20",
            "http://radio.example:8000/jazz.mp3?token=s3cret#t=1" to "radio.example",
            "http://alice:s3cret@radio.example/stream#s3cret" to "radio.example",
            // A one-segment path can be a login: never a name.
            "http://radio.example/s3cret" to "radio.example",
            "http://h:8080/alice/s3cret/12" to "h",
            "http://[2001:db8::1]:8000/x" to "[2001:db8::1]",
        )) assertEquals(url, expected, defaultStreamName(url))
    }

    @Test
    fun `a shared stream without a clear host gets the plain name (tkxx)`() {
        for (url in listOf(
            "http://alice:s3/cret@radio.example",
            "http://alice:s3#cret@radio.example/x.mp3",
            "http://:8000/live/alice/s3cret/12.ts",
            "rtsp://alice:s3cret@/stream",
        )) assertEquals(url, "Shared Stream", defaultStreamName(url))
    }

    @Test
    fun `a shared stream's name starts no longer than a name may be (PR 117)`() {
        val url = "http://" + "a".repeat(5_000) + ".example/x"
        assertEquals(MAX_STREAM_NAME_LENGTH, defaultStreamName(url).length)
    }

    @Test
    fun `a typed name is kept, trimmed of spaces and newlines (l5g)`() {
        val url = "http://alice:s3cret@iptv.example.com:8080/live/12.ts?token=t0k"
        assertEquals("Jazz FM", sharedEntryName("  Jazz FM\n", url))
        assertEquals("BBC 1", sharedEntryName("BBC 1", "http://radio.example/"))
        assertEquals("BBC 1", sharedEntryName("BBC 1", "http://radio.example"))
    }

    @Test
    fun `an empty name gets the host, else the plain name, as on iOS (l5g)`() {
        for (typed in listOf(null, "", "   ", "\n\t")) {
            assertEquals("iptv.example.com", sharedEntryName(typed, "http://alice:s3cret@iptv.example.com:8080/x.ts"))
            assertEquals("Shared Stream", sharedEntryName(typed, "rtsp://alice:s3cret@/stream"))
        }
    }

    @Test
    fun `a typed name that could hold the address or login counts as no name, ignoring case (l5g)`() {
        val url = "http://alice%40home:s3%2Bcret@iptv.example.com:8080/live/12.ts?token=t0k"
        for (typed in listOf(
            "rtsp://x", "me@home", url, url.uppercase(),
            "alice%40home", "ALICE@HOME", "s3%2Bcret", "S3+CRET",
            "token=t0k", "/live/12.ts", "Jazz /LIVE/12.TS",
        )) assertEquals(typed, "iptv.example.com", sharedEntryName(typed, url))
        // Path with a space, decoded and raw.
        val spaced = "http://radio.example/my%20show"
        assertEquals("radio.example", sharedEntryName("/my show", spaced))
        assertEquals("radio.example", sharedEntryName("/my%20show", spaced))
        // A user name with no password counts too.
        assertEquals("radio.example", sharedEntryName("bob's radio", "http://bob@radio.example/"))
        assertEquals("Shared Stream", sharedEntryName("http://a", "rtsp://alice:s3cret@/stream"))
    }

    @Test
    fun `a typed name holding a login with a raw slash, query or hash in the password counts as no name (4ug1)`() {
        // A URL parser reads bob as the host and 12 as the port: the login may still be bob / 12?ss.
        for (url in listOf("http://bob:12/ss@h.example/x", "http://bob:12?ss@h.example/x", "http://bob:12#ss@h.example/x")) {
            for (typed in listOf("bob", "Bob radio", url.substring(11, 16), "bob:" + url.substring(11, 16))) {
                assertEquals("$url $typed", "Shared Stream", sharedEntryName(typed, url))
            }
        }
    }

    @Test
    fun `a login with nothing after the host, or a percent-encoded host, counts as no name (iOS x1mr)`() {
        for (url in listOf("http://bob:12/ss@h.example", "http://bob:12/ss@h%2Dx.example/x", "http://bob:12/ss@m%C3%BCnchen.de")) {
            for (typed in listOf(null, "bob", "Bob radio", "12/ss", "bob:12/ss")) {
                assertEquals("$url $typed", "Shared Stream", sharedEntryName(typed, url))
            }
            assertEquals(url, "Kitchen Radio", sharedEntryName("Kitchen Radio", url))
        }
    }

    @Test
    fun `a password with a bad escape still counts decoded (4ug1)`() {
        val url = "http://alice:s3cret%zz%2Fx@h.example/1.ts"
        for (typed in listOf("s3cret%zz/x", "s3cret%zz%2Fx")) assertEquals(typed, "h.example", sharedEntryName(typed, url))
    }

    @Test
    fun `ordinary addresses keep a typed name as before (4ug1)`() {
        for ((typed, url) in listOf(
            "Jazz" to "http://h.example/x",
            "Jazz" to "http://alice:s3cret@h.example/x",
            "Jazz" to "http://h.example/x?mail=a@b.c",
            "h.example" to "http://h.example:8080/p?mail=a@b.c",
            "h.example" to "http://h.example:8080?mail=a@b.c",
            "Jazz" to "http://[2001:db8::1]:8000/x?m=a@b.c",
            "2001:db8::1" to "http://[2001:db8::1]:8000/x",
        )) assertEquals(url, typed, sharedEntryName(typed, url))
    }

    @Test
    fun `the words around a shared link name it, trimmed and without the link (4uvu)`() {
        val url = "http://h.example/x"
        for ((text, expected) in listOf(
            "  Jazz FM  $url \n" to "Jazz FM",
            "$url Jazz FM" to "Jazz FM",
            "Listen to\nJazz FM $url\n\nnow" to "Listen to Jazz FM now",
            "Jazz $url $url" to "Jazz",
        )) assertEquals(text, expected, sharedStreamName(text, url))
    }

    @Test
    fun `a shared link with no words around it keeps the host, else the plain name (4uvu)`() {
        assertEquals("h.example", sharedStreamName("  http://h.example/x\n", "http://h.example/x"))
        assertEquals("Shared Stream", sharedStreamName("rtsp://alice:s3cret@/stream", "rtsp://alice:s3cret@/stream"))
    }

    @Test
    fun `words around a shared link never name it with a login (4uvu)`() {
        val url = "http://alice:s3cret@h.example:8080/live/12.ts?token=t0k3n9"
        for (words in listOf("alice", "S3CRET radio", "Jazz t0k3n9", "/live/12.ts", "alice:s3cret@h.example")) {
            assertEquals(words, "h.example", sharedStreamName("$words $url", url))
        }
        // Xtream: the login is in the path, and in the query of get.php.
        for (xtream in listOf("http://h.example:8080/live/alice/s3cret/12.ts", "http://h.example/get.php?username=alice&password=s3cret")) {
            for (words in listOf("alice radio", "Jazz s3cret", "Jazz s3cret!")) {
                assertEquals("$xtream $words", "h.example", sharedStreamName("$words $xtream", xtream))
            }
            assertEquals(xtream, "Jazz FM", sharedStreamName("Jazz FM $xtream", xtream))
        }
        // Another app's login in the words is hidden too, as names are elsewhere.
        val name = sharedStreamName("Jazz password=hunter2 http://h.example/x", "http://h.example/x")
        assertEquals(false, name.contains("hunter2"))
    }

    @Test
    fun `a shared name is no longer than a name may be (4uvu)`() {
        assertEquals(MAX_STREAM_NAME_LENGTH, sharedStreamName("n".repeat(5_000) + " http://h.example/x", "http://h.example/x").length)
    }
}
