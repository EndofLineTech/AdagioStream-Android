package com.adagiostream.android.service.player

// Stream formats the time-shift capture can store and cut (beads_adagio-6ir): MP3/MP2, AAC (ADTS),
// MPEG-TS, and HLS made of those. Anything that needs a header from its very start (Ogg, FLAC, MP4)
// can't be rolled, so it isn't buffered.

/**
 * Offset of the first byte in [buf] (of [len]) that a demuxer can start from: an MPEG-TS packet, or
 * an MP3/ADTS frame confirmed by the two headers after it. -1 = none found, i.e. not a format we can cut.
 */
internal fun frameStart(buf: ByteArray, len: Int): Int {
    fun isTs(i: Int) = i + 2 * TS_PACKET < len && (0..2).all { buf[i + it * TS_PACKET] == TS_SYNC }
    for (i in 0 until minOf(TS_PACKET, len)) if (isTs(i)) return i
    for (i in 0 until len - FRAME_HEADER) {
        val second = i + frameLength(buf, i, len)
        if (second == i || !sameStream(buf, i, second, len)) continue
        val third = second + frameLength(buf, second, len)
        if (third != second && sameStream(buf, i, third, len) && frameLength(buf, third, len) > 0) return i
    }
    return -1
}

private const val TS_PACKET = 188
private const val TS_SYNC: Byte = 0x47
private const val FRAME_HEADER = 6

/** Same sync, MPEG version and layer (the last bit only says whether a CRC follows). */
private fun sameStream(buf: ByteArray, a: Int, b: Int, len: Int) =
    b + 1 < len && buf[a] == buf[b] && (buf[a + 1].toInt() xor buf[b + 1].toInt()) and 0xFE == 0

/** Byte length of the MP3/MP2/MP1 or ADTS frame whose header is at [i]; 0 = not a header. */
private fun frameLength(buf: ByteArray, i: Int, len: Int): Int {
    if (i + FRAME_HEADER > len) return 0
    fun b(n: Int) = buf[i + n].toInt() and 0xFF
    if (b(0) != 0xFF || b(1) and 0xE0 != 0xE0) return 0
    if (b(1) and 0xF6 == 0xF0) { // ADTS: 12-bit sync, layer 00
        if (b(2) shr 2 and 0xF > 12) return 0
        return ((b(3) and 3 shl 11) or (b(4) shl 3) or (b(5) shr 5)).takeIf { it > 7 } ?: 0
    }
    val version = b(1) shr 3 and 3 // 3 = MPEG-1, 2 = MPEG-2, 0 = MPEG-2.5
    val layer = 4 - (b(1) shr 1 and 3)
    val sampleRate = MPEG_SAMPLE_RATES.getOrNull(b(2) shr 2 and 3) ?: return 0
    if (version == 1 || layer == 4) return 0
    val table = if (version == 3) layer - 1 else if (layer == 1) 3 else 4
    val bitrate = MPEG_BITRATES[table].getOrNull((b(2) shr 4) - 1) ?: return 0
    val rate = when (version) { 3 -> sampleRate; 2 -> sampleRate / 2; else -> sampleRate / 4 }
    val padding = b(2) shr 1 and 1
    return when {
        layer == 1 -> (12_000 * bitrate / rate + padding) * 4
        layer == 3 && version != 3 -> 72_000 * bitrate / rate + padding
        else -> 144_000 * bitrate / rate + padding
    }
}

private val MPEG_SAMPLE_RATES = listOf(44_100, 48_000, 32_000)

/** kbps by header index 1..14: MPEG-1 layers I, II, III, then MPEG-2/2.5 layer I and layers II/III. */
private val MPEG_BITRATES = listOf(
    listOf(32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448),
    listOf(32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384),
    listOf(32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320),
    listOf(32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256),
    listOf(8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160),
)

internal data class HlsSegment(val uri: String, val durationMs: Long)

internal sealed interface HlsPlaylist {
    /** [uri]: the playlist to follow. */
    data class Master(val uri: String) : HlsPlaylist
    data class Media(val firstSequence: Long, val targetMs: Long, val segments: List<HlsSegment>, val ended: Boolean) : HlsPlaylist

    /** Encrypted, fMP4 or byte-range segments (not playable on their own), or not HLS at all. */
    data object Unsupported : HlsPlaylist
}

/** The subset of HLS needed to store a live stream's segments back to back. URIs are unresolved. */
internal fun parseHls(text: String): HlsPlaylist {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    fun tag(name: String) = lines.firstOrNull { it.startsWith("$name:") }?.substringAfter(':')

    if (tag("#EXT-X-STREAM-INF") != null) {
        // Audio-only app: a separate audio rendition has the sound the video variants lack.
        val audio = lines.filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it && "URI=\"" in it }
        val rendition = (audio.firstOrNull { "DEFAULT=YES" in it } ?: audio.firstOrNull())?.substringAfter("URI=\"")?.substringBefore('"')
        val variant = lines.dropWhile { !it.startsWith("#EXT-X-STREAM-INF:") }.firstOrNull { !it.startsWith("#") }
        return (rendition ?: variant)?.let { HlsPlaylist.Master(it) } ?: HlsPlaylist.Unsupported
    }
    val targetSeconds = tag("#EXT-X-TARGETDURATION")?.toDoubleOrNull() ?: return HlsPlaylist.Unsupported
    val encrypted = lines.any { it.startsWith("#EXT-X-KEY:") && "METHOD=NONE" !in it }
    if (encrypted || tag("#EXT-X-MAP") != null || tag("#EXT-X-BYTERANGE") != null) return HlsPlaylist.Unsupported

    var durationMs = 0L
    val segments = mutableListOf<HlsSegment>()
    for (line in lines) {
        if (line.startsWith("#EXTINF:")) {
            durationMs = ((line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0) * 1000).toLong()
        } else if (!line.startsWith("#")) {
            segments += HlsSegment(line, durationMs)
        }
    }
    return HlsPlaylist.Media(
        firstSequence = tag("#EXT-X-MEDIA-SEQUENCE")?.toLongOrNull() ?: 0L,
        targetMs = (targetSeconds * 1000).toLong(),
        segments = segments,
        ended = "#EXT-X-ENDLIST" in lines,
    )
}

/**
 * The media sequence to fetch next, given the one after the last fetched ([next], -1 = none yet).
 * A capture starts three segments from the end, where HLS players sit, so it picks up about where
 * the listener was. After falling out of the playlist, or a server restart, it rejoins there.
 */
internal fun hlsNextSequence(media: HlsPlaylist.Media, next: Long): Long {
    val end = media.firstSequence + media.segments.size
    return if (next < 0 || next > end) maxOf(media.firstSequence, end - 3) else maxOf(media.firstSequence, next)
}
