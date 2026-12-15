package com.adagiostream.android.service.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastErrorMessageTest {

    @Test
    fun `Xtream path credentials are redacted`() {
        val msg = castErrorMessage(IllegalArgumentException("bad url http://host:8080/live/alice/s3cret/123.ts"))
        assertTrue(msg, msg.startsWith("Cast error: "))
        assertFalse(msg, msg.contains("alice"))
        assertFalse(msg, msg.contains("s3cret"))
        assertTrue(msg, msg.contains("123.ts"))
    }

    @Test
    fun `userinfo credentials are redacted`() {
        val msg = castErrorMessage(IllegalStateException("load failed: https://alice:s3cret@radio.example.com/stream"))
        assertFalse(msg, msg.contains("alice"))
        assertFalse(msg, msg.contains("s3cret"))
        assertTrue(msg, msg.contains("radio.example.com"))
    }
}
