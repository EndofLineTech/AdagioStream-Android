package com.adagiostream.android.service.player

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil3.SingletonImageLoader
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Loads covers for everything outside the app: the media session (which the system logs), its notification and
 * the car. Those get [uriFor]'s address, never the server's, which can hold a login (beads_adagio-b1va).
 * Exported because the car and the system load from it; an address can't be guessed.
 */
class CoverProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "${BuildConfig.APPLICATION_ID}.covers"

        /** So that the id in an address can't be used to check guesses at a login. */
        private val salt = UUID.randomUUID()

        /** Id to server address. ponytail: never emptied, one short entry per cover seen until the process ends. */
        private val urls = ConcurrentHashMap<String, String>()

        /** The address to hand out for the cover at [url]. One that is not on a server is already fine. */
        fun uriFor(url: String): Uri {
            if (!UrlSanitizer.isHttpUrl(url)) return Uri.parse(url)
            val id = UUID.nameUUIDFromBytes("$salt ${stableKey(url)}".toByteArray()).toString()
            urls[id] = url
            return Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(id).build()
        }

        /** [url] without the login parts that change while the picture stays the same, so it keeps its address. */
        private fun stableKey(url: String): String {
            val parsed = url.toHttpUrlOrNull() ?: return url
            val changing = when (parsed.pathSegments.last()) {
                "getCoverArt.view" -> listOf("t", "s") // Subsonic
                "cover" -> listOf("token") // Audiobookshelf
                else -> return url
            }
            return parsed.newBuilder().apply { changing.forEach(::removeAllQueryParameters) }.build().toString()
        }
    }

    override fun onCreate() = true

    /** Runs on the caller's loading thread, or on a binder thread for another app. */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read only")
        // No address in the messages: the caller may log them.
        val url = urls[uri.lastPathSegment] ?: throw FileNotFoundException("Unknown cover")
        val context = requireNotNull(context)
        val loader = SingletonImageLoader.get(context)
        val key = stableKey(url)
        // To the disk cache only: the caller decodes it.
        val request = ImageRequest.Builder(context).data(url).decoderFactory(BlackholeDecoder.Factory())
            .diskCacheKey(key).memoryCachePolicy(CachePolicy.DISABLED).build()
        if (runBlocking { loader.execute(request) } !is SuccessResult) throw FileNotFoundException("Cover not loaded")
        return loader.diskCache?.openSnapshot(key)?.use {
            ParcelFileDescriptor.open(it.data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        } ?: throw FileNotFoundException("Cover not loaded")
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
}
