package com.adagiostream.android.service.parsing

import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.network.HttpStatusException
import com.adagiostream.android.network.fetch
import com.adagiostream.android.util.DateUtils
import com.adagiostream.android.util.UrlSanitizer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.Reader
import java.io.StringReader

class EPGParser(private val client: OkHttpClient) {

    /** Throws on an HTTP error; the caller keeps its last good guide. */
    suspend fun parse(url: String): Map<String, List<EPGEntry>> {
        UrlSanitizer.requireHttpUrl(url)
        val request = Request.Builder().url(url).build()
        return client.fetch(request) { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            parseContent(response.body.charStream())
        }
    }

    fun parseContent(xml: String): Map<String, List<EPGEntry>> = parseContent(StringReader(xml))

    fun parseContent(reader: Reader): Map<String, List<EPGEntry>> {
        val entries = mutableListOf<EPGEntry>()
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(reader)

        var channelId: String? = null
        var startStr: String? = null
        var stopStr: String? = null
        var title: String? = null
        var description: String? = null
        var inTitle = false
        var inDesc = false

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    when (parser.name) {
                        "programme" -> {
                            channelId = parser.getAttributeValue(null, "channel")
                            startStr = parser.getAttributeValue(null, "start")
                            stopStr = parser.getAttributeValue(null, "stop")
                            title = null
                            description = null
                        }
                        "title" -> inTitle = true
                        "desc" -> inDesc = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inTitle) title = parser.text
                    if (inDesc) description = parser.text
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "programme" -> {
                            if (channelId != null && startStr != null && stopStr != null && title != null) {
                                val start = DateUtils.parseXmltvDate(startStr)
                                val stop = DateUtils.parseXmltvDate(stopStr)
                                if (start > 0 && stop > 0) {
                                    entries.add(
                                        EPGEntry(
                                            channelID = channelId,
                                            title = title,
                                            description = description,
                                            start = start,
                                            end = stop,
                                        )
                                    )
                                }
                            }
                        }
                        "title" -> inTitle = false
                        "desc" -> inDesc = false
                    }
                }
            }
            eventType = parser.next()
        }

        return entries.groupBy { it.channelID }
    }
}
