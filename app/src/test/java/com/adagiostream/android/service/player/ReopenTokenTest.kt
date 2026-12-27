package com.adagiostream.android.service.player

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AbsAudioTrack
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookTimeline
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfAuth
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobook
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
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
    /** Android refuses to start the service, as it does from the background. */
    private var refusesService = false

    override fun createWrapper() = VLCPlayerWrapper(object : ContextWrapper(context) {
        override fun startForegroundService(service: Intent): ComponentName? {
            if (refusesService) throw ForegroundServiceStartNotAllowedException("not allowed")
            return super.startForegroundService(service)
        }
    }, 1, CastManager(context))

    /** Takes one access token at a time, and each refresh token once. */
    private class Server : Interceptor {
        private var issued = 1
        private var isExpired = false
        @Volatile var isDown = false
        /** Requests whose path contains this wait for [gate]. */
        @Volatile var held: String? = null
        val gate = CountDownLatch(1)
        val arrived = CopyOnWriteArrayList<String>()
        val answered = CopyOnWriteArrayList<String>()
        /** The places synced. */
        val places = CopyOnWriteArrayList<Double>()

        @Synchronized fun expire() { isExpired = true }

        /** Another app or device refreshed the sign-in: the pair held before is refused. */
        @Synchronized fun rotate(): AudiobookshelfAuth.Tokens {
            issued++
            isExpired = false
            return AudiobookshelfAuth.Tokens("access$issued", "refresh$issued")
        }
        @Synchronized fun takes(token: String?) = !isExpired && token == "access$issued"

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            arrived += path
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
                    path.startsWith("/api/items/") && path.count { it == '/' } == 3 -> 200 to """{"id":"${path.substringAfterLast('/')}"}"""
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
    private val stored = MutableStateFlow<List<Account>>(emptyList())
    private var account: Account
        get() = stored.value.single()
        set(value) { stored.value = listOf(value) }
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

    private fun choose(id: String) = main.launch { coordinator.playAudiobook(account, id) }.also { advance(0) }

    private fun hearTo(ms: Long) {
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = ms
        assertEquals(PlaybackState.Playing, state)
    }

    private fun cut() {
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state) // parity-gyw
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
                await("asked or opened") { wrapper.pausedMessage.value != null || RecordingMedia.opened.isNotEmpty() }
                if (wrapper.pausedMessage.value == null) vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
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

    /** parity-t68.14 */
    @Test
    fun `a book the car resumes after its token expired overnight uses a new one`() {
        start()
        wrapper.stop()
        await("closed") { server.answered.any { it.endsWith("/close 200") } }
        server.expire()
        val choices = wrapper.listenerChoices
        opens { main.launch { assertTrue(coordinator.resumeUnasked(account, "b", null)) } }
        assertOpened("in the car", "/b/f0", wrapper.currentPositionMs())
        assertTrue("stored", server.takes(signIn.accessToken))
        assertEquals(choices, wrapper.listenerChoices)
        assertFalse("$state", state is PlaybackState.Error)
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
            "a seek after a long pause, then play" to {
                pauseFor(60_000)
                server.expire()
                coordinator.seekTo(400.0)
                assertEquals("stays paused (beads_adagio-zd9v)", PlaybackState.Paused, state)
                opens { wrapper.resume() }
            },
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
        await("says why") { wrapper.pausedMessage.value != null }
        assertEquals(PlaybackState.Paused, state) // as iOS (beads_adagio-bi6n)
        val message = wrapper.pausedMessage.value.orEmpty()
        assertTrue("says why", message.isNotEmpty())
        assertFalse("without an address or token", listOf("abs.test", "access", "refresh").any { it in message })
        assertNothingOpens("down")
        assertEquals(200_000, wrapper.currentPositionMs())
        server.isDown = false
        opens { wrapper.togglePlayPause() }
        assertOpened("play", "/b/f0", 200_000)
    }

    @Test
    fun `after a refused refresh the next file waits at its place, says the session expired, and plays with a newer sign-in`() {
        val moves = mapOf<String, Pair<() -> Unit, Long>>(
            "the end of a file" to ({ time = 400_000; vlc(MediaPlayer.Event.EndReached) } to 0L),
            "a seek into another file" to ({ coordinator.seekTo(450.0) } to 50_000L),
        )
        for ((what, move) in moves) {
            start()
            val elsewhere = server.rotate()
            advance(21_000) // the player's periodic sync
            await("$what: refused") { "/auth/refresh 401" in server.answered }
            Thread.sleep(2_500) // the auth waits that long for a newer stored pair
            advance(0)
            move.first()
            await("$what: says why") { wrapper.pausedMessage.value != null }
            assertEquals(what, PlaybackState.Paused, state)
            assertEquals(what, "Your session expired. Please sign in again.", wrapper.pausedMessage.value)
            assertTrue("$what: still loaded", wrapper.playbackSource.value is PlaybackSource.Audiobook)
            assertEquals("$what: at its place", move.second, wrapper.currentPositionMs())
            assertNothingOpens(what)

            store(elsewhere) // say, the library refreshed it
            opens { wrapper.togglePlayPause() }
            assertOpened(what, "/b/f1", move.second)
        }
    }

    /** beads_adagio-9m6w, iOS openingFailed: loaded with no address at all, the book waits; each play asks again. */
    @Test
    fun `a file whose address can't be had waits paused at its place, says why on play, and play tries again`() {
        // beads_adagio-klx7, beads_adagio-bi6n: every failure stays paused with why, as iOS, not an error.
        val failures = mapOf(
            AudiobookshelfApiException.NoStreamUrl to "Could not build audiobook stream URL.",
            AudiobookshelfApiException.TimedOut to "The request timed out. Check your server address and network.",
            AudiobookshelfApiException.ServerError(500) to "Server error (HTTP 500).",
            AudiobookshelfApiException.ReauthRequired to "Your session expired. Please sign in again.",
        )
        for ((failure, message) in failures) {
            start()
            val source = wrapper.playbackSource.value as PlaybackSource.Audiobook
            var built: String? = null
            wrapper.freshAudiobookUrl = { built ?: throw failure }
            wrapper.playAudiobookFile("", source, 200_000, 1f, renewUrl = true, paused = true)
            assertEquals(message, PlaybackState.Paused, state)
            assertEquals(message, 200_000, wrapper.currentPositionMs())
            for (attempt in 1..2) {
                wrapper.togglePlayPause()
                await("$message: says so $attempt") { wrapper.pausedMessage.value != null }
                assertEquals(message, PlaybackState.Paused, state)
                assertEquals(message, wrapper.pausedMessage.value)
                assertTrue("$message: still loaded", wrapper.playbackSource.value is PlaybackSource.Audiobook)
                assertNothingOpens(message)
                assertEquals("$message: at its place", 200_000, wrapper.currentPositionMs())
            }
            built = "http://abs.test/b/f0?token=${signIn.accessToken}"
            opens { wrapper.togglePlayPause() }
            assertOpened(message, "/b/f0", 200_000)
        }
    }

    @Test
    fun `a server that never answers does not keep the book loading`() {
        start()
        cut()
        server.held = "/"
        wrapper.resume()
        assertEquals(PlaybackState.Buffering, state)
        advance(30_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("The request timed out. Check your server address and network.", wrapper.pausedMessage.value)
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
            assertEquals("$cutWhen", PlaybackState.Paused, state) // still the cut book's pause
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

    /** What libVLC makes of a seek whose request the server refuses: the stream just ends, at the target. */
    private fun seekFails(event: Int = MediaPlayer.Event.EndReached) {
        await("sought") { time == wrapper.currentPositionMs() }
        vlc(event)
    }

    @Test
    fun `a seek after the token expired goes on at its target by itself, once`() {
        val targets = listOf(230.0, 170.0, 385.0)
        for (target in targets) for (event in listOf(MediaPlayer.Event.EndReached, MediaPlayer.Event.EncounteredError)) {
            start()
            server.expire()
            coordinator.seekTo(target)
            opens { seekFails(event) }
            assertOpened("$target", "/b/f0", (target * 1000).toLong())
            assertFalse("no error", state is PlaybackState.Error)
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
            assertTrue("only once: $state", state is PlaybackState.Error)
            assertNothingElseOpens()
            assertEquals("the target stays the place", (target * 1000).toLong(), wrapper.currentPositionMs())
        }
    }

    @Test
    fun `a cut book that is chosen again without a signal still resumes when the network returns`() {
        /** Chooses [id], which fails as there is no signal. */
        fun fails(id: String) {
            server.isDown = true
            val choice = choose(id)
            await("$id failed") { choice.isCompleted }
            advance(0)
        }
        val cases = mapOf<String, () -> Unit>(
            "chosen after the cut" to { cut(); fails("b") },
            "chosen long after the cut" to { cut(); advance(6 * 60_000); fails("b") },
            "chosen after a pause" to { cut(); wrapper.pause(); fails("b") },
            "chosen after another book" to { cut(); fails("other"); fails("b") },
            "cut while it opens" to {
                server.held = "/play"
                val choice = choose("b")
                cut()
                server.isDown = true
                server.gate.countDown()
                await("failed") { choice.isCompleted }
                advance(0)
            },
            "chosen while the server is asked for an address" to {
                cut()
                server.held = "/"
                networkIsBack()
                assertEquals(PlaybackState.Buffering, state)
                val choice = choose("b")
                server.isDown = true
                server.gate.countDown()
                await("both failed") { choice.isCompleted && state !is PlaybackState.Buffering }
            },
        )
        val stays = cases.filter { (what, act) ->
            advance(60_000) // a cut right after the network changed is another case
            start()
            act()
            assertNothingOpens(what)
            server.isDown = false
            networkIsBack()
            repeat(40) { if (RecordingMedia.opened.isEmpty()) { Thread.sleep(10); advance(0) } }
            if (RecordingMedia.opened.isNotEmpty()) {
                assertOpened(what, "/b/f0", 200_000)
                assertEquals("$what: no pause holds", 0, wrapper.listenerPause)
            }
            RecordingMedia.opened.isEmpty()
        }
        assertEquals("not resumed", emptySet<String>(), stays.keys)

        advance(60_000)
        start()
        cut()
        fails("b")
        wrapper.pause()
        server.isDown = false
        networkIsBack()
        assertNothingOpens("paused after the try")

        advance(60_000)
        start()
        cut()
        fails("b")
        fails("other")
        server.isDown = false
        networkIsBack()
        assertNothingOpens("another book chosen last")
    }

    @Test
    fun `a book or track goes on after a long call although Android refuses the service`() {
        fun call() {
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            await("interrupted") { !vlcPlaying }
            vlc(MediaPlayer.Event.Paused)
            advance(60_000)
            refusesService = true
        }
        start()
        call()
        opens { focus(AudioManager.AUDIOFOCUS_GAIN) }
        assertOpened("book", "/b/f0", 200_000)
        hearTo(200_000)

        refusesService = false
        start()
        call()
        server.isDown = true
        focus(AudioManager.AUDIOFOCUS_GAIN)
        await("says why") { wrapper.pausedMessage.value != null }
        assertEquals(PlaybackState.Paused, state)
        assertEquals("without the server too", 200_000, wrapper.currentPositionMs())

        refusesService = false
        server.isDown = false
        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        hearTo(90_000)
        call()
        opens { focus(AudioManager.AUDIOFOCUS_GAIN) }
        assertEquals("music", 90_000, wrapper.currentPositionMs())
        hearTo(90_000)
    }

    private fun assertNothingElseOpens() {
        RecordingMedia.opened.clear()
        assertNothingOpens("after that")
    }

    @Test
    fun `several quick seeks after the token expired end at the last target`() {
        start()
        server.expire()
        server.held = "/api/libraries"
        coordinator.seekTo(230.0)
        coordinator.seekTo(260.0)
        seekFails()
        assertEquals(PlaybackState.Buffering, state)
        coordinator.seekTo(290.0)
        coordinator.seekTo(150.0)
        opens { server.gate.countDown() }
        assertOpened("the last", "/b/f0", 150_000)
        // It plays there, and the next seek has its own attempt.
        time = 150_000
        hearTo(160_000)
        played += 100
        server.expire()
        RecordingMedia.opened.clear()
        coordinator.seekTo(190.0)
        opens { seekFails() }
        assertOpened("again", "/b/f0", 190_000)
    }

    @Test
    fun `a seek that works opens nothing, and a cut after it is a cut`() {
        start()
        coordinator.seekTo(230.0)
        await("sought") { time == 230_000L }
        assertNothingOpens("the token is good")
        assertEquals(PlaybackState.Playing, state)
        played += 60
        time = 240_000
        cut()
        assertNothingOpens("cut")
        assertEquals(240_000, wrapper.currentPositionMs())
    }

    @Test
    fun `music that fails after a seek in a book is not opened again`() {
        start()
        coordinator.seekTo(230.0)
        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        played = 0
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        assertTrue("$state", state is PlaybackState.Error)
        RecordingMedia.opened.clear()
        assertNothingOpens("music")
    }

    @Test
    fun `without the server a seek waits paused with why, once, with its target as the place`() {
        start()
        server.isDown = true
        coordinator.seekTo(230.0)
        seekFails()
        await("says why") { wrapper.pausedMessage.value != null }
        assertNothingOpens("down")
        assertEquals(PlaybackState.Paused, state)
        assertEquals(230_000, wrapper.currentPositionMs())
    }

    @Test
    fun `pause, stop or another choice after a seek wins`() {
        val actions = mapOf<String, () -> Unit>(
            "pause" to { wrapper.pause() },
            "stop" to { wrapper.stop() },
            "a choice" to { server.held = "/bad/play"; choose("bad") },
        )
        for (whenDone in listOf("before it fails", "while the server is asked")) for ((what, act) in actions) {
            start()
            server.expire()
            coordinator.seekTo(230.0)
            await("sought") { time == 230_000L }
            if (whenDone == "before it fails") {
                act()
                vlc(MediaPlayer.Event.EndReached)
            } else {
                server.held = "/api/"
                vlc(MediaPlayer.Event.EndReached)
                assertEquals(PlaybackState.Buffering, state)
                act()
            }
            assertNothingOpens("$what $whenDone")
            assertFalse("$what $whenDone", state is PlaybackState.Buffering)
            server.gate.countDown()
            assertNothingOpens("$what $whenDone, later")
            if (what == "stop") continue
            assertEquals("$what $whenDone", 230_000, wrapper.currentPositionMs())
            opens { wrapper.resume() }
            assertOpened("$what $whenDone, play", "/b/f0", 230_000)
        }
    }

    /** The library's API, as the app makes it. */
    private fun library(): AudiobookshelfApi {
        val manager = mockk<AccountManager>(relaxed = true) {
            every { accounts } returns stored
            coEvery { updateAccountTokens(any(), any(), any()) } answers { store(thirdArg()) }
        }
        return AudiobookshelfApiProvider(manager) { _, _, _, tokens, onChanged -> api(tokens, onChanged) }.apiFrom(stored.value)!!
    }

    private fun loads(what: String, api: AudiobookshelfApi) {
        val load = main.async(Dispatchers.IO) { runCatching { api.getLibraries() } }
        await(what) { load.isCompleted }
        val error = runBlocking { withTimeout(1_000) { load.await() } }.exceptionOrNull()
        assertEquals(what, null, error?.javaClass?.simpleName)
    }

    @Test
    fun `the library still loads after the player refreshed the sign-in first, and the player after the library`() {
        start()
        val library = library()
        repeat(2) {
            server.expire()
            advance(21_000) // the player's periodic sync
            await("the player refreshed") { server.takes(signIn.accessToken) }
            loads("library", library)
            server.expire()
            loads("library first", library)
            await("stored") { server.takes(signIn.accessToken) }
            server.answered.clear()
            advance(21_000)
            await("the player synced") { "/api/session/s-b/sync 200" in server.answered }
        }
        assertFalse("nothing was refused", "/auth/refresh 401" in server.answered)
    }

    @Test
    fun `when both refresh at the same time, both go on`() {
        start()
        val library = library()
        server.expire()
        server.held = "/auth/refresh"
        val load = main.async(Dispatchers.IO) { runCatching { library.getLibraries() } }
        advance(21_000)
        await("both refused") { server.answered.count { it.endsWith(" 401") } >= 2 }
        Thread.sleep(100)
        server.gate.countDown()
        await("one refresh refused") { "/auth/refresh 401" in server.answered }
        await("library") { load.isCompleted }
        assertTrue("the library", runBlocking { withTimeout(1_000) { load.await() } }.isSuccess)
        await("the player") { "/api/session/s-b/sync 200" in server.answered }
        assertTrue("stored", server.takes(signIn.accessToken))
    }

    @Test
    fun `requests that start together all succeed when the held and the stored tokens have both expired`() {
        for (count in listOf(2, 4)) {
            // The library, after the player refreshed.
            start()
            val library = library()
            server.expire()
            advance(21_000)
            await("the player refreshed") { server.takes(signIn.accessToken) }
            server.expire()
            server.arrived.clear()
            server.held = "/api/libraries"
            val loads = List(count) { main.async(Dispatchers.IO) { runCatching { library.getLibraries() } } }
            await("all asked") { server.arrived.count { it == "/api/libraries" } == count }
            server.gate.countDown()
            await("answered") { loads.all { it.isCompleted } }
            val errors = loads.mapNotNull { load -> runBlocking { withTimeout(1_000) { load.await() } }.exceptionOrNull()?.message }
            assertEquals("library, $count", emptyList<String>(), errors)
            assertTrue("stored", server.takes(signIn.accessToken))

            // The player, after the library refreshed: each seek into another file syncs and asks for an address.
            start()
            server.expire()
            loads("library", library())
            server.expire()
            server.arrived.clear()
            server.answered.clear()
            server.held = "/api/"
            val targets = listOf(450.0, 100.0).take(count / 2)
            opens {
                targets.forEach(coordinator::seekTo)
                // A seek's sync waits for the one before it (beads_adagio-utgc): one held sync, every address.
                await("all asked") { server.arrived.size == 1 + targets.size }
                server.gate.countDown()
            }
            assertOpened("player, $count", if (count == 2) "/b/f1" else "/b/f0", if (count == 2) 50_000 else 100_000)
            await("synced") { server.places.size == count / 2 }
        }
    }

    @Test
    fun `a download is opened again without the server`() {
        val file = AbsAudioTrack(0, 0.0, 400.0, null, "file:///f0.m4b")
        start(offline = mockk(relaxed = true) {
            coEvery { completeBook(any(), any()) } returns OfflineAudiobook("b", "B", null, null, 0.0, AudiobookTimeline(listOf(file), emptyList()), "a")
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
