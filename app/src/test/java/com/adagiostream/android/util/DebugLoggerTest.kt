package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DebugLoggerTest {

    @Test
    fun `shareableLogFile is a redacted copy and leaves the source untouched`() {
        val context = RuntimeEnvironment.getApplication()
        DebugLogger.init(context)
        // Raw lines as an older build (pre-redactor-fix) could have written them.
        val raw = "open http://h:8080/alice/SECRET/123.\n" +
            "cam rtsp://bob:p@ss@cam.example/s\n" +
            "hdr Authorization: Bearer tok999\n"
        val source = File(context.filesDir, "adagiostream-debug.log").apply { writeText(raw) }

        val shared = DebugLogger.shareableLogFile()

        assertNotNull(shared)
        assertEquals("adagiostream-debug-share.log", shared!!.name)
        val text = shared.readText()
        for (secret in listOf("alice", "SECRET", "bob", "p@ss", "tok999")) {
            assertFalse("leaked '$secret' in: $text", text.contains(secret))
        }
        assertTrue(text.contains("h:8080/****/****/123."))
        assertEquals(raw, source.readText())
    }

    @Test
    fun `a crash is handed on without the login in its messages (hgd)`() {
        val cause = IllegalStateException("http://h/live/alice/s3cret/1.ts")
        val crash = RuntimeException("load http://h/x?token=tok999", cause)

        val safe = DebugLogger.withoutLogins(crash)

        val text = java.io.StringWriter().also { safe.printStackTrace(java.io.PrintWriter(it)) }.toString()
        for (secret in listOf("alice", "s3cret", "tok999")) assertFalse(text, text.contains(secret))
        assertTrue(text, text.contains("java.lang.IllegalStateException: http://h/live/****/****/1.ts"))
        assertEquals(crash.stackTrace.toList(), safe.stackTrace.toList())
        assertEquals(cause.stackTrace.toList(), safe.cause!!.stackTrace.toList())

        val harmless = RuntimeException("boom")
        assertTrue(DebugLogger.withoutLogins(harmless) === harmless)
    }
}
