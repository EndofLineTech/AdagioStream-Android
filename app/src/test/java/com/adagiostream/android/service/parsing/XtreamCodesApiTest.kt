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
    fun `decodeIfBase64 decodes line-wrapped and unpadded base64`() {
        val long = "A long description that the server wraps at 76 characters, as MIME base64 encoders do by default."
        assertEquals(long, api.decodeIfBase64(Base64.encodeToString(long.toByteArray(), Base64.DEFAULT)))
        assertEquals(long, api.decodeIfBase64(Base64.encodeToString(long.toByteArray(), Base64.CRLF)))
        for (original in listOf("Morning News", "Morning Show", "Late Movie", "100% Sports")) {
            val unpadded = Base64.encodeToString(original.toByteArray(), Base64.NO_WRAP or Base64.NO_PADDING)
            assertEquals(original, api.decodeIfBase64(unpadded))
        }
    }

    @Test
    fun `decodeIfBase64 keeps line breaks inside an encoded description`() {
        val original = "First line.\nSecond line."
        assertEquals(original, api.decodeIfBase64(enc(original)))
    }
}
