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
        )) assertEquals(url, expected, defaultStreamName(url))
    }
}
