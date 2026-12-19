package com.adagiostream.android.service.parsing

import com.adagiostream.android.model.Channel
import com.adagiostream.android.network.fetch
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.StringReader
import java.util.UUID

class M3UParser(private val client: OkHttpClient) {

    suspend fun parse(url: String): List<Channel> = withContext(Dispatchers.IO) {
        UrlSanitizer.requireHttpUrl(url)
        val request = Request.Builder().url(url).build()
        client.fetch(request) { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code} from ${UrlSanitizer.redact(url)}")
            }
            parseContent(response.body.charStream().buffered())
        }
    }

    fun parseContent(content: String): List<Channel> =
        parseContent(BufferedReader(StringReader(content)))

    fun parseContent(reader: BufferedReader): List<Channel> {
        val channels = mutableListOf<Channel>()
        val seenIds = HashSet<String>()
        var pendingExtInf: String? = null

        reader.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() -> {
                    // Skip blank lines; keep any pending EXTINF
                }
                line.startsWith("#EXTINF:") -> {
                    // A new EXTINF replaces any previously unmatched EXTINF
                    pendingExtInf = line
                }
                line.startsWith("#") -> {
                    // Other comment / directive lines (e.g. #EXTM3U, #EXTVLCOPT) — ignore
                }
                else -> {
                    val infoLine = pendingExtInf
                    if (infoLine != null) {
                        parseExtInf(infoLine, line)?.let { ch ->
                            // beads_adagio-hid: a repeated tvg-id (or name+URL) would give two
                            // channels one id. The first keeps it (favorites/last-played saved
                            // under it still resolve); later ones get "<id>#2", "#3"…
                            // epgChannelID keeps the tvg-id, so EPG matching is unaffected.
                            val id = if (seenIds.add(ch.id)) ch.id
                                else generateSequence(2) { it + 1 }.map { "${ch.id}#$it" }.first(seenIds::add)
                            channels.add(ch.copy(id = id))
                        }
                        pendingExtInf = null
                    }
                    // URL with no preceding EXTINF — ignore
                }
            }
        }

        return channels
    }

    private fun parseExtInf(line: String, streamUrl: String): Channel? {
        if (!UrlSanitizer.isHttpUrl(streamUrl)) return null
        val name = extractDisplayName(line) ?: return null
        val tvgId = extractAttribute(line, "tvg-id")
        val tvgName = extractAttribute(line, "tvg-name")
        val tvgLogo = extractAttribute(line, "tvg-logo")
        val groupTitle = extractAttribute(line, "group-title") ?: "Uncategorized"

        val channelName = tvgName?.ifBlank { null } ?: name
        val stableId = tvgId?.ifBlank { null }
            ?: UUID.nameUUIDFromBytes("$channelName|$streamUrl".toByteArray()).toString()
        return Channel(
            id = stableId,
            name = channelName,
            streamURL = streamUrl,
            logoURL = tvgLogo?.ifBlank { null }?.takeIf { UrlSanitizer.isHttpUrl(it) },
            group = groupTitle.ifBlank { "Uncategorized" },
            epgChannelID = tvgId?.ifBlank { null },
        )
    }

    private fun extractAttribute(line: String, attr: String): String? {
        val pattern = Regex("""$attr="([^"]*)"""")
        return pattern.find(line)?.groupValues?.get(1)
    }

    private fun extractDisplayName(line: String): String? {
        val commaIndex = line.lastIndexOf(',')
        if (commaIndex == -1) return null
        val name = line.substring(commaIndex + 1).trim()
        return name.ifEmpty { null }
    }
}
