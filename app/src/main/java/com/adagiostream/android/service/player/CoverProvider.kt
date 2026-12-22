package com.adagiostream.android.service.player

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.ParcelFileDescriptor
import coil3.SingletonImageLoader
import coil3.decode.BlackholeDecoder
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.util.UrlSanitizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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

        /** Id to server address. ponytail: one short entry per cover seen, until [forget] or the process ends. */
        private val urls = ConcurrentHashMap<String, String>()

        /** The longest a reader waits for a cover. Only tests change it. */
        internal var loadLimitMs = 20_000L

        /** Ends the addresses of the covers whose server address [isGone]: after it, they load nothing. */
        fun forget(isGone: (String) -> Boolean = { true }) {
            urls.values.removeAll(isGone)
        }

        /** The address to hand out for the cover at [url], or null for one that can't be shown. */
        fun uriFor(url: String): Uri? {
            if (!UrlSanitizer.isHttpUrl(url)) return Uri.parse(url).takeIf(::isOnPhone)
            val id = UUID.nameUUIDFromBytes("$salt ${stableKey(url)}".toByteArray()).toString()
            urls[id] = url
            return Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(id).build()
        }

        /**
         * A typed logo address can be anything, and what is handed out is logged (beads_adagio-nimz): only a file
         * without a host, or a content address, and neither with a login, query or fragment. Not the log's cleaner:
         * it also changes harmless paths.
         */
        private fun isOnPhone(uri: Uri): Boolean {
            if (uri.isOpaque || uri.encodedUserInfo != null || uri.encodedQuery != null || uri.encodedFragment != null) return false
            return uri.scheme == "content" ||
                uri.scheme == "file" && uri.encodedAuthority.isNullOrEmpty() && uri.encodedPath?.startsWith("/") == true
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
        val url = uri.lastPathSegment?.let { urls[it] } ?: throw FileNotFoundException("Unknown cover")
        val context = requireNotNull(context)
        val loader = SingletonImageLoader.get(context)
        var cover: ParcelFileDescriptor? = null
        // The picture is opened while Coil holds it, not looked up in the disk cache afterwards: it isn't there
        // when another request was still writing it. Nothing is decoded: the caller does that.
        val request = ImageRequest.Builder(context).data(url)
            .decoderFactory { result, _, _ ->
                Decoder {
                    cover = ParcelFileDescriptor.open(result.source.file().toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
                    DecodeResult(BlackholeDecoder.Factory.EMPTY_IMAGE, isSampled = false)
                }
            }
            .diskCacheKey(stableKey(url)).memoryCachePolicy(CachePolicy.DISABLED).build()
        // Not a child of the wait: a picture that trickles in can't be interrupted, but the caller can leave.
        val loading = CoroutineScope(Dispatchers.IO).async { loader.execute(request) }
        try {
            runBlocking { withTimeoutOrNull(loadLimitMs) { loading.await() } }
                ?: throw FileNotFoundException("Cover not loaded")
        } finally {
            loading.cancel()
        }
        return cover ?: throw FileNotFoundException("Cover not loaded")
    }

    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?) = 0
}
