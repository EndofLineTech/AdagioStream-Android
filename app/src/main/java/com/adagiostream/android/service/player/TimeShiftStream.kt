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

/** MPEG-TS. Its timestamps restart with the connection, so it can't be spliced. */
internal const val DEMUX_TS = "ts"

/**
 * libVLC's demuxer for the frame at [i]. Over HTTP it goes by the content type; in a pipe it has to guess,
 * which takes longer and sometimes fails.
 */
internal fun demuxFor(buf: ByteArray, i: Int) = when {
    buf[i] == TS_SYNC -> DEMUX_TS
    buf[i + 1].toInt() and 0x06 == 0 -> "m4a" // layer 0: ADTS
    else -> "mp3"
}

/**
 * No further data would make this a format we can cut, so libVLC can have the URL without waiting.
 * [contentType] and [head] are the server's, i.e. untrusted hints: refusing only means playing as before.
 */
internal fun isRefusedFormat(contentType: String?, head: ByteArray): Boolean {
    val type = contentType?.lowercase().orEmpty()
    val text = String(head, 0, minOf(head.size, 8), Charsets.ISO_8859_1)
    return REFUSED_TYPES.any { it in type } || REFUSED_MAGIC.any(text::startsWith) || text.startsWith("ftyp", 4)
}

private val REFUSED_TYPES = listOf("scpls", "dash+xml", "ogg", "opus", "flac", "mp4", "m4a", "webm", "matroska", "wav", "text/html", "json")
private val REFUSED_MAGIC = listOf("[pla", "OggS", "fLaC", "RIFF", "FLV", "<", "\u001AE")

internal const val TS_PACKET = 188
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

/** [discontinuity]: the broadcast's timestamps restart here. */
internal data class HlsSegment(val uri: String, val durationMs: Long, val discontinuity: Boolean = false)

internal sealed interface HlsPlaylist {
    /** A master playlist with one variant. [uri]: the playlist to follow. */
    data class Master(val uri: String) : HlsPlaylist
    data class Media(val firstSequence: Long, val targetMs: Long, val segments: List<HlsSegment>, val ended: Boolean) : HlsPlaylist

    /**
     * Left to libVLC: several variants (it keeps switching between them), encrypted, fMP4 or byte-range
     * segments (not playable on their own), or not HLS at all.
     */
    data object Unsupported : HlsPlaylist
}

/**
 * The subset of HLS needed to store a live stream's segments back to back. URIs are unresolved, and
 * numbers are bounded: the server is untrusted.
 */
internal fun parseHls(text: String): HlsPlaylist {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    fun tag(name: String) = lines.firstOrNull { it.startsWith("$name:") }?.substringAfter(':')

    val variants = lines.count { it.startsWith("#EXT-X-STREAM-INF:") }
    if (variants > 1) return HlsPlaylist.Unsupported
    if (variants == 1) {
        // A separate audio rendition has the sound the variant lacks.
        val audio = lines.filter { it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it && "URI=\"" in it }
        val rendition = (audio.firstOrNull { "DEFAULT=YES" in it } ?: audio.firstOrNull())?.substringAfter("URI=\"")?.substringBefore('"')
        val variant = lines.dropWhile { !it.startsWith("#EXT-X-STREAM-INF:") }.firstOrNull { !it.startsWith("#") }
        return (rendition ?: variant)?.let { HlsPlaylist.Master(it) } ?: HlsPlaylist.Unsupported
    }
    val targetSeconds = tag("#EXT-X-TARGETDURATION")?.toDoubleOrNull()?.takeIf { it > 0 && it <= MAX_SEGMENT_S } ?: return HlsPlaylist.Unsupported
    val encrypted = lines.any { it.startsWith("#EXT-X-KEY:") && "METHOD=NONE" !in it }
    if (encrypted || tag("#EXT-X-MAP") != null || tag("#EXT-X-BYTERANGE") != null) return HlsPlaylist.Unsupported

    var durationMs = 0L
    var discontinuity = false
    val segments = mutableListOf<HlsSegment>()
    for (line in lines) {
        if (line.startsWith("#EXTINF:")) {
            val seconds = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
            durationMs = (seconds * 1000).toLong().coerceIn(0, MAX_SEGMENT_S * 1000L) // NaN -> 0
        } else if (line == "#EXT-X-DISCONTINUITY") {
            discontinuity = true
        } else if (!line.startsWith("#")) {
            segments += HlsSegment(line, durationMs, discontinuity)
            discontinuity = false
        }
    }
    return HlsPlaylist.Media(
        firstSequence = tag("#EXT-X-MEDIA-SEQUENCE")?.toLongOrNull()?.coerceIn(0, 1L shl 53) ?: 0L,
        targetMs = (targetSeconds * 1000).toLong(),
        segments = segments,
        ended = "#EXT-X-ENDLIST" in lines,
    )
}

private const val MAX_SEGMENT_S = 120

/**
 * The media sequence to fetch next, given the one after the last fetched ([next], -1 = none yet).
 * A capture starts three segments from the end, where HLS players sit, and rejoins there after a server restart.
 * A playlist that ends before [next] has nothing new: one of several servers can be a little behind. It
 * counts as a restart when it is more than its own length behind, or when nothing new has come for long ([stalled]).
 * An empty one, as some servers send for a moment, says nothing.
 */
internal fun hlsNextSequence(media: HlsPlaylist.Media, next: Long, stalled: Boolean = false): Long {
    if (media.segments.isEmpty()) return next
    val end = media.firstSequence + media.segments.size
    val restarted = next - end > if (stalled) 0 else media.segments.size
    return if (next < 0 || restarted) maxOf(media.firstSequence, end - 3) else maxOf(media.firstSequence, next)
}

/** The stream's clock (PCR) in an MPEG-TS [packet]; null if it carries none. */
internal fun tsClockMs(packet: ByteArray): Long? {
    fun byte(i: Int) = packet[i].toLong() and 0xFF
    val hasClock = byte(0) == 0x47L && byte(3) and 0x20 != 0L && byte(4) > 0 && byte(5) and 0x10 != 0L
    return if (hasClock) (byte(6) shl 25 or (byte(7) shl 17) or (byte(8) shl 9) or (byte(9) shl 1) or (byte(10) shr 7)) / 90 else null
}
