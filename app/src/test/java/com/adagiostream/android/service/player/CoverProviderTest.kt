package com.adagiostream.android.service.player

import android.app.Application
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.Uri
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.adagiostream.android.di.AppModule
import com.adagiostream.android.di.PictureCacheStrategy
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.download.DownloadPaths
import com.adagiostream.android.testutil.testHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** beads_adagio-b1va: covers leave the app as a picture behind an address of its own, never the server's. */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) // Real pictures: what is one, and what the screens show.
class CoverProviderTest {
    private companion object {
        const val ROUNDS = 10
    }

    private val context = RuntimeEnvironment.getApplication()
    private fun png(size: Int) = ByteArrayOutputStream().also {
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()
    private val picture = png(4)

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

    /**
     * Serves a picture that is new each time. The first request gets its answer at once but the picture slowly,
     * the second the other way round: it is done while the first still writes to the cache.
     */
    private val slowServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            private val seen = ConcurrentHashMap.newKeySet<String>()
            override fun dispatch(request: RecordedRequest): MockResponse {
                val answer = MockResponse.Builder().body(Buffer().write(picture))
                if (seen.add(request.url.encodedPath)) {
                    answer.throttleBody(picture.size / 3L, 100, TimeUnit.MILLISECONDS)
                } else {
                    answer.headersDelay(50, TimeUnit.MILLISECONDS)
                }
                return answer.build()
            }
        }
        start()
    }

    /** What loading gave: the picture, or why not. */
    private fun outcome(uri: Uri): String = try {
        if (open(uri).contentEquals(picture)) "picture" else "something else"
    } catch (e: Exception) {
        e.toString()
    }

    private fun uriFor(url: String): Uri = CoverProvider.uriFor(url)!!

    private fun open(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    private var started = false

    @Before
    fun setUp() {
        Robolectric.setupContentProvider(CoverProvider::class.java, CoverProvider.AUTHORITY)
        restart()
    }

    /** As after an app restart: a new loader on the same cache folder. The app's own loader unless said otherwise. */
    private fun restart(loader: ImageLoader = AppModule.provideImageLoader(context, testHttpClient())) {
        if (started) SingletonImageLoader.get(context).diskCache?.shutdown()
        started = true
        SingletonImageLoader.setUnsafe(loader)
    }

    /** The loader of older versions, which kept what Coil keeps by default. */
    private fun oldLoader() = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { testHttpClient() })) }
        .diskCache { DiskCache.Builder().directory(context.cacheDir.resolve("image_cache").toOkioPath()).build() }
        .build()

    /** What one of the app's screens does: true when it shows a picture. */
    private fun shownOnScreen(url: String): Boolean = runBlocking {
        val request = ImageRequest.Builder(context).data(url).memoryCachePolicy(CachePolicy.DISABLED).build()
        SingletonImageLoader.get(context).execute(request) is SuccessResult
    }

    /** Answers with [answer], whatever is asked. */
    private class OneAnswer(@Volatile var answer: MockResponse) : Dispatcher() {
        override fun dispatch(request: RecordedRequest) = answer
    }

    private fun answer(body: ByteArray, code: Int = 200, type: String = "image/png") =
        MockResponse.Builder().code(code).setHeader("Content-Type", type).body(Buffer().write(body)).build()

    private val errorText = "<subsonic-response status=\"failed\"/>".toByteArray()
    private val badAnswers = mapOf(
        "404" to answer(errorText, code = 404, type = "text/html"),
        "404 with a picture" to answer(picture, code = 404),
        "301" to answer(errorText, code = 301, type = "text/html"),
        "410" to answer(errorText, code = 410),
        "501" to answer(errorText, code = 501),
        "error text" to answer(errorText, type = "text/xml"),
        "error text called a picture" to answer(errorText),
        "nothing" to answer(ByteArray(0)),
    )

    @After
    fun tearDown() {
        Pictures.type = "image/png"
        SingletonImageLoader.reset()
        server.close()
        slowServer.close()
        CoverProvider.loadLimitMs = 20_000
        PictureCacheStrategy.now = System::currentTimeMillis
    }

    @Test
    fun `the picture loads with the login, which the address does not have`() {
        val uri = uriFor(server.url("/api/items/b/cover?width=400&token=secret").toString())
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
        val refused = uriFor(server.url("/refused").toString())
        for (uri in listOf(unknown, refused)) assertThrows(FileNotFoundException::class.java) { open(uri) }
        assertThrows(SecurityException::class.java) { context.contentResolver.openOutputStream(refused) }
    }

    @Test
    fun `a new cover loads for two readers at once`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(ROUNDS) { round ->
                val uri = uriFor(slowServer.url("/both/$round").toString())
                val results = List(2) { pool.submit<String> { outcome(uri) } }.map { it.get(30, TimeUnit.SECONDS) }
                assertEquals("round $round", listOf("picture", "picture"), results)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a new cover loads while a screen loads it, also when the screen closes`() {
        repeat(ROUNDS) { round ->
            val url = slowServer.url("/screen/$round").toString()
            val screen = CoroutineScope(Dispatchers.IO).async {
                SingletonImageLoader.get(context).execute(ImageRequest.Builder(context).data(url).build())
            }
            slowServer.takeRequest()
            if (round % 2 == 1) screen.cancel()
            assertEquals("round $round", "picture", outcome(uriFor(url)))
            if (round % 2 == 0) runBlocking { screen.await() }
            while (slowServer.takeRequest(0, TimeUnit.MILLISECONDS) != null) Unit
        }
    }

    @Test
    fun `a bad answer is not handed out and not kept`() {
        for (restarts in listOf(false, true)) for ((name, bad) in badAnswers) {
            val now = OneAnswer(bad)
            server.dispatcher = now
            val url = server.url("/$name/$restarts").toString()
            assertNotEquals(name, "picture", outcome(uriFor(url)))
            assertThrows(name, FileNotFoundException::class.java) { open(uriFor(url)) }
            if (restarts) restart()
            now.answer = answer(picture)
            assertEquals("$name, restart $restarts", "picture", outcome(uriFor(url)))
        }
    }

    @Test
    fun `a bad answer is not kept for the app's screens`() {
        for ((name, bad) in badAnswers) {
            val now = OneAnswer(bad)
            server.dispatcher = now
            val url = server.url("/$name").toString()
            assertFalse(name, shownOnScreen(url))
            now.answer = answer(picture)
            assertTrue(name, shownOnScreen(url))
        }
    }

    @Test
    fun `a bad answer that an older version kept is gone`() {
        restart(oldLoader())
        val now = OneAnswer(answer(picture))
        server.dispatcher = now
        for ((name, bad) in badAnswers - "nothing") {
            now.answer = bad
            shownOnScreen(server.url("/$name").toString())
            now.answer = answer(picture)
            assertFalse("$name: kept", shownOnScreen(server.url("/$name").toString()))
        }
        restart()
        for (name in badAnswers.keys) {
            val url = server.url("/$name").toString()
            assertEquals(name, "picture", outcome(uriFor(url)))
            assertTrue(name, shownOnScreen(url))
        }
        assertFalse(context.cacheDir.resolve("image_cache").exists())
    }

    @Test
    fun `a cover replaced on the server is fetched again after a day`() {
        val replaced = png(5)
        val now = OneAnswer(answer(picture))
        server.dispatcher = now
        val uri = uriFor(server.url("/cover").toString())
        assertArrayEquals(picture, open(uri))
        now.answer = answer(replaced)
        val start = System.currentTimeMillis()
        PictureCacheStrategy.now = { start + TimeUnit.HOURS.toMillis(23) }
        assertArrayEquals("not yet", picture, open(uri))
        assertEquals(1, server.requestCount)
        PictureCacheStrategy.now = { start + TimeUnit.HOURS.toMillis(25) }
        assertArrayEquals(replaced, open(uri))
        assertEquals(2, server.requestCount)
        assertArrayEquals("and kept again", replaced, open(uri))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a cover older than a day is still shown without a network`() {
        // Else Coil can't tell and takes the network to be there.
        shadowOf(context).grantPermissions(android.Manifest.permission.ACCESS_NETWORK_STATE)
        val network = context.getSystemService(ConnectivityManager::class.java)
        val internet = ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addCapability(NET_CAPABILITY_INTERNET) }
        shadowOf(network).setNetworkCapabilities(network.activeNetwork, internet)
        server.dispatcher = OneAnswer(answer(picture))
        val url = server.url("/cover").toString()
        assertArrayEquals(picture, open(uriFor(url)))
        assertTrue(shownOnScreen(url))
        val start = System.currentTimeMillis()
        PictureCacheStrategy.now = { start + TimeUnit.DAYS.toMillis(30) }
        shadowOf(network).setDefaultNetworkActive(false)
        server.close()
        assertArrayEquals(picture, open(uriFor(url)))
        assertTrue(shownOnScreen(url))
    }

    @Test
    fun `a kept cover is still shown when the server fails the check a day later`() {
        val now = OneAnswer(answer(picture))
        server.dispatcher = now
        val url = server.url("/cover").toString()
        assertArrayEquals(picture, open(uriFor(url)))
        assertTrue(shownOnScreen(url))
        val start = System.currentTimeMillis()
        PictureCacheStrategy.now = { start + TimeUnit.HOURS.toMillis(25) }
        for ((name, failed) in mapOf("404" to answer(errorText, code = 404), "500" to answer(errorText, code = 500))) {
            now.answer = failed
            val before = server.requestCount
            assertArrayEquals(name, picture, open(uriFor(url)))
            assertTrue(name, shownOnScreen(url))
            assertTrue("$name: checked", server.requestCount > before)
        }
    }

    @Test
    fun `a cover saved with a time ahead of the clock is checked again`() {
        val replaced = png(5)
        val now = OneAnswer(answer(picture))
        server.dispatcher = now
        val uri = uriFor(server.url("/cover").toString())
        assertArrayEquals(picture, open(uri))
        now.answer = answer(replaced)
        val start = System.currentTimeMillis()
        PictureCacheStrategy.now = { start - TimeUnit.HOURS.toMillis(48) } // the clock was put back
        assertArrayEquals(replaced, open(uri))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a picture bigger than what is looked at to check it loads whole`() {
        val random = java.util.Random(1)
        val big = Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888).apply {
            setPixels(IntArray(800 * 800) { random.nextInt() or (0xFF shl 24) }, 0, 800, 0, 0, 800, 800)
        }.let { bitmap -> ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        assertTrue("${big.size} bytes", big.size > 2 * 1024 * 1024)
        server.dispatcher = OneAnswer(answer(big))
        val url = server.url("/big").toString()
        assertArrayEquals(big, open(uriFor(url)))
        assertTrue(shownOnScreen(url))
    }

    @Test
    fun `two loads of the same new cover at once both get the picture`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(ROUNDS) { round ->
                // The first answer comes slowly, so the second arrives while the first is still kept. Anything
                // asked after those two gets error text.
                val asked = java.util.concurrent.atomic.AtomicInteger()
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = when (asked.incrementAndGet()) {
                        1 -> MockResponse.Builder().body(Buffer().write(picture)).throttleBody(picture.size / 3L, 100, TimeUnit.MILLISECONDS).build()
                        2 -> MockResponse.Builder().body(Buffer().write(picture)).headersDelay(50, TimeUnit.MILLISECONDS).build()
                        else -> answer(errorText)
                    }
                }
                val uri = uriFor(server.url("/two/$round").toString())
                val results = List(2) { pool.submit<String> { outcome(uri) } }.map { it.get(30, TimeUnit.SECONDS) }
                assertEquals("round $round", listOf("picture", "picture"), results)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a cover checked again while another reader holds it gets the checked picture`() {
        val replaced = png(5)
        val asked = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (asked.incrementAndGet()) {
                1 -> answer(picture)
                2 -> answer(replaced)
                else -> answer(errorText) // Asked only when the checked answer was lost.
            }
        }
        val url = server.url("/cover").toString()
        val uri = uriFor(url)
        assertArrayEquals(picture, open(uri))
        val start = System.currentTimeMillis()
        PictureCacheStrategy.now = { start + TimeUnit.HOURS.toMillis(25) }
        // The kept entry is open elsewhere (the car reading it), so the new answer can't be kept right now.
        SingletonImageLoader.get(context).diskCache!!.openSnapshot(url)!!.use {
            assertArrayEquals(replaced, open(uri))
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `a server that never finishes is given up on`() {
        val stalled = MockWebServer()
        stalled.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().apply {
                body(Buffer().write(picture))
                if (request.url.encodedPath == "/silent") headersDelay(8, TimeUnit.SECONDS)
                else throttleBody(1, 1, TimeUnit.SECONDS)
            }.build()
        }
        stalled.start()
        try {
            CoverProvider.loadLimitMs = 300
            for (path in listOf("/silent", "/trickle")) {
                val start = System.nanoTime()
                assertThrows(path, FileNotFoundException::class.java) {
                    open(uriFor(stalled.url(path).toString()))
                }
                val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                assertTrue("$path took $tookMs ms", tookMs in 300..5_000)
            }
        } finally {
            stalled.close()
        }
    }

    @Test
    fun `what is neither on a server nor on the phone gets no address`() {
        val login = "me:secret@h/logo.png?token=secret"
        val typed = listOf(
            " http://$login", "\nhttps://$login", "http:\t//$login", "http:/$login", "http:$login", "http:///$login",
            "ftp://$login", "RTSP://$login", "//$login", login, "javascript:$login", "", " ",
            " content://$login", "content:media", "content:///x", "file://$login", "FILE://$login", "file:http://$login",
            "file:%68ttp://$login", "file://localhost/sdcard/a.png", "file:sdcard/a.png", "file:",
            // Only a downloaded cover's file name: no whole audio file, nothing the provider would refuse anyway.
            "file:///sdcard/logo.png", "file:///storage/emulated/0/Pictures/2024/01/15.png", "file:///proc/self/environ",
            "file:///sdcard/downloads/abs_li_1_ino.mp3", "file:///sdcard/downloads/abs_li_1_cover.webp.png",
            "file:///sdcard/downloads/abs_../_cover.webp", "file:///sdcard/downloads/", "file:///",
        )
        typed.forEachIndexed { i, url -> assertNull("number $i", CoverProvider.uriFor(url)) }
    }

    @Test
    fun `a server's address in capitals or with a user name is hidden`() {
        for (url in listOf("HTTP://me:secret@h/a.png", "hTTps://h/a.png?TOKEN=secret", "http://secret@h/a.png")) {
            val uri = uriFor(url)
            assertEquals(CoverProvider.AUTHORITY, uri.authority)
            assertFalse("secret" in uri.toString())
        }
    }

    /** beads_adagio-hnkk: the session, the car and dumpsys see an address of the app's own, never the path. */
    @Test
    fun `a picture on the phone gets an address of the app's own`() {
        val music = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)
        val downloaded = java.io.File(music, "downloads/" + DownloadPaths.audiobookCoverFileName("acct", "li_1"))
        val typed = listOf(
            downloaded.toURI().toString(), "file:///storage/emulated/0/Pictures/2024/01/abs_15_cover.webp",
            "content://media/external/images/1", "content://com.android.providers.media.documents/document/image%3A15",
            "file:///sdcard/live/user/secret/abs_1_cover.webp", "file:///sdcard/abs_a_cover.webp?token=secret",
            "file:///sdcard/abs_a_cover.webp#secret",
            "content://me:secret@media/external/images/1", "content://media/x/me:secret@y", "content://media\\me:secret@evil/x",
            "content://media/external/images/1?token=secret", "content://10@media/external/images/1",
            "CONTENT://media/external/images/1", "File:///sdcard/abs_secret_cover.webp", "content://media/ünïcode/secret.png",
        )
        for (url in typed) {
            val uri = CoverProvider.uriFor(url)
            assertEquals(url, CoverProvider.AUTHORITY, uri?.authority)
            for (part in listOf("secret", "sdcard", "media", "li_1", "evil")) assertFalse("$url: $uri", part in uri.toString())
        }
    }

    /** beads_adagio-hnkk: the car can't read the app's files, so a downloaded book's cover comes through here. */
    @Test
    fun `a downloaded book's cover loads offline`() {
        val music = context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC)
        for (root in listOf(java.io.File(music, "downloads"), java.io.File(context.filesDir, "downloads"))) {
            val cover = java.io.File(root.apply { mkdirs() }, DownloadPaths.audiobookCoverFileName("acct", "li_1")).apply { writeBytes(picture) }
            val uri = uriFor(cover.toURI().toString())
            assertEquals(CoverProvider.AUTHORITY, uri.authority)
            assertArrayEquals(root.path, picture, open(uri))
            cover.delete()
        }
        server.close()
    }

    /** The reader gets the picture with the app's rights: only the downloads, never the app's other files. */
    @Test
    fun `the app's own files outside the downloads are not handed out`() {
        val downloads = java.io.File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC), "downloads").apply { mkdirs() }
        // Named like a cover, so only where it is can refuse it.
        val secret = java.io.File(context.filesDir, "abs_secret_cover.webp").apply { writeText("password=secret") }
        val link = java.io.File(downloads, "abs_link_cover.webp").also {
            java.nio.file.Files.createSymbolicLink(it.toPath(), secret.toPath())
        }
        val traversal = "file://${downloads.path}/../../../../${context.filesDir.name}/${secret.name}"
        // A real cover, asked for by its name in some other folder called downloads.
        java.io.File(downloads, DownloadPaths.audiobookCoverFileName("acct", "li_1")).writeBytes(picture)
        for (url in listOf(
            secret.toURI().toString(), "file://${secret.path}", traversal, traversal.replace("..", "%2e%2e"),
            link.toURI().toString(), "file:///sdcard/downloads/" + DownloadPaths.audiobookCoverFileName("acct", "li_1"),
        )) {
            assertThrows(url, FileNotFoundException::class.java) { open(uriFor(url)) }
        }
    }

    /** Installs [Pictures] as another app's, so the package manager knows whose it is. */
    private fun installPictures() {
        val info = android.content.pm.ProviderInfo().apply {
            authority = "com.example.pictures"
            packageName = "com.example.gallery"
            name = Pictures::class.java.name
            exported = true
        }
        shadowOf(context.packageManager).installPackage(android.content.pm.PackageInfo().apply {
            packageName = info.packageName
            applicationInfo = android.content.pm.ApplicationInfo().apply { packageName = info.packageName }
            providers = arrayOf(info)
        })
        info.applicationInfo = context.packageManager.getPackageInfo(info.packageName, 0).applicationInfo
        Robolectric.buildContentProvider(Pictures::class.java).create(info)
        assertEquals("com.example.gallery", context.packageManager.resolveContentProvider(info.authority, 0)?.packageName)
        Pictures.picture = picture
    }

    @Test
    fun `another app's picture loads, the app's own providers do not`() {
        installPictures()
        for (url in listOf("content://com.example.pictures/a.png", "CONTENT://com.example.pictures/a.png")) {
            assertArrayEquals(url, picture, open(uriFor(url)))
        }
        // The log file FileProvider shares only when the user sends it; the reader would get it with the app's rights.
        java.io.File(context.filesDir, "app.log").writeText("secret")
        val logs = "content://${com.adagiostream.android.BuildConfig.APPLICATION_ID}.fileprovider/logs/app.log"
        val info = context.packageManager.resolveContentProvider(Uri.parse(logs).authority!!, android.content.pm.PackageManager.GET_META_DATA)
        Robolectric.buildContentProvider(androidx.core.content.FileProvider::class.java).create(info)
        assertEquals("secret", context.contentResolver.openInputStream(Uri.parse(logs))!!.use { String(it.readBytes()) })
        val own = uriFor("http://h/a.png").toString()
        for (url in listOf(logs, own, logs.replace("://", "://0@"), logs.replace("://", "://x\\y@"))) {
            assertThrows(url, FileNotFoundException::class.java) { open(uriFor(url)) }
        }
    }

    /** The reader gets it with the app's rights: only what its app calls a picture. */
    @Test
    fun `another app's content that is not a picture is not handed out`() {
        installPictures()
        for (type in listOf("text/plain", "application/octet-stream", "", null)) {
            Pictures.type = type
            assertThrows("$type", FileNotFoundException::class.java) { open(uriFor("content://com.example.pictures/a.png")) }
        }
        Pictures.type = "image/jpeg"
        assertArrayEquals(picture, open(uriFor("content://com.example.pictures/a.png")))
    }

    /** beads_adagio-7jhi: asking another app what its content is counts toward the time limit, so it can't hang. */
    @Test
    fun `another app that never says what its content is is given up on`() {
        installPictures()
        val hung = java.util.concurrent.CountDownLatch(1)
        Pictures.hang = hung
        try {
            CoverProvider.loadLimitMs = 300
            val start = System.nanoTime()
            val uri = uriFor("content://com.example.pictures/a.png")
            // On a thread of its own, so that a wait without a limit fails here instead of hanging the tests.
            val outcome = java.util.concurrent.CompletableFuture.supplyAsync { outcome(uri) }.get(5, TimeUnit.SECONDS)
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            assertTrue(outcome, "FileNotFoundException" in outcome)
            assertTrue("took $tookMs ms", tookMs in 300..5_000)
        } finally {
            hung.countDown()
            Pictures.hang = null
        }
    }

    /** beads_adagio-7jhi: once a download is gone, by itself or with its account, its cover's address loads nothing. */
    @Test
    fun `a gone download's cover address loads nothing, the others still load`() {
        val downloads = java.io.File(context.getExternalFilesDir(android.os.Environment.DIRECTORY_MUSIC), "downloads").apply { mkdirs() }
        fun cover(id: String) = java.io.File(downloads, DownloadPaths.audiobookCoverFileName("acct", id)).apply { writeBytes(picture) }
        val kept = cover("kept").toURI().toString()
        val gone = cover("gone").toURI().toString()
        val onServer = server.url("/api/items/b/cover?token=secret").toString()
        val uris = listOf(kept, gone, onServer).map(::uriFor)
        uris.forEach { assertArrayEquals(it.toString(), picture, open(it)) }

        CoverProvider.keepDownloadCovers(setOf(kept))

        assertArrayEquals(picture, open(uris[0]))
        assertThrows(FileNotFoundException::class.java) { open(uris[1]) }
        assertArrayEquals(picture, open(uris[2]))
    }

    /** Another app's pictures, as a picture provider would serve them. */
    class Pictures : android.content.ContentProvider() {
        companion object {
            var picture = ByteArray(0)
            var type: String? = "image/png"
            /** While set, asking for the type waits for it. */
            @Volatile var hang: java.util.concurrent.CountDownLatch? = null
        }
        override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
            val file = java.io.File.createTempFile("picture", ".png").apply { writeBytes(picture); deleteOnExit() }
            return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun onCreate() = true
        override fun getType(uri: Uri): String? {
            hang?.await()
            return type
        }
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
        override fun insert(uri: Uri, values: android.content.ContentValues?) = null
        override fun update(uri: Uri, v: android.content.ContentValues?, s: String?, a: Array<String>?) = 0
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    }

    @Test
    fun `an address without an id loads nothing`() {
        for (end in listOf("", "/")) {
            assertThrows(FileNotFoundException::class.java) { open(Uri.parse("content://${CoverProvider.AUTHORITY}$end")) }
        }
    }

    @Test
    fun `a cover keeps its address when only the login changes`() {
        fun subsonic(id: String, t: String, s: String) =
            uriFor("http://h/rest/getCoverArt.view?u=me&t=$t&s=$s&id=$id")
        assertEquals(subsonic("1", "a", "b"), subsonic("1", "c", "d"))
        assertNotEquals(subsonic("1", "a", "b"), subsonic("2", "a", "b"))
        assertEquals(
            uriFor("http://h/api/items/b/cover?width=400&token=old"),
            uriFor("http://h/api/items/b/cover?width=400&token=new"),
        )
        // Elsewhere the same names can choose the picture.
        assertNotEquals(uriFor("http://h/logo?s=cnn"), uriFor("http://h/logo?s=bbc"))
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
