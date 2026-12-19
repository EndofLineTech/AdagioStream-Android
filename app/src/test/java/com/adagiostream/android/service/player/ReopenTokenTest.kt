package com.adagiostream.android.service.player

import android.app.Application
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AbsAudioTrack
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookTimeline
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobook
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.ILibVLC
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Records the addresses the player is given. */
@Implements(Media::class)
class RecordingMedia {
    @RealObject lateinit var real: Media

    @Implementation
    fun __constructor__(vlc: ILibVLC, uri: Uri) {
        opened += uri
        Shadow.invokeConstructor(Media::class.java, real, from(ILibVLC::class.java, vlc), from(Uri::class.java, uri))
    }

    companion object { val opened = CopyOnWriteArrayList<Uri>() }
}

/**
 * beads_adagio-c3i: a streamed file's address holds an access token, which the server lets expire while the
 * book plays or is paused. The real wrapper, coordinator and API, around a fake player and server. Messages
 * never hold a token.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [RecordingMedia::class])
class ReopenTokenTest : FakeVlcTest() {
    override fun createWrapper() = VLCPlayerWrapper(context, 1, CastManager(context))

    /** Takes one access token at a time, and each refresh token once. */
    private class Server : Interceptor {
        private var issued = 1
        private var isExpired = false
        @Volatile var isDown = false
        /** Requests whose path contains this wait for [gate]. */
        @Volatile var held: String? = null
        val gate = CountDownLatch(1)
        val answered = CopyOnWriteArrayList<String>()
        /** The places synced. */
        val places = CopyOnWriteArrayList<Double>()

        @Synchronized fun expire() { isExpired = true }
        @Synchronized fun takes(token: String?) = !isExpired && token == "access$issued"

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            if (held?.let { it in path } == true) gate.await(20, TimeUnit.SECONDS)
            if (isDown) throw IOException("down")
            val (code, body) = synchronized(this) {
                when {
                    path == "/auth/refresh" ->
                        if (request.header("x-refresh-token") == "refresh$issued") {
                            issued++
                            isExpired = false
                            200 to """{"accessToken":"access$issued","refreshToken":"refresh$issued"}"""
                        } else 401 to ""
                    !takes(request.header("Authorization")?.removePrefix("Bearer ")) -> 401 to ""
                    path.endsWith("/bad/play") -> 500 to ""
                    path.endsWith("/play") -> {
                        val id = path.split("/")[3]
                        200 to """{"id":"s-$id","playMethod":0,"currentTime":0,"duration":800,"displayTitle":"B","audioTracks":[
                            {"index":0,"startOffset":0,"duration":400,"contentUrl":"/$id/f0"},
                            {"index":1,"startOffset":400,"duration":400,"contentUrl":"/$id/f1"}]}"""
                    }
                    path == "/api/libraries" -> 200 to """{"libraries":[]}"""
                    else -> 200 to "{}"
                }
            }
            if (path.endsWith("/sync") && code == 200) {
                val sent = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                places += Regex("\"currentTime\":([0-9.]+)").find(sent)!!.groupValues[1].toDouble()
            }
            answered += "$path $code"
            return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(body.toResponseBody()).build()
        }
    }

    private var server = Server()
    private var main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var account: Account
    private lateinit var coordinator: AudiobookPlaybackCoordinator

    private fun api(tokens: AudiobookshelfAuth.Tokens?, onChanged: (AudiobookshelfAuth.Tokens?) -> Unit): AudiobookshelfApi {
        val client = OkHttpClient.Builder().addInterceptor(server).build()
        return AudiobookshelfApi(client, "http://abs.test", AudiobookshelfAuth(client, "http://abs.test", "u", null, tokens, onChanged))
    }

    private val signIn get() = account.type as AccountType.Audiobookshelf

    private fun store(tokens: AudiobookshelfAuth.Tokens) {
        account = account.copy(type = signIn.copy(accessToken = tokens.accessToken, refreshToken = tokens.refreshToken))
    }

    /** Plays book b up to 200 s into its first file of 400 s. */
    private fun start(offline: OfflineAudiobookSource? = null) {
        main.cancel()
        main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        wrapper.stop()
        server = Server()
        account = Account(id = "a", name = "A", type = AccountType.Audiobookshelf("http://abs.test", "u", accessToken = "access1", refreshToken = "refresh1"))
        coordinator = AudiobookPlaybackCoordinator(
            player = wrapper,
            queue = ABSProgressSyncQueue(File(context.cacheDir, "q${System.nanoTime()}.json")),
            apiFactory = { _, _, _, tokens, onChanged -> api(tokens, onChanged) },
            playerState = wrapper.playbackState,
            playbackSource = wrapper.playbackSource,
            listenerChoices = { wrapper.listenerChoices },
            listenerPause = { wrapper.listenerPause },
            currentAccount = { account },
            onTokensRotated = { _, tokens -> store(tokens) },
            offlineBooks = offline,
            scope = main,
            mainDispatcher = Dispatchers.Main.immediate,
            clock = SystemClock::elapsedRealtime,
        )
        wrapper.onAudiobookFileEnded = coordinator::onFileEnded
        wrapper.onListenerPlay = coordinator::onListenerPlay
        wrapper.freshAudiobookUrl = coordinator::freshFileUrl
        wrapper.isChoiceOpening = coordinator::isChoiceOpening
        if (offline != null) server.isDown = true
        opens { choose("b") }
        hearTo(200_000)
        RecordingMedia.opened.clear()
    }

    private fun choose(id: String) { main.launch { coordinator.playAudiobook(account, id) }; advance(0) }

    private fun hearTo(ms: Long) {
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = ms
        assertEquals(PlaybackState.Playing, state)
    }

    private fun cut() {
        vlc(MediaPlayer.Event.EndReached)
        assertTrue("$state", state is PlaybackState.Error)
    }

    /** The sleep timer pauses, and the night passes. */
    private fun fallAsleep() {
        wrapper.setSleepTimer(SleepTimer.Countdown(1))
        repeat(700) { played++; advance(100) }
        await("asleep") { !vlcPlaying }
        vlc(MediaPlayer.Event.Paused)
        assertEquals(SleepTimer.Off, wrapper.sleepTimer.value)
        advance(8 * 3_600_000L)
    }

    private fun pauseFor(ms: Long) {
        wrapper.pause()
        await("paused") { !vlcPlaying }
        vlc(MediaPlayer.Event.Paused)
        advance(ms)
    }

    /** Real time for requests and the player's thread, then that nothing was opened. */
    private fun assertNothingOpens(what: String) {
        repeat(20) { Thread.sleep(10); advance(50) }
        assertEquals("$what: opened", 0, RecordingMedia.opened.size)
    }

    private fun assertOpened(what: String, path: String, placeMs: Long) {
        assertEquals("$what: opened", listOf(path), RecordingMedia.opened.map { it.path })
        assertTrue("$what: with a token the server takes", server.takes(RecordingMedia.opened.single().getQueryParameter("token")))
        assertEquals("$what: at its place", placeMs, wrapper.currentPositionMs())
    }

    @Test
    fun `whatever opens a book again after its token expired uses a new one`() {
        val callers = mapOf<String, () -> Unit>(
            "the network's return" to { cut(); server.expire(); opens { networkIsBack() } },
            "a cut just after the network changed" to {
                networkIsBack()
                server.expire()
                opens { vlc(MediaPlayer.Event.EndReached) }
            },
            "play after a cut" to { cut(); server.expire(); opens { wrapper.togglePlayPause() } },
            "play after an error" to { vlc(MediaPlayer.Event.EncounteredError); server.expire(); opens { wrapper.resume() } },
            "play after a long pause" to { pauseFor(60_000); server.expire(); opens { wrapper.resume() } },
            "the end of a call" to {
                focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                await("interrupted") { !vlcPlaying }
                vlc(MediaPlayer.Event.Paused)
                advance(60_000)
                server.expire()
                opens { focus(AudioManager.AUDIOFOCUS_GAIN) }
            },
            "play in the morning after the sleep timer" to { fallAsleep(); server.expire(); opens { wrapper.resume() } },
            "retry after that failed" to {
                fallAsleep()
                server.expire()
                server.isDown = true
                wrapper.resume()
                if (wrapper.playbackState.value !is PlaybackState.Error) {
                    await("asked or opened") { state is PlaybackState.Error || RecordingMedia.opened.isNotEmpty() }
                    if (state !is PlaybackState.Error) vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
                }
                RecordingMedia.opened.clear()
                server.isDown = false
                server.expire()
                opens { wrapper.togglePlayPause() }
            },
        )
        val stale = callers.filter { (what, reopen) ->
            start()
            reopen()
            assertEquals("$what: opened", listOf("/b/f0"), RecordingMedia.opened.map { it.path })
            assertEquals("$what: at its place", 200_000, wrapper.currentPositionMs())
            !server.takes(RecordingMedia.opened.single().getQueryParameter("token"))
        }
        assertEquals("with a token the server refuses", emptySet<String>(), stale.keys)
    }

    @Test
    fun `whatever moves on to another file after the token expired uses a new one`() {
        val callers = mapOf<String, () -> Unit>(
            "the end of a file" to { time = 400_000; server.expire(); opens { vlc(MediaPlayer.Event.EndReached) } },
            "play in the morning after End of chapter" to {
                wrapper.setSleepTimer(SleepTimer.EndOfChapter(400.0))
                time = 400_000
                vlc(MediaPlayer.Event.EndReached)
                assertEquals(PlaybackState.Paused, state)
                advance(8 * 3_600_000L)
                server.expire()
                opens { wrapper.resume() }
            },
            "a seek after a long pause" to { pauseFor(60_000); server.expire(); opens { coordinator.seekTo(400.0) } },
        )
        val stale = callers.filter { (what, moveOn) ->
            start()
            moveOn()
            assertEquals("$what: opened", listOf("/b/f1"), RecordingMedia.opened.map { it.path })
            assertEquals("$what: at its start", 0, wrapper.currentPositionMs())
            !server.takes(RecordingMedia.opened.single().getQueryParameter("token"))
        }
        assertEquals("with a token the server refuses", emptySet<String>(), stale.keys)
    }

    @Test
    fun `a tick right after a stop or a switch to radio does not send the start of the file`() {
        for (what in listOf("stop", "radio")) {
            start()
            coordinator.onTick()
            if (what == "stop") wrapper.stop() else wrapper.playFromLive(station)
            coordinator.onTick() // before the coordinator hears of it
            await("$what: closed") { server.answered.any { it.endsWith("/close 200") } }
            assertEquals(what, 200.0, server.places.last(), 0.0)
        }
    }

    @Test
    fun `without the server the place is kept and the error shown, and play tries again`() {
        start()
        pauseFor(60_000)
        server.expire()
        server.isDown = true
        wrapper.resume()
        await("error") { state is PlaybackState.Error }
        val message = (state as PlaybackState.Error).message
        assertTrue("says why", message.isNotEmpty())
        assertFalse("without an address or token", listOf("abs.test", "access", "refresh").any { it in message })
        assertNothingOpens("down")
        assertEquals(200_000, wrapper.currentPositionMs())
        server.isDown = false
        opens { wrapper.togglePlayPause() }
        assertOpened("play", "/b/f0", 200_000)
    }

    @Test
    fun `a server that never answers does not keep the book loading`() {
        start()
        cut()
        server.held = "/"
        wrapper.resume()
        assertEquals(PlaybackState.Buffering, state)
        advance(30_000)
        assertTrue("$state", state is PlaybackState.Error)
        assertEquals(200_000, wrapper.currentPositionMs())
        server.gate.countDown()
        assertNothingOpens("a late answer")
    }

    @Test
    fun `what the listener does while the server is asked wins`() {
        val actions = mapOf<String, () -> Unit>(
            "pause" to { wrapper.pause(); assertEquals(PlaybackState.Paused, state) },
            "stop" to { wrapper.stop(); assertEquals(PlaybackState.Idle, state) },
            "a call" to { focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT); assertEquals(PlaybackState.Paused, state) },
            "a book that fails" to { choose("bad") },
        )
        for ((what, act) in actions) {
            start()
            cut()
            server.held = "/api/"
            wrapper.resume()
            assertEquals(what, PlaybackState.Buffering, state)
            act()
            server.gate.countDown()
            assertNothingOpens(what)
            assertEquals(what, if (what == "stop") PlaybackState.Idle else PlaybackState.Paused, state)
            if (what == "stop") continue
            opens { wrapper.resume() }
            assertOpened("$what, then play", "/b/f0", 200_000)
        }

        start()
        cut()
        server.held = "/api/"
        wrapper.resume()
        opens { choose("other"); server.gate.countDown() }
        assertOpened("another book", "/other/f0", 0)

        start()
        cut()
        server.held = "/api/"
        wrapper.resume()
        coordinator.seekTo(300.0)
        opens { server.gate.countDown() }
        assertOpened("seek", "/b/f0", 300_000)
    }

    @Test
    fun `a cut book does not start by itself after the listener chose another, even if that fails`() {
        for (cutWhen in listOf("before", "while it opens")) {
            start()
            if (cutWhen == "before") cut()
            server.held = "/bad/play"
            choose("bad")
            if (cutWhen != "before") cut()
            networkIsBack()
            assertNothingOpens("$cutWhen, opening")
            server.gate.countDown()
            await("failed") { server.answered.any { "/bad/play" in it } && !coordinator.isChoiceOpening() }
            networkIsBack()
            assertNothingOpens(cutWhen)
            assertTrue("$state", state is PlaybackState.Error)
            opens { wrapper.resume() }
            assertOpened("$cutWhen, play", "/b/f0", 200_000)
        }
        // It plays on after the failure, so a later cut is a new one.
        advance(60_000)
        start()
        choose("bad")
        await("failed") { server.answered.any { "/bad/play" in it } && !coordinator.isChoiceOpening() }
        cut()
        opens { networkIsBack() }
    }

    @Test
    fun `a download is opened again without the server`() {
        val file = AbsAudioTrack(0, 0.0, 400.0, null, "file:///f0.m4b")
        start(offline = mockk(relaxed = true) {
            coEvery { completeBook(any()) } returns OfflineAudiobook("b", "B", null, null, 0.0, AudiobookTimeline(listOf(file), emptyList()))
        })
        vlc(MediaPlayer.Event.EncounteredError)
        opens { wrapper.resume() }
        assertEquals("file", RecordingMedia.opened.single().scheme)
        assertEquals(200_000, wrapper.currentPositionMs())
    }

    @Test
    fun `a book goes on to its next file after the library refreshed the sign-in first`() {
        for (expiredAgain in listOf(false, true)) {
            start()
            val library = api(AudiobookshelfAuth.Tokens(signIn.accessToken!!, signIn.refreshToken!!)) { store(it!!) }
            server.expire()
            runBlocking { withTimeout(10_000) { library.getLibraries() } }
            if (expiredAgain) server.expire()
            server.answered.clear()
            advance(21_000) // the periodic sync
            await("sync") { server.answered.any { it.endsWith("/sync 200") || it == "/auth/refresh 401" } }
            advance(0)
            time = 400_000
            vlc(MediaPlayer.Event.EndReached)
            await("next file, or stopped") { RecordingMedia.opened.isNotEmpty() || state == PlaybackState.Idle }
            assertOpened("next file", "/b/f1", 0)
            assertTrue("stored", server.takes(signIn.accessToken))
        }
    }

    override fun tearDown() {
        main.cancel()
        server.gate.countDown()
        super.tearDown()
    }
}
