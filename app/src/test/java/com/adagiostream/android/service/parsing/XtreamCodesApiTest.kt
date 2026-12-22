package com.adagiostream.android.service.parsing

import android.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class XtreamCodesApiTest {

    private val api = XtreamCodesApi(okhttp3.OkHttpClient())

    @Test
    fun `decodeIfBase64 decodes valid base64 encoded text`() {
        val original = "Hello World"
        val encoded = Base64.encodeToString(original.toByteArray(), Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        assertEquals(original, result)
    }

    @Test
    fun `decodeIfBase64 returns original for plain text`() {
        val plainText = "Just a regular title"
        val result = api.decodeIfBase64(plainText)
        assertEquals(plainText, result)
    }

    @Test
    fun `decodeIfBase64 returns original for empty string`() {
        val result = api.decodeIfBase64("")
        assertEquals("", result)
    }

    @Test
    fun `decodeIfBase64 decodes base64 with punctuation`() {
        val original = "News at 10: Breaking!"
        val encoded = Base64.encodeToString(original.toByteArray(), Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        assertEquals(original, result)
    }

    @Test
    fun `decodeIfBase64 handles base64 with special chars that fail heuristic`() {
        // Encode something with non-printable chars — result should fall back to original
        val bytes = byteArrayOf(0x00, 0x01, 0x02, 0xFF.toByte())
        val encoded = Base64.encodeToString(bytes, Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        // Should return the original encoded string because decoded bytes aren't "printable"
        assertEquals(encoded.trim(), result)
    }

    @Test
    fun `decodeIfBase64 decodes base64 with parentheses and ampersand`() {
        val original = "Show (Live) & More"
        val encoded = Base64.encodeToString(original.toByteArray(), Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        assertEquals(original, result)
    }

    @Test
    fun `decodeIfBase64 decodes base64 with at sign and hash`() {
        val original = "user@host #channel"
        val encoded = Base64.encodeToString(original.toByteArray(), Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        assertEquals(original, result)
    }

    @Test
    fun `decodeIfBase64 decodes single word`() {
        val original = "News"
        val encoded = Base64.encodeToString(original.toByteArray(), Base64.DEFAULT)
        val result = api.decodeIfBase64(encoded.trim())
        assertEquals(original, result)
    }

    // parity-t68.31: the printable-character whitelist rejected decoded titles with " % + etc.
    private fun enc(s: String) = Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP)

    @Test
    fun `decodeIfBase64 decodes titles containing quote percent and plus`() {
        for (original in listOf("The \"Big\" Game", "100% Sports", "A+E Live", "Café – Ñandú ★")) {
            assertEquals(original, api.decodeIfBase64(enc(original)))
        }
    }

    // Only plain words whose decoded bytes are not text (bad UTF-8, control characters, line breaks) can be
    // told apart from base64. "Kids" (*'l) and "Rick" (F'$) decode to printable text and are still decoded.
    @Test
    fun `decodeIfBase64 keeps plain words that do not decode to text`() {
        for (plain in listOf("Test", "News", "abcd", "Live", "Sports", "City", "Cats", "Dad", "TV")) {
            assertEquals(plain, api.decodeIfBase64(plain))
        }
    }

    @Test
    fun `decodeIfBase64 keeps plain titles with quote percent or plus`() {
        for (plain in listOf("The \"Big\" Game", "100% Sports", "A+E")) {
            assertEquals(plain, api.decodeIfBase64(plain))
        }
    }

    @Test
    fun `decodeIfBase64 decodes line-wrapped base64`() {
        val long = "A long description that the server wraps at 76 characters, as MIME base64 encoders do by default."
        assertEquals(long, api.decodeIfBase64(Base64.encodeToString(long.toByteArray(), Base64.DEFAULT)))
        assertEquals(long, api.decodeIfBase64(Base64.encodeToString(long.toByteArray(), Base64.CRLF)))
    }

    // iOS parity: base64 without its padding is not accepted, so these stay readable.
    @Test
    fun `decodeIfBase64 keeps plain titles whose length is not a multiple of four`() {
        for (plain in listOf("WWE", "Rio", "THE")) assertEquals(plain, api.decodeIfBase64(plain))
    }

    @Test
    fun `decodeIfBase64 keeps line breaks inside an encoded description`() {
        val original = "First line.\nSecond line."
        assertEquals(original, api.decodeIfBase64(enc(original)))
    }

    // beads_adagio-4jjg: the same checks on bad short-guide data as iOS XtreamCodesAPI.parseShortEPG.
    private val nowSec = 1_800_000_000L

    private fun listing(title: String, start: Any, stop: Any, description: String? = null) =
        """{"title":"$title","start_timestamp":$start,"stop_timestamp":$stop""" +
            (description?.let { ""","description":"$it"""" } ?: "") + "}"

    private fun shortGuide(body: String): List<com.adagiostream.android.model.EPGEntry> {
        val server = mockwebserver3.MockWebServer()
        server.enqueue(mockwebserver3.MockResponse.Builder().code(200).body(body).build())
        server.start()
        try {
            val config = com.adagiostream.android.model.AccountType.XtreamCodes(
                host = server.url("/").toString().trimEnd('/'), username = "demo", password = "demo-pass",
            )
            return kotlinx.coroutines.runBlocking { api.getShortEPG(1, config, nowMs = nowSec * 1000) }
        } finally {
            server.close()
        }
    }

    private fun guide(vararg listings: String) = shortGuide("""{"epg_listings":[${listings.joinToString(",")}]}""")

    @Test
    fun `short guide keeps the first programme of a repeated start time`() {
        val entries = guide(
            listing("First", nowSec + 60, nowSec + 120),
            listing("Repeat", nowSec + 60, nowSec + 180),
        )
        assertEquals(listOf("First"), entries.map { it.title })
    }

    @Test
    fun `short guide drops future programmes longer than 48 hours but keeps a long one already on`() {
        val h = 3_600L
        val entries = guide(
            listing("OnNow", nowSec - 100 * h, nowSec + h),
            listing("Exactly48", nowSec + h, nowSec + 49 * h),
            listing("TooLong", nowSec + 2 * h, nowSec + 50 * h + 1),
        )
        assertEquals(listOf("OnNow", "Exactly48"), entries.map { it.title })
    }

    @Test
    fun `short guide drops ended programmes and ones that end before they start`() {
        val entries = guide(
            listing("Ended", nowSec - 120, nowSec),
            listing("Backwards", nowSec + 120, nowSec + 60),
            listing("Ok", nowSec + 60, nowSec + 120),
        )
        assertEquals(listOf("Ok"), entries.map { it.title })
    }

    @Test
    fun `short guide rejects timestamps outside 2000 to 2100`() {
        val entries = guide(
            listing("Millis", nowSec * 1000, (nowSec + 60) * 1000),
            listing("Year2100", nowSec, 4_102_444_800L),
            listing("Year2000", 946_684_800L, nowSec + 60),
            listing("Ok", nowSec, 4_102_444_799L),
        )
        assertEquals(listOf("Ok"), entries.map { it.title })
    }

    @Test
    fun `short guide is sorted by start and capped at 100 entries`() {
        val entries = guide(*(150 downTo 1).map { listing("Show $it", nowSec + it * 60L, nowSec + it * 60L + 60) }.toTypedArray())
        assertEquals(100, entries.size)
        assertEquals((1..100).map { "Show $it" }, entries.map { it.title })
    }

    @Test
    fun `short guide cuts titles to 200 and descriptions to 2000 characters`() {
        val entries = guide(listing("t".repeat(250), nowSec, nowSec + 60, description = "d".repeat(2_500)))
        assertEquals(200, entries.single().title.length)
        assertEquals(2_000, entries.single().description?.length)
    }

    @Test
    fun `short guide over 1 MB is no guide`() {
        val padding = " ".repeat(1_000_000)
        val ok = listing("Ok", nowSec, nowSec + 60)
        assertEquals(emptyList<String>(), shortGuide("""{"epg_listings":[$ok]}$padding""").map { it.title })
        assertEquals(listOf("Ok"), shortGuide("""{"epg_listings":[$ok]}""".padEnd(1_000_000)).map { it.title })
    }
}
