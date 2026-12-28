package com.adagiostream.android.service.player

import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** beads_adagio-ang7 (parity-6kw): the song a station sends in its stream, read as iOS does. */
class StreamTitlesTest {

    @Test
    fun `Artist - Title is split at the first separator, as iOS splitStreamTitle`() {
        assertEquals(StreamTitle("Song", "Artist"), StreamTitles.split("Artist - Song"))
        assertEquals(StreamTitle("Song - Live Mix", "Artist"), StreamTitles.split(" Artist  -  Song - Live Mix "))
        assertEquals(StreamTitle("Just a show name", null), StreamTitles.split("Just a show name"))
        assertEquals(StreamTitle("Artist-Song", null), StreamTitles.split("Artist-Song"))
        assertEquals(StreamTitle("Thunderstruck", "AC/DC"), StreamTitles.split("AC/DC - Thunderstruck"))
        assertEquals(StreamTitle("Time: 4:33 @ Home", "Me & You"), StreamTitles.split("Me & You - Time: 4:33 @ Home"))
    }

    @Test
    fun `nothing, or no title, is no stream title`() {
        assertNull(StreamTitles.split(""))
        assertNull(StreamTitles.split("   "))
        assertNull(StreamTitles.split("Artist - "))
    }

    @Test
    fun `a value that looks like an address or holds a login is never shown`() {
        assertNull(StreamTitles.split("http://radio.example.com/stream"))
        assertNull(StreamTitles.split("www.example.com"))
        assertNull(StreamTitles.split("Visit https://x.example/?token=secret"))
        assertEquals(StreamTitle("Song", null), StreamTitles.split("http://user:pass@x.example - Song"))
        assertNull(StreamTitles.split("Artist - https://x.example/live/u/p/1.ts"))
    }

    @Test
    fun `libVLC's own tags win over the now-playing text, as iOS mediaMetaDataDidChange`() {
        assertEquals(StreamTitle("Song", "Artist"), StreamTitles.fromMeta("Artist - Song", null, null, "Jazz FM", "stream"))
        assertEquals(StreamTitle("Tagged", "Tagged Artist"), StreamTitles.fromMeta("Artist - Song", "Tagged", "Tagged Artist", "Jazz FM", "stream"))
        assertEquals(StreamTitle("Song", "Tagged Artist"), StreamTitles.fromMeta("Artist - Song", "", "Tagged Artist", "Jazz FM", "stream"))
    }

    @Test
    fun `the title libVLC makes up from the station or its address is ignored`() {
        assertEquals(StreamTitle("Song", "Artist"), StreamTitles.fromMeta("Artist - Song", "Jazz FM", null, "Jazz FM", "123.ts"))
        assertEquals(StreamTitle("Song", "Artist"), StreamTitles.fromMeta("Artist - Song", "123.ts", null, "Jazz FM", "123.ts"))
        assertEquals(StreamTitle("Song", "Artist"), StreamTitles.fromMeta("Artist - Song", "fd://42", null, "Jazz FM", null))
        assertNull(StreamTitles.fromMeta(null, "http://h/live/user/pass/1.ts", null, "Jazz FM", "1.ts"))
        assertNull(StreamTitles.fromMeta(null, null, null, "Jazz FM", null))
    }

    @Test
    fun `the in-band title is the StreamTitle field, as iOS ICYFilter`() {
        fun icy(text: String) = StreamTitles.icyTitle(text.toByteArray(Charsets.UTF_8) + ByteArray(7))
        assertEquals("Artist - Song", icy("StreamTitle='Artist - Song';StreamUrl='http://x';"))
        assertEquals("Guns N' Roses - Don't Cry", icy("StreamTitle='Guns N' Roses - Don't Cry';"))
        assertEquals("Café - Été", icy("StreamTitle=\"Café - Été\";"))
        assertEquals("", icy("StreamTitle='';"))
        assertEquals("No end", icy("StreamTitle='No end"))
        assertNull(icy("StreamUrl='http://x';"))
        assertNull(icy("StreamTitle=bare;"))
        assertEquals("Café", StreamTitles.icyTitle("StreamTitle='Café';".toByteArray(Charsets.ISO_8859_1)))
    }

    /** Hands over one byte per read, so every block boundary falls on a read edge somewhere. */
    private class Trickle(bytes: ByteArray) : Source {
        private val left = Buffer().write(bytes)
        override fun read(sink: Buffer, byteCount: Long) = if (left.exhausted()) -1L else { sink.writeByte(left.readByte().toInt()); 1L }
        override fun timeout() = Timeout.NONE
        override fun close() = Unit
    }

    @Test
    fun `IcyFilter keeps the audio whole however the body is cut into reads`() {
        val long = "StreamTitle='" + "x".repeat(255 * 16 - 15) + "';"
        fun meta(text: String) = text.toByteArray().let { byteArrayOf(((it.size + 15) / 16).toByte()) + it.copyOf((it.size + 15) / 16 * 16) }
        assertEquals(255 * 16, meta(long).size - 1)
        val blocks = listOf(meta("StreamTitle='A - One';"), byteArrayOf(0), meta(long), byteArrayOf(0), meta("StreamTitle='B - Two';"))
        val audio = ByteArray(5 * 7 + 3) { it.toByte() }
        val body = audio.toList().chunked(7).flatMapIndexed { i, chunk -> chunk + (blocks.getOrNull(i)?.toList() ?: emptyList()) }.toByteArray()
        val expected = listOf("A - One", long.removePrefix("StreamTitle='").removeSuffix("';"), "B - Two")

        // One byte per read below the filter, and one asked for per read above it.
        val titles = mutableListOf<String>()
        val filter = IcyFilter(Trickle(body).buffer(), 7) { titles += it }
        val out = Buffer()
        while (filter.read(out, 1) != -1L) Unit
        assertArrayEquals(audio, out.readByteArray())
        assertEquals(expected, titles)

        // Large reads above a trickling body.
        val again = mutableListOf<String>()
        assertArrayEquals(audio, IcyFilter(Trickle(body).buffer(), 7) { again += it }.buffer().readByteArray())
        assertEquals(expected, again)
    }
}
