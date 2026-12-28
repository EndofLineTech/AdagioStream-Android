package com.adagiostream.android.service.player

import android.app.Application
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Looper
import android.os.PowerManager
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * beads_adagio-6ir: a real [VLCPlayerWrapper] and [TimeShiftBuffer] around a fake MediaPlayer, whose
 * events each test sends by hand. Instrumenting org.videolan turns its native methods into no-ops.
 * What libVLC itself does is covered on a device, by TimeShiftPlaybackTest.
 */
@Config(instrumentedPackages = ["org.videolan"])
abstract class FakeVlcTest {
    protected val context: Application = RuntimeEnvironment.getApplication()
    internal val live = LiveServer()
    protected val station = channel("a", live.url)
    protected var vlcPlaying = false
    /** Audio buffers the current player has put out: 0 = not heard yet. */
    protected var played = 0
    protected var read = 0
    /** The player's position, and the volume last set on it. */
    @Volatile protected var time = 0L
    @Volatile protected var volume = 100
    /** What the player knows of the file's length; 0 = nothing. */
    @Volatile protected var length = 0L
    /** Called on the player's thread. */
    @Volatile protected var onVolume: (Int) -> Unit = {}
    private val media = mockk<IMedia>(relaxed = true) {
        every { stats } answers { IMedia.Stats(read, 0f, 0, 0f, 0, 0, 0, 0, 0, 0, played, 0, 0, 0, 0f) }
    }
    private var listener: MediaPlayer.EventListener? = null
    /** Calls to the player: opening and un-pausing both play. */
    protected val plays = AtomicInteger()
    protected val stops = AtomicInteger()
    private val player = mockk<MediaPlayer>(relaxed = true) {
        every { setEventListener(any()) } answers { listener = firstArg() }
        every { isPlaying } answers { vlcPlaying }
        every { media } returns this@FakeVlcTest.media
        every { time } answers { this@FakeVlcTest.time }
        every { length } answers { this@FakeVlcTest.length }
        every { time = any() } answers { this@FakeVlcTest.time = firstArg(); 0L }
        every { setVolume(any()) } answers { this@FakeVlcTest.volume = firstArg(); onVolume(firstArg()); 0 }
        every { play() } answers { plays.incrementAndGet(); Unit }
        every { stop() } answers { stops.incrementAndGet(); vlcPlaying = false }
        every { pause() } answers { vlcPlaying = false }
    }
    protected val events = mutableListOf<TimeShiftEvent>()
    private val scope = CoroutineScope(Dispatchers.Main)
    protected lateinit var wrapper: VLCPlayerWrapper

    protected abstract fun createWrapper(): VLCPlayerWrapper

    protected fun channel(id: String, url: String) = Channel(id = id, name = id, streamURL = url, group = "g")

    @Before
    fun setUp() {
        mockkObject(VlcFactory)
        every { VlcFactory.libVLC(any(), any()) } returns mockk(relaxed = true)
        every { VlcFactory.mediaPlayer(any()) } returns player
        wrapper = createWrapper()
        wrapper.probeServer = { 200 } // the station's server answers; StationConnectTest covers the real check
        scope.launch { wrapper.timeShiftEvents.collect { events += it } }
    }

    @After
    open fun tearDown() {
        wrapper.release()
        scope.cancel()
        live.close()
        unmockkObject(VlcFactory)
        clearMocks(player, media, answers = false) // every recorded call holds a stack trace, and the suite's heap is nearly full
    }

    protected val state get() = wrapper.playbackState.value
    protected val status get() = wrapper.timeShiftStatus.value
    protected val wakeLockHeld get() = ShadowPowerManager.getLatestWakeLock().isHeld
    protected val bufferDirs get() = File(context.cacheDir, "timeshift").list().orEmpty().size
    protected fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    /** Runs Main until [condition], giving the player, capture and feeder threads real time to act. */
    protected fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            check(System.nanoTime() < deadline) { "timed out: $what (state=$state status=$status events=$events)" }
            Thread.sleep(5)
        }
    }

    /**
     * Waits until the player thread has run every command queued so far. [volume] is set there, not on
     * Main, so a read without this can see a value from a few ticks back (beads_adagio-1g50).
     */
    protected fun settlePlayer() {
        val done = CountDownLatch(1)
        wrapper.playerThread.run("test") { done.countDown() }
        check(done.await(10, TimeUnit.SECONDS)) { "the player thread is stuck" }
    }

    protected fun focus(change: Int) {
        val request: AudioFocusRequest = shadowOf(context.getSystemService(AudioManager::class.java)).lastAudioFocusRequest.audioFocusRequest
        val listener = AudioFocusRequest::class.java.getMethod("getOnAudioFocusChangeListener").invoke(request)
        (listener as AudioManager.OnAudioFocusChangeListener).onAudioFocusChange(change)
        advance(0)
    }

    protected fun networkIsBack() {
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.forEach { it.onAvailable(mockk(relaxed = true)) }
        advance(0)
    }

    protected fun vlc(vararg types: Int) {
        for (type in types) {
            if (type == MediaPlayer.Event.Playing) vlcPlaying = true
            if (type == MediaPlayer.Event.Opening) played = 0
            if (type == MediaPlayer.Event.EndReached || type == MediaPlayer.Event.EncounteredError) vlcPlaying = false
            val event = MediaPlayer.Event::class.java.getDeclaredConstructor(Int::class.java).apply { isAccessible = true }.newInstance(type)
            listener!!.onEvent(event)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs [action] and waits until it has made the player open a medium. */
    protected fun opens(action: () -> Unit) {
        // An open queued before may still be playing on the player thread, superseded since: it must not count.
        settlePlayer()
        val before = plays.get()
        action()
        await("media opened") { plays.get() > before }
        // The stop's boundary was posted before the open ran, so events count from here.
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Starts [channel] up to the player opening it. On the buffered path that takes audio from the station. */
    protected fun startLive(channel: Channel = station) {
        val connections = live.sockets.size
        opens {
            wrapper.play(channel)
            if (channel.streamURL.startsWith(live.url.removeSuffix("/live"))) {
                advance(2_000) // the debounce, if any
                await("station connected") { live.sockets.size == connections + 1 }
                live.send(mp3Frames(10))
            }
        }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
    }

    protected fun playLive(channel: Channel = station) {
        startLive(channel)
        played = 1
        assertEquals(PlaybackState.Playing, state)
    }

    /** [seconds] of broadcast. */
    protected fun air(seconds: Int) = repeat(seconds) {
        live.send(mp3Frames(10))
        advance(1_000)
        Thread.sleep(10)
    }

    /** Pauses live radio and captures [seconds] of it. */
    protected fun pauseAndCapture(seconds: Int) {
        wrapper.pause()
        air(seconds)
        await("saved") { (status?.ms ?: 0) >= minOf(seconds * 1_000L, TimeShiftPolicy.WINDOW_MS) || run { advance(1_000); false } } // the capture thread may lag
    }

    /** Resumes the paused player, which libVLC does without opening anything. */
    protected fun resumeBehind() {
        wrapper.resume()
        assertEquals(PlaybackState.CatchingUp, state)
    }
}
