package com.adagiostream.android.service.parsing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * beads_adagio-fgnl: the login-free ID of an M3U channel without a tvg-id. The shared fixtures of the spec
 * (channel-id-scheme.md, section 7), byte for byte as on iOS.
 */
class ChannelIdTest {

    private data class Fixture(val name: String, val address: String, val key: String, val id: String)

    private val fixtures = listOf(
        Fixture("BBC One", "http://example.com:8080/live/alice/s3cret/12345.ts", "example.com:8080/12345.ts", "m3u2-7154ef3cf5ff759b277311f540abbf07"),
        Fixture("BBC One", "http://example.com:8080/live/alice/n3wPass/12345.ts", "example.com:8080/12345.ts", "m3u2-7154ef3cf5ff759b277311f540abbf07"),
        Fixture("BBC One", "http://example.com:8080/alice/s3cret/12345", "example.com:8080/12345", "m3u2-b3c25bd68bee642f8f03e4d654d5c73b"),
        Fixture("Jazz FM", "http://Example.COM/get.php?username=alice&password=s3cret&stream=7", "example.com/get.php", "m3u2-479717e6cde055887d2f82a1923bbeaf"),
        Fixture("Jazz FM", "https://example.com/get.php?username=alice&password=other&stream=7", "example.com/get.php", "m3u2-479717e6cde055887d2f82a1923bbeaf"),
        Fixture("Radio X", "https://alice:s3cret@radio.example.org:8443/stream.mp3", "radio.example.org:8443/stream.mp3", "m3u2-1fefbb1ad5fee620fbe6470c298308ee"),
        Fixture("Radio X", "https://radio.example.org:8443/stream.mp3", "radio.example.org:8443/stream.mp3", "m3u2-1fefbb1ad5fee620fbe6470c298308ee"),
        Fixture("CDN News", "https://cdn.example.net/hls/tok_abc123/index.m3u8?token=XYZ&expires=1#t=0", "cdn.example.net/index.m3u8", "m3u2-74fcbfa414280a6e72ef6a7cdcea911e"),
        Fixture("Bare", "http://radio.example.org:8000", "radio.example.org:8000/", "m3u2-634a1ba32d82d47998cc05d53cb53313"),
        Fixture("Slash", "  http://radio.example.org/live/  ", "radio.example.org/", "m3u2-6852dc93618c6b66e62ddee644e57769"),
        Fixture("Ö1 Klassik", "http://ice.example.at/oe1.mp3", "ice.example.at/oe1.mp3", "m3u2-063c1dd9effa755867934363fe974caa"),
    )

    @Test
    fun `each fixture gives its key and ID (AC1)`() {
        fixtures.forEachIndexed { i, f ->
            assertEquals("key #${i + 1}", f.key, M3UParser.addressKey(f.address))
            assertEquals("id #${i + 1}", f.id, M3UParser.channelId(f.name, f.address))
        }
    }

    @Test
    fun `no key holds a login, token or path segment but the last (AC6)`() {
        fixtures.forEach { f ->
            val key = M3UParser.addressKey(f.address)
            listOf("alice", "s3cret", "n3wPass", "token", "XYZ").forEach { assertFalse("$key holds $it", key.contains(it)) }
        }
    }

    @Test
    fun `tab, CR and LF are trimmed too, and only ASCII is lower-cased`() {
        assertEquals("radio.example.org/a.mp3", M3UParser.addressKey("\t\r\nhttp://RADIO.example.org/a.mp3\n\r\t"))
        assertEquals("ÄÖ.radio.org/A.mp3", M3UParser.addressKey("http://ÄÖ.RADIO.org/A.mp3"))
    }

    @Test
    fun `the legacy ID is what the last release gave`() {
        assertEquals("c3e50abc-d4d8-36ec-8bc0-86344c6b30a0", M3UParser.legacyId("BBC One", "http://example.com:8080/live/alice/s3cret/12345.ts"))
        assertEquals("6c759b9a-e772-3f2b-a0e7-b6915ea133d8", M3UParser.legacyId("BBC One", "http://example.com:8080/live/alice/n3wPass/12345.ts"))
    }

    private val parser = M3UParser(okhttp3.OkHttpClient())

    @Test
    fun `twins keep playlist order, and each keeps its legacy ID with its own pass (fixture 12)`() {
        val channels = parser.parseContent(
            """
            #EXTM3U
            #EXTINF:-1,News
            http://example.com:8080/live/alice/p1/5.ts
            #EXTINF:-1,News
            http://example.com:8080/live/bob/p2/5.ts
            #EXTINF:-1,News
            http://example.com:8080/live/alice/p1/5.ts
            """.trimIndent(),
        )
        assertEquals(
            listOf("m3u2-b1092e8be1f0322b44e12cc0fc992757", "m3u2-b1092e8be1f0322b44e12cc0fc992757#2", "m3u2-b1092e8be1f0322b44e12cc0fc992757#3"),
            channels.map { it.id },
        )
        val first = M3UParser.legacyId("News", "http://example.com:8080/live/alice/p1/5.ts")
        assertEquals(listOf(first, M3UParser.legacyId("News", "http://example.com:8080/live/bob/p2/5.ts"), "$first#2"), channels.map { it.legacyId })
    }

    @Test
    fun `a tvg-id channel keeps its ID and has no legacy one (AC7)`() {
        val channels = parser.parseContent(
            """
            #EXTINF:-1 tvg-id="bbc1",BBC One
            http://example.com:8080/live/alice/s3cret/12345.ts
            #EXTINF:-1 tvg-id="bbc1",BBC One HD
            http://example.com:8080/live/alice/s3cret/12346.ts
            """.trimIndent(),
        )
        assertEquals(listOf("bbc1", "bbc1#2"), channels.map { it.id })
        channels.forEach { assertNull(it.legacyId) }
    }

    @Test
    fun `the name is tvg-name when not blank, as for the legacy ID`() {
        val ch = parser.parseContent(
            "#EXTINF:-1 tvg-name=\"BBC One\",Something else\nhttp://example.com:8080/live/alice/s3cret/12345.ts",
        ).single()
        assertEquals("m3u2-7154ef3cf5ff759b277311f540abbf07", ch.id)
        assertEquals("c3e50abc-d4d8-36ec-8bc0-86344c6b30a0", ch.legacyId)
    }
}
