package com.adagiostream.android.service.parsing

import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class M3UParserTest {

    private lateinit var parser: M3UParser

    @Before
    fun setUp() {
        // OkHttpClient is only used by parse(url), not parseContent() — safe to pass any instance
        parser = M3UParser(okhttp3.OkHttpClient())
    }

    @Test
    fun `parseContent returns channels from minimal M3U`() {
        val channels = parser.parseContent(TestFixtures.MINIMAL_M3U)
        assertEquals(1, channels.size)
        assertEquals("Test Channel", channels[0].name)
        assertEquals("http://example.com/stream1", channels[0].streamURL)
    }

    @Test
    fun `parseContent extracts tvg-id attribute`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals("ch1", channels[0].epgChannelID)
        assertEquals("ch2", channels[1].epgChannelID)
    }

    @Test
    fun `parseContent names a channel from the text after the comma, not tvg-name (c56r)`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals("Channel 1", channels[0].name)
        assertEquals("Channel 2", channels[1].name)
    }

    @Test
    fun `parseContent extracts tvg-logo`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals("http://logo.com/1.png", channels[0].logoURL)
    }

    @Test
    fun `parseContent extracts group-title`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals("News", channels[0].group)
        assertEquals("Sports", channels[1].group)
    }

    @Test
    fun `parseContent returns empty list for empty M3U`() {
        val channels = parser.parseContent(TestFixtures.EMPTY_M3U)
        assertTrue(channels.isEmpty())
    }

    @Test
    fun `parseContent works without EXTM3U header`() {
        val channels = parser.parseContent(TestFixtures.NO_HEADER_M3U)
        assertEquals(1, channels.size)
        assertEquals("No Header Channel", channels[0].name)
    }

    @Test
    fun `parseContent skips entry without stream URL`() {
        val channels = parser.parseContent(TestFixtures.MISSING_URL_M3U)
        assertTrue(channels.isEmpty())
    }

    @Test
    fun `parseContent uses Uncategorized for missing group-title`() {
        val channels = parser.parseContent(TestFixtures.MINIMAL_M3U)
        assertEquals("Uncategorized", channels[0].group)
    }

    @Test
    fun `parseContent uses Uncategorized for blank group-title`() {
        val channels = parser.parseContent(TestFixtures.BLANK_ATTRIBUTES_M3U)
        assertEquals("Uncategorized", channels[0].group)
    }

    @Test
    fun `parseContent uses display name when tvg-name is blank`() {
        val channels = parser.parseContent(TestFixtures.BLANK_ATTRIBUTES_M3U)
        assertEquals("Fallback Name", channels[0].name)
    }

    @Test
    fun `parseContent sets null for blank tvg-id`() {
        val channels = parser.parseContent(TestFixtures.BLANK_ATTRIBUTES_M3U)
        assertNull(channels[0].epgChannelID)
    }

    @Test
    fun `parseContent sets null for blank tvg-logo`() {
        val channels = parser.parseContent(TestFixtures.BLANK_ATTRIBUTES_M3U)
        assertNull(channels[0].logoURL)
    }

    @Test
    fun `parseContent generates unique IDs`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals(2, channels.size)
        assertTrue("IDs should be unique", channels[0].id != channels[1].id)
    }

    @Test
    fun `parseContent disambiguates duplicate tvg-ids, keeping the tvg-id for EPG (beads_adagio-hid)`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="news.us" tvg-name="News East",News East
            http://example.com/east
            #EXTINF:-1 tvg-id="news.us" tvg-name="News West",News West
            http://example.com/west
        """.trimIndent()
        val channels = parser.parseContent(m3u)
        assertEquals(2, channels.size)
        // First keeps the tvg-id, so favorites/last-played saved under it still resolve.
        assertEquals("news.us", channels[0].id)
        assertTrue("duplicate tvg-id must get its own id", channels[0].id != channels[1].id)
        // EPG still matches both by tvg-id.
        assertEquals("news.us", channels[0].epgChannelID)
        assertEquals("news.us", channels[1].epgChannelID)
        // Stable across reloads (persisted ids must not drift).
        assertEquals(channels.map { it.id }, parser.parseContent(m3u).map { it.id })
    }

    @Test
    fun `parseContent gives a third duplicate tvg-id its own suffix (beads_adagio-hid)`() {
        val m3u = (1..3).joinToString("\n", prefix = "#EXTM3U\n") {
            "#EXTINF:-1 tvg-id=\"foo\",Foo $it\nhttp://example.com/$it"
        }
        assertEquals(listOf("foo", "foo#2", "foo#3"), parser.parseContent(m3u).map { it.id })
    }

    @Test
    fun `parseContent keeps ids unique when a literal foo#2 tvg-id collides with a suffix (beads_adagio-hid)`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="foo#2",Literal
            http://example.com/literal
            #EXTINF:-1 tvg-id="foo",Foo A
            http://example.com/a
            #EXTINF:-1 tvg-id="foo",Foo B
            http://example.com/b
            #EXTINF:-1 tvg-id="foo#2",Literal again
            http://example.com/literal2
        """.trimIndent()
        val ids = parser.parseContent(m3u).map { it.id }
        assertEquals(4, ids.size)
        assertEquals("ids must stay unique: $ids", ids.size, ids.toSet().size)
        assertEquals("foo#2", ids[0])
        assertEquals("foo", ids[1])
    }

    @Test
    fun `parseContent handles multiple channels`() {
        val channels = parser.parseContent(TestFixtures.FULL_ATTRIBUTES_M3U)
        assertEquals(2, channels.size)
    }

    @Test
    fun `parseContent handles extra blank lines between entries`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1,Channel A

            http://example.com/a

            #EXTINF:-1,Channel B
            http://example.com/b
        """.trimIndent()
        val channels = parser.parseContent(m3u)
        assertEquals(2, channels.size)
    }

    @Test
    fun `parseContent handles comment lines between EXTINF and URL`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1,Channel A
            #EXTVLCOPT:some-option
            http://example.com/a
        """.trimIndent()
        val channels = parser.parseContent(m3u)
        assertEquals(1, channels.size)
        assertEquals("http://example.com/a", channels[0].streamURL)
    }

    @Test
    fun `parseContent returns empty for completely empty input`() {
        val channels = parser.parseContent("")
        assertTrue(channels.isEmpty())
    }

    @Test
    fun `parseContent BufferedReader overload streams large playlist without loading whole file`() {
        // Generate a ~1.5 MB M3U and stream it through the new BufferedReader path.
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        val target = 1_500_000
        var i = 0
        while (sb.length < target) {
            sb.append(
                "#EXTINF:-1 tvg-id=\"ch$i\" tvg-name=\"Channel $i\" " +
                    "tvg-logo=\"http://logos.example.com/${i % 100}.png\" " +
                    "group-title=\"Group ${i % 50}\",Channel $i\n",
            )
            sb.append("http://stream.example.com/live/$i.ts\n")
            i++
        }
        val reader = java.io.BufferedReader(java.io.StringReader(sb.toString()))

        val channels = parser.parseContent(reader)

        assertTrue("Should parse many channels", channels.size > 1000)
        assertEquals("Channel 0", channels[0].name)
        assertEquals("http://stream.example.com/live/0.ts", channels[0].streamURL)
        assertEquals("Group 0", channels[0].group)
    }

    @Test
    fun `parseContent BufferedReader handles EXTINF with no following URL`() {
        // An orphan EXTINF at end-of-file should not crash.
        val m3u = """
            #EXTM3U
            #EXTINF:-1,First
            http://example.com/first
            #EXTINF:-1,Orphan
        """.trimIndent()
        val channels = parser.parseContent(java.io.BufferedReader(java.io.StringReader(m3u)))
        assertEquals(1, channels.size)
        assertEquals("First", channels[0].name)
    }

    @Test
    fun `parseContent keeps channels whose URL has a space, pipe, caret or bare percent (beads_adagio-2jx)`() {
        val urls = listOf(
            "http://h/a b/live.m3u8", "http://h/live.ts|User-Agent=VLC&Referer=http://x", "http://h/a^b", "http://h/100%",
        )
        val m3u = urls.mapIndexed { i, u -> "#EXTINF:-1 tvg-logo=\"http://h/l o.png\",Ch$i\n$u" }
            .joinToString("\n", prefix = "#EXTM3U\n")
        val channels = parser.parseContent(m3u)
        assertEquals(urls, channels.map { it.streamURL })
        assertEquals("http://h/l o.png", channels[0].logoURL)
    }

    @Test
    fun `parseContent still drops file, content and scheme-less entries (beads_adagio-2jx)`() {
        val m3u = "#EXTINF:-1,A\nfile:///a b\n#EXTINF:-1,B\ncontent://x/a b\n#EXTINF:-1,C\n/sdcard/a b.mp3\n" +
            "#EXTINF:-1 tvg-logo=\"file:///x y\",D\nhttp://h/d\n"
        val channels = parser.parseContent(m3u)
        assertEquals(listOf("D"), channels.map { it.name })
        assertNull(channels[0].logoURL)
    }

    // c56r (parity-ycv, parity-gzi): cases ported from iOS M3UParserTests.

    @Test
    fun `display name is the comma text even with a tvg-name (c56r)`() {
        val channels = parser.parseContent("#EXTINF:-1 tvg-name=\"BBC1.uk\",  BBC One HD \nhttp://tv.example.com/live/u/p/1.ts")
        assertEquals("BBC One HD", channels.single().name)
    }

    @Test
    fun `EXTINF with no comma is kept and named from tvg-name, else Unknown Channel (c56r)`() {
        val m3u = "#EXTM3U\n#EXTINF:-1 tvg-name=\"Fallback Name\"\nhttp://h/1\n#EXTINF:-1\nhttp://h/2"
        assertEquals(listOf("Fallback Name", "Unknown Channel"), parser.parseContent(m3u).map { it.name })
    }

    @Test
    fun `EXTGRP is the group when group-title is missing (c56r)`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="ch1",Station One
            #EXTGRP:Radio
            http://stream.example.com/1
            #EXTINF:-1 tvg-id="ch2" group-title="Music",Station Two
            #EXTGRP:Radio
            http://stream.example.com/2
            #EXTINF:-1 tvg-id="ch3" group-title="",Station Three
            #EXTGRP: Talk
            http://stream.example.com/3
            #EXTINF:-1 tvg-id="ch4",Station Four
            http://stream.example.com/4
        """.trimIndent()
        assertEquals(listOf("Radio", "Music", "Talk", "Uncategorized"), parser.parseContent(m3u).map { it.group })
    }

    @Test
    fun `rtsp, rtmp and mms streams are kept, ftp is not (c56r)`() {
        val m3u = "#EXTM3U\n#EXTINF:-1,A\nrtsp://h/3\n#EXTINF:-1,B\nRTMP://h/1\n#EXTINF:-1,C\nmms://h/2\n#EXTINF:-1,D\nftp://h/4"
        assertEquals(listOf("A", "B", "C"), parser.parseContent(m3u).map { it.name })
    }

    /** IDs (favourites, custom playlists, startup stream) stay as the release before c56r gave them: tvg-name first. */
    @Test
    fun `channel IDs do not change with the new display name (c56r)`() {
        val m3u = """
            #EXTM3U
            #EXTINF:-1 tvg-name="BBC1.uk",BBC One HD
            http://tv.example.com/live/u/p/1.ts
            #EXTINF:-1 tvg-id="",Beta
            http://tv.example.com/live/u/p/2.ts
            #EXTINF:-1 tvg-id="espn" tvg-name="ESPN.us",ESPN
            http://tv.example.com/live/u/p/3.ts
        """.trimIndent()
        val channels = parser.parseContent(m3u)
        assertEquals(
            listOf("m3u2-b8ab0721d3ec1da7339b53d1ad3b70e5", "m3u2-1f5039ed020f7e5f08703fd07f8fdeae", "espn"),
            channels.map { it.id },
        )
        assertEquals(M3UParser.legacyId("BBC1.uk", "http://tv.example.com/live/u/p/1.ts"), channels[0].legacyId)
        assertEquals(listOf("BBC One HD", "Beta", "ESPN"), channels.map { it.name })
    }

    /** Same vectors as iOS testOldIDsWithoutTvgIDMatchAndroid / testOldIDMatchesTheSharedTestVector. */
    @Test
    fun `IDs match the iOS test vectors (c56r)`() {
        val m3u = "#EXTM3U\n#EXTINF:-1 tvg-name=\"Alpha HD\",Alpha\nhttp://tv.example.com/live/alice/sesame/1.ts\n" +
            "#EXTINF:-1 tvg-id=\"\",Beta\nhttp://tv.example.com/live/alice/sesame/2.ts"
        val channels = parser.parseContent(m3u)
        assertEquals(listOf("33e3be96-f039-3963-a10e-bd50ec74d245", "2fc5c77c-c623-3771-bc25-fab49968ec0d"), channels.map { it.legacyId })
        assertEquals(listOf("m3u2-9c97f95779c8e0154fc7af462fabb2fa", "m3u2-1f5039ed020f7e5f08703fd07f8fdeae"), channels.map { it.id })
        assertEquals(listOf("Alpha", "Beta"), channels.map { it.name })
        val shared = parser.parseContent("#EXTINF:-1 tvg-name=\" \",Radio One\nhttp://example.com/live/1.ts")
        assertEquals("e6bef2a8-a143-30bf-8fe3-626ff1d65062", shared.single().legacyId)
    }
}
