package com.adagiostream.android.service.player

import android.app.Application
import android.os.Looper
import android.os.PowerManager
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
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
import java.io.File
import java.time.Duration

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
    private var listener: MediaPlayer.EventListener? = null
    private val player = mockk<MediaPlayer>(relaxed = true) {
        every { setEventListener(any()) } answers { listener = firstArg() }
        every { isPlaying } answers { vlcPlaying }
        every { media } returns null
        every { stop() } answers { vlcPlaying = false }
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
        scope.launch { wrapper.timeShiftEvents.collect { events += it } }
    }

    @After
    open fun tearDown() {
        wrapper.release()
        scope.cancel()
        live.close()
        unmockkObject(VlcFactory)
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

    protected fun vlc(vararg types: Int) {
        for (type in types) {
            if (type == MediaPlayer.Event.Playing) vlcPlaying = true
            if (type == MediaPlayer.Event.EndReached || type == MediaPlayer.Event.EncounteredError) vlcPlaying = false
            val event = MediaPlayer.Event::class.java.getDeclaredConstructor(Int::class.java).apply { isAccessible = true }.newInstance(type)
            listener!!.onEvent(event)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** Runs [action] and waits until it has made the player open a medium. */
    protected fun opens(action: () -> Unit) {
        var plays = 0
        every { player.play() } answers { plays++; Unit }
        action()
        await("media opened") { plays > 0 }
        // The stop's boundary was posted before the open ran, so events count from here.
        shadowOf(Looper.getMainLooper()).idle()
    }

    protected fun playLive(channel: Channel = station) {
        opens { wrapper.play(channel) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
    }

    /** Pauses live radio and captures [seconds] of it. */
    protected fun pauseAndCapture(seconds: Int) {
        val connections = live.sockets.size
        wrapper.pause()
        advance(1_000) // the grace second
        await("capture connects") { live.sockets.size == connections + 1 }
        repeat(seconds) {
            live.send(mp3Frames(10))
            advance(1_000)
            Thread.sleep(10)
        }
        await("saved") { (status?.ms ?: 0) >= seconds * 1_000L || run { advance(1_000); false } } // the capture thread may lag
    }

    protected fun resumeBehind() {
        opens { wrapper.resume() }
        assertEquals(PlaybackState.CatchingUp, state)
    }
}
