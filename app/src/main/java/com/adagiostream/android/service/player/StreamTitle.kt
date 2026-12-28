package com.adagiostream.android.service.player

import com.adagiostream.android.util.UrlSanitizer
import okio.Buffer
import okio.BufferedSource
import okio.Source
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * The song an internet radio station sends inside its stream (beads_adagio-ang7, parity-6kw): iOS's
 * streamTitle / streamArtist. Shown after SiriusXM and scores, before the guide.
 */
data class StreamTitle(val title: String, val artist: String?)

/** As iOS AudioPlayerService+VLCDelegate and LiveStreamFormat. */
internal object StreamTitles {

    /** ICY streams typically send "Artist - Title" (iOS splitStreamTitle). */
    fun split(text: String): StreamTitle? {
        val (title, artist) = splitRaw(text)
        return make(title, artist)
    }

    /**
     * What libVLC reports for its media (iOS mediaMetaDataDidChange): its own tags win over the now-playing
     * text, except the title it makes up from the station's name or address.
     */
    fun fromMeta(nowPlaying: String?, title: String?, artist: String?, channelName: String?, fileName: String?): StreamTitle? {
        var (t, a) = nowPlaying?.let(::splitRaw) ?: (null to null)
        if (!title.isNullOrEmpty() && title != channelName && title != fileName && !title.startsWith("fd://")) t = title
        if (!artist.isNullOrEmpty()) a = artist
        return make(t, a)
    }

    /** `StreamTitle='Artist - Song';StreamUrl='…';` → `Artist - Song` (iOS ICYFilter.streamTitle). */
    fun icyTitle(bytes: ByteArray): String? {
        val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
        val text = decode(bytes.copyOf(end))
        val start = text.indexOf("StreamTitle=").takeIf { it >= 0 } ?: return null
        val value = text.substring(start + "StreamTitle=".length)
        val quote = value.firstOrNull()?.takeIf { it == '\'' || it == '"' } ?: return null
        val body = value.substring(1)
        // Titles may hold the quote themselves, so end at quote + semicolon.
        val stop = body.indexOf("$quote;").takeIf { it >= 0 } ?: body.lastIndexOf(quote).takeIf { it >= 0 } ?: body.length
        return body.substring(0, stop)
    }

    private fun splitRaw(text: String): Pair<String?, String?> {
        if (text.isEmpty()) return null to null
        val parts = text.split(" - ")
        if (parts.size < 2) return text to null
        return parts.drop(1).joinToString(" - ").trim() to parts[0].trim()
    }

    /**
     * Some stations put their web address, or a login, in the title: never shown. Beyond iOS, which shows
     * whatever comes, as do blank parts.
     */
    private fun shown(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() && !it.contains("://") && !it.startsWith("www.", ignoreCase = true) && UrlSanitizer.redact(it) == it }

    private fun make(title: String?, artist: String?): StreamTitle? = shown(title)?.let { StreamTitle(it, shown(artist)) }

    private fun decode(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charsets.ISO_8859_1)
    }
}

/**
 * Takes the in-band titles out of an Icecast/Shoutcast body, as iOS ICYFilter: after every [interval] bytes of
 * audio comes a length byte (×16) and that much text. Reads only audio; [onTitle] gets each StreamTitle.
 */
internal class IcyFilter(
    private val upstream: BufferedSource,
    private val interval: Int,
    private val onTitle: (String) -> Unit,
) : Source by upstream {
    private var audioLeft = interval

    override fun read(sink: Buffer, byteCount: Long): Long {
        while (audioLeft == 0) {
            if (!upstream.request(1)) return -1
            val text = upstream.readByteArray((upstream.readByte().toLong() and 0xFF) * 16)
            if (text.isNotEmpty()) StreamTitles.icyTitle(text)?.let(onTitle)
            audioLeft = interval
        }
        val n = upstream.read(sink, minOf(byteCount, audioLeft.toLong()))
        if (n > 0) audioLeft -= n.toInt()
        return n
    }
}
