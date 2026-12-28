package com.adagiostream.android.service.parsing

import com.adagiostream.android.model.Channel
import com.adagiostream.android.network.HttpStatusException
import com.adagiostream.android.network.fetch
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.StringReader
import java.security.MessageDigest
import java.util.UUID

class M3UParser(private val client: OkHttpClient) {
    companion object {
        /**
         * beads_adagio-fgnl: what the ID of a channel without a tvg-id keeps of its [address]: host, port and last path
         * segment, never the scheme, a login, the query or another segment. Plain string handling, as on iOS, so both
         * give the same bytes (channel-id-scheme.md, section 1).
         */
        fun addressKey(address: String): String {
            var rest = address.trim(' ', '\t', '\r', '\n')
            rest.indexOfFirst { it == '?' || it == '#' }.let { if (it >= 0) rest = rest.substring(0, it) }
            rest = rest.substringAfter("://")
            val slash = rest.indexOf('/')
            val authority = (if (slash < 0) rest else rest.substring(0, slash)).substringAfterLast('@')
            val path = if (slash < 0) "" else rest.substring(slash)
            val host = buildString { authority.forEach { append(if (it in 'A'..'Z') it + 32 else it) } }
            return host + "/" + path.substringAfterLast('/')
        }

        /** beads_adagio-fgnl: the ID of a channel without a tvg-id, of its [name] and [addressKey]. Same on iOS. */
        fun channelId(name: String, address: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("m3u2\u0000$name\u0000${addressKey(address)}".toByteArray(Charsets.UTF_8))
            val hex = "0123456789abcdef" // not String.format, whose digits follow the locale
            return "m3u2-" + buildString(32) { digest.take(16).forEach { append(hex[(it.toInt() shr 4) and 15]).append(hex[it.toInt() and 15]) } }
        }

        /** What the release before beads_adagio-fgnl gave such a channel. Holds the login: in memory only. */
        fun legacyId(name: String, address: String): String =
            UUID.nameUUIDFromBytes("$name|$address".toByteArray()).toString()
    }

    suspend fun parse(url: String): List<Channel> = withContext(Dispatchers.IO) {
        UrlSanitizer.requireHttpUrl(url)
        val request = Request.Builder().url(url).build()
        client.fetch(request) { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            parseContent(response.body.charStream().buffered())
        }
    }

    fun parseContent(content: String): List<Channel> =
        parseContent(BufferedReader(StringReader(content)))

    fun parseContent(reader: BufferedReader): List<Channel> {
        val channels = mutableListOf<Channel>()
        val seenIds = HashSet<String>()
        val seenLegacyIds = HashSet<String>()
        var pendingExtInf: String? = null
        var pendingGroup: String? = null

        reader.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() -> {
                    // Skip blank lines; keep any pending EXTINF
                }
                line.startsWith("#EXTINF:") -> {
                    // A new EXTINF replaces any previously unmatched EXTINF
                    pendingExtInf = line
                    pendingGroup = null
                }
                line.startsWith("#EXTGRP:") -> {
                    // c56r: as iOS, the group when the EXTINF has no group-title
                    if (pendingExtInf != null) pendingGroup = line.removePrefix("#EXTGRP:").trim()
                }
                line.startsWith("#") -> {
                    // Other comment / directive lines (e.g. #EXTM3U, #EXTVLCOPT) — ignore
                }
                else -> {
                    val infoLine = pendingExtInf
                    if (infoLine != null) {
                        parseExtInf(infoLine, line, pendingGroup)?.let { ch ->
                            // beads_adagio-hid: a repeated tvg-id (or name+URL) would give two
                            // channels one id. The first keeps it (favorites/last-played saved
                            // under it still resolve); later ones get "<id>#2", "#3"…
                            // epgChannelID keeps the tvg-id, so EPG matching is unaffected.
                            // fgnl: the legacy IDs get their own pass, over the legacy list, as the last release did.
                            val legacy = unique(ch.legacyId ?: ch.id, seenLegacyIds)
                            channels.add(ch.copy(id = unique(ch.id, seenIds), legacyId = legacy.takeIf { ch.legacyId != null }))
                        }
                        pendingExtInf = null
                    }
                    // URL with no preceding EXTINF — ignore
                }
            }
        }

        return channels
    }

    private fun unique(id: String, seen: HashSet<String>): String =
        if (seen.add(id)) id else generateSequence(2) { it + 1 }.map { "$id#$it" }.first(seen::add)

    private fun parseExtInf(line: String, streamUrl: String, extGrp: String?): Channel? {
        // c56r: rtsp/rtmp/mms too, as iOS; libVLC plays them, as it does for shared streams
        if (!UrlSanitizer.isSharableStreamUrl(streamUrl)) return null
        val tvgId = extractAttribute(line, "tvg-id")
        val tvgName = extractAttribute(line, "tvg-name")
        val tvgLogo = extractAttribute(line, "tvg-logo")
        val groupTitle = extractAttribute(line, "group-title")?.ifBlank { null } ?: extGrp

        // c56r: shown name as iOS: text after the last comma, else tvg-name, else "Unknown Channel".
        val comma = line.lastIndexOf(',')
        val name = if (comma >= 0) line.substring(comma + 1).trim() else tvgName?.ifEmpty { null } ?: "Unknown Channel"
        // The ID keeps tvg-name first (as iOS idName), so saved IDs do not change.
        val channelName = tvgName?.ifBlank { null } ?: name
        val guideId = tvgId?.ifBlank { null }
        return Channel(
            id = guideId ?: channelId(channelName, streamUrl),
            legacyId = if (guideId == null) legacyId(channelName, streamUrl) else null,
            name = name,
            keyName = channelName.takeIf { it != name },
            streamURL = streamUrl,
            logoURL = tvgLogo?.ifBlank { null }?.takeIf { UrlSanitizer.isHttpUrl(it) },
            group = groupTitle?.ifBlank { null } ?: "Uncategorized",
            epgChannelID = tvgId?.ifBlank { null },
        )
    }

    private fun extractAttribute(line: String, attr: String): String? {
        val pattern = Regex("""$attr="([^"]*)"""")
        return pattern.find(line)?.groupValues?.get(1)
    }
}
