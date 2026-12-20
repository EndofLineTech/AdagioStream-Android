package com.adagiostream.android.service.player

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.testutil.testHttpClient
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException

/** beads_adagio-b1va: covers leave the app as a picture behind an address of its own, never the server's. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CoverProviderTest {
    private val context = RuntimeEnvironment.getApplication()
    private val picture = ByteArrayOutputStream().also {
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    /** Answers a cover only with its login, like an older Audiobookshelf server. */
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.queryParameter("token") == "secret" || request.url.queryParameter("t") == "secret" ->
                    MockResponse.Builder().body(Buffer().write(picture)).build()
                else -> MockResponse.Builder().code(401).build()
            }
        }
        start()
    }

    private fun open(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(CoverProvider::class.java, CoverProvider.AUTHORITY)
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { testHttpClient() })) }
                .diskCache { DiskCache.Builder().directory(context.cacheDir.resolve("covers").toOkioPath()).build() }
                .build(),
        )
    }

    @After
    fun tearDown() {
        SingletonImageLoader.reset()
        server.close()
    }

    @Test
    fun `the picture loads with the login, which the address does not have`() {
        val uri = CoverProvider.uriFor(server.url("/api/items/b/cover?width=400&token=secret").toString())
        assertEquals("content", uri.scheme)
        assertFalse(uri.toString(), "secret" in uri.toString())
        assertFalse(uri.toString(), server.hostName in uri.toString())
        assertArrayEquals(picture, open(uri))
        assertArrayEquals(picture, open(uri))
        assertEquals("the second time it is in the cache", 1, server.requestCount)
    }

    @Test
    fun `an address the app did not give out and a cover the server refuses load nothing`() {
        val unknown = Uri.parse("content://${CoverProvider.AUTHORITY}/${server.url("/x?token=secret")}")
        val refused = CoverProvider.uriFor(server.url("/refused").toString())
        for (uri in listOf(unknown, refused)) assertThrows(FileNotFoundException::class.java) { open(uri) }
        assertThrows(SecurityException::class.java) { context.contentResolver.openOutputStream(refused) }
    }

    @Test
    fun `a cover keeps its address when only the login changes`() {
        fun subsonic(id: String, t: String, s: String) =
            CoverProvider.uriFor("http://h/rest/getCoverArt.view?u=me&t=$t&s=$s&id=$id")
        assertEquals(subsonic("1", "a", "b"), subsonic("1", "c", "d"))
        assertNotEquals(subsonic("1", "a", "b"), subsonic("2", "a", "b"))
        assertEquals(
            CoverProvider.uriFor("http://h/api/items/b/cover?width=400&token=old"),
            CoverProvider.uriFor("http://h/api/items/b/cover?width=400&token=new"),
        )
        // Elsewhere the same names can choose the picture.
        assertNotEquals(CoverProvider.uriFor("http://h/logo?s=cnn"), CoverProvider.uriFor("http://h/logo?s=bbc"))
    }

    @Test
    fun `Cast gets a picture address only without a login`() {
        fun url(art: String?, logo: String?) = castImageUrl(
            Channel(id = "a", name = "A", streamURL = "http://a", group = "G", logoURL = logo),
            TrackMetadata(title = "T", artist = "A", albumArtURL = art),
        )
        assertEquals("https://art/600x600bb.jpg", url("https://art/600x600bb.jpg", "http://h/logo.png"))
        assertEquals("http://h/logo.png", url("https://art/a.jpg?token=secret", "http://h/logo.png"))
        assertNull(url(null, "http://h/live/me/secret/1.png"))
        assertNull(url(null, null))
    }
}
