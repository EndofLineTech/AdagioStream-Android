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
}
