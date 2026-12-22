package com.adagiostream.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ShareReceiverNameTest {

    @Test
    fun `a shared stream is named after its last path segment, else its host, never its login (fy56)`() {
        for ((url, expected) in mapOf(
            "http://radio.example:8000/jazz.mp3?token=s3cret#t=1" to "jazz.mp3",
            "http://radio.example/live/" to "live",
            "http://alice:s3cret@radio.example:8000" to "radio.example:8000",
            "http://alice:s3cret@radio.example/stream#s3cret" to "stream",
            "http://radio.example#s3cret" to "radio.example",
            "http://alice:s3/cret@radio.example" to "Shared Stream",
            "http://alice:s3#cret@radio.example/x.mp3" to "Shared Stream",
            // Only one path segment or a media file is a name; anything the cleaner would change falls back to the host.
            "http://h:8080/alice/s3cret" to "h:8080",
            "http://h:8080/live/alice/s3cret/12.ts" to "12.ts",
            "http://h/stream;jsessionid=s3cret" to "h",
            "http://h/stream%3Ftoken%3Ds3cret" to "h",
        )) assertEquals(url, expected, defaultStreamName(url))
    }
}
