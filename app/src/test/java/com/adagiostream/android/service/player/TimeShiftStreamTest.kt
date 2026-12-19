package com.adagiostream.android.service.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** beads_adagio-6ir: where a cut stream can restart, and the HLS playlists the capture follows. */
class TimeShiftStreamTest {

    private fun start(bytes: ByteArray) = frameStart(bytes, bytes.size)

    @Test
    fun `mp3 - skips the cut frame to the next whole one`() {
        val stream = mp3Frames(6)
        assertEquals(0, start(stream))
        // 128 kbps / 44.1 kHz: 417-byte frames. A window dropped mid-frame restarts at the next header.
        assertEquals(417 - 100, start(stream.copyOfRange(100, stream.size)))
    }

    @Test
    fun `mp3 - a lone sync pattern inside the payload is not a frame`() {
        val stream = mp3Frames(6).copyOfRange(100, 417 * 6)
        stream[10] = 0xFF.toByte(); stream[11] = 0xFB.toByte(); stream[12] = 0x90.toByte()
        assertEquals(317, start(stream))
    }

    @Test
    fun `aac adts - skips the cut frame and an ID3 tag`() {
        val stream = adtsFrames(6)
        assertEquals(0, start(stream))
        assertEquals(300 - 7, start(stream.copyOfRange(7, stream.size)))
        assertEquals(73, start("ID3".toByteArray() + ByteArray(70) + stream))
    }

    @Test
    fun `mpeg-ts - restarts on a packet boundary`() {
        val stream = tsPackets(8)
        assertEquals(0, start(stream))
        assertEquals(188 - 50, start(stream.copyOfRange(50, stream.size)))
    }

    @Test
    fun `ogg, flac, mp4 and text cannot be cut`() {
        for (head in listOf("OggS", "fLaC", "\u0000\u0000\u0000\u0018ftypmp42", "<html>")) {
            assertEquals(-1, start(head.toByteArray(Charsets.ISO_8859_1) + ByteArray(4_000) { (it % 100).toByte() }))
        }
        assertEquals(-1, start(ByteArray(0)))
    }

    @Test
    fun `hls media playlist`() {
        val media = parseHls(
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:10
            #EXT-X-MEDIA-SEQUENCE:41
            #EXTINF:9.6,
            /hls/41.ts?token=a
            #EXTINF:10,title
            #EXT-X-PROGRAM-DATE-TIME:2026-12-18T00:00:00Z
            42.ts
            """.trimIndent(),
        )
        assertEquals(
            HlsPlaylist.Media(41, 10_000, listOf(HlsSegment("/hls/41.ts?token=a", 9_600), HlsSegment("42.ts", 10_000)), ended = false),
            media,
        )
    }

    @Test
    fun `hls master playlist picks the default audio rendition, else the first variant`() {
        val variants = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=64000,CODECS=\"mp4a.40.2,avc1\"\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1\nhigh.m3u8\n"
        assertEquals(HlsPlaylist.Master("low.m3u8"), parseHls(variants))
        val audio = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"es\",URI=\"es.m3u8\"\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"en\",DEFAULT=YES,URI=\"en.m3u8\"\n"
        assertEquals(HlsPlaylist.Master("en.m3u8"), parseHls(variants + audio))
    }

    @Test
    fun `hls that cannot be cut or decoded alone is unsupported`() {
        val body = "#EXT-X-TARGETDURATION:5\n#EXTINF:5,\na.ts\n"
        for (tag in listOf("#EXT-X-KEY:METHOD=AES-128,URI=\"k\"", "#EXT-X-MAP:URI=\"init.mp4\"", "#EXT-X-BYTERANGE:100@0")) {
            assertEquals(tag, HlsPlaylist.Unsupported, parseHls("#EXTM3U\n$tag\n$body"))
        }
        assertEquals(HlsPlaylist.Unsupported, parseHls("#EXTM3U\n"))
        // Plain .m3u (te9): not HLS; the player resolves those before the capture sees them.
        assertEquals(HlsPlaylist.Unsupported, parseHls("#EXTM3U\n#EXTINF:-1,Station\nhttp://h/s.mp3\n"))
        assertEquals(1, (parseHls("#EXTM3U\n#EXT-X-KEY:METHOD=NONE\n$body") as HlsPlaylist.Media).segments.size)
    }

    @Test
    fun `hls capture starts three segments back and continues without gaps`() {
        fun media(first: Long, n: Int) = HlsPlaylist.Media(first, 10_000, List(n) { HlsSegment("${first + it}", 10_000) }, false)
        assertEquals(47L, hlsNextSequence(media(40, 10), next = -1))
        assertEquals(40L, hlsNextSequence(media(40, 2), next = -1))
        assertEquals(50L, hlsNextSequence(media(41, 10), next = 50))
        assertEquals(51L, hlsNextSequence(media(41, 10), next = 51)) // nothing new yet
        assertEquals(60L, hlsNextSequence(media(60, 10), next = 51)) // fell out of the playlist
        assertEquals(7L, hlsNextSequence(media(0, 10), next = 51)) // the server restarted its numbering
    }

    @Test
    fun `fixture frames are self-consistent`() {
        assertArrayEquals(mp3Frames(1), mp3Frames(2).copyOf(417))
    }
}

/** 417-byte MPEG-1 Layer III frames: 128 kbps, 44.1 kHz, no padding. */
internal fun mp3Frames(n: Int) = frames(n, 417, byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0))

/** 300-byte ADTS frames: AAC-LC, 44.1 kHz, stereo. */
internal fun adtsFrames(n: Int) = frames(
    n, 300,
    byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x50, (0x80 or (300 shr 11)).toByte(), (300 shr 3 and 0xFF).toByte(), ((300 and 7) shl 5 or 0x1F).toByte(), 0xFC.toByte()),
)

internal fun tsPackets(n: Int) = frames(n, 188, byteArrayOf(0x47, 0x01, 0x00, 0x10))

private fun frames(n: Int, size: Int, header: ByteArray) =
    ByteArray(n * size) { i -> header.getOrElse(i % size) { 0x11 } }
