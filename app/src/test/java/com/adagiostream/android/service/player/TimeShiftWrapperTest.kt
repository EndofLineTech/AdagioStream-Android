package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.videolan.libvlc.MediaPlayer

/** beads_adagio-6ir: pausing, resuming and discarding the time-shift buffer, through the production wrapper. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TimeShiftWrapperTest : FakeVlcTest() {
    override fun createWrapper(): VLCPlayerWrapper {
        val cast = mockk<CastManager>(relaxed = true) {
            every { isCasting } returns MutableStateFlow(false)
            every { remotePlaybackState } returns MutableStateFlow(PlaybackState.Idle)
        }
        return VLCPlayerWrapper(context, 1, cast)
    }

    // ---- cleanup (E3, E7, E8) ----------------------------------------------

    private fun assertDiscardedBy(action: () -> Unit) {
        playLive()
        pauseAndCapture(5)
        assertEquals(1, bufferDirs)
        assertTrue("captures with the screen off", wakeLockHeld)
        assertTrue(wrapper.needsForegroundWhilePaused)
        action()
        await("files deleted") { bufferDirs == 0 }
        assertNull(status)
        assertFalse(wakeLockHeld)
        assertFalse(wrapper.needsForegroundWhilePaused)
        assertEquals("capture disconnected", -1, live.sockets.last().getInputStream().read())
    }

    @Test fun `another channel discards the buffer`() = assertDiscardedBy { wrapper.play(channel("b", live.url)) }

    @Test fun `a library track discards the buffer`() =
        assertDiscardedBy { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }

    @Test fun `stop discards the buffer`() = assertDiscardedBy { wrapper.stop() }

    @Test fun `the sleep timer's pause discards the buffer`() = assertDiscardedBy { wrapper.pause(buffer = false) }

    @Test
    fun `the idle limit discards the buffer and the next play is live`() {
        assertDiscardedBy { advance(TimeShiftPolicy.IDLE_LIMIT_MS) }
        assertEquals(PlaybackState.Paused, state)
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
    }

    // ---- resuming ----------------------------------------------------------

    @Test
    fun `the capture wake lock is released on resume`() {
        playLive()
        pauseAndCapture(5)
        assertTrue(wakeLockHeld)
        resumeBehind()
        assertFalse(wakeLockHeld)
        assertFalse(wrapper.needsForegroundWhilePaused)
    }

    private fun assertRejoinsLiveAfter(endEvent: Int) {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        opens { vlc(endEvent) }
        assertEquals(PlaybackState.Buffering, state)
        assertNull(status)
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertEquals(TimeShiftEvent.BackToLive, events.last())
    }

    @Test fun `the end of the buffer rejoins live`() = assertRejoinsLiveAfter(MediaPlayer.Event.EndReached)

    @Test fun `an error in the buffer rejoins live`() = assertRejoinsLiveAfter(MediaPlayer.Event.EncounteredError)

    @Test
    fun `pausing before the buffer's Opening event still lets a later drop rejoin live`() {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        vlcPlaying = true // libVLC is already playing; its events haven't reached Main yet
        wrapper.pause()
        vlc(MediaPlayer.Event.Opening)
        vlcPlaying = false
        advance(2_000)
        wrapper.resume()
        vlc(MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.CatchingUp, state)
        opens { vlc(MediaPlayer.Event.EndReached) }
        assertEquals(PlaybackState.Buffering, state)
    }

    @Test
    fun `pausing again keeps what is left of a frozen buffer, however long ago it froze`() {
        playLive()
        pauseAndCapture(30)
        live.close()
        await("frozen") { !capturing() } // it retries after 2 s, then gives up
        advance(1_000)
        assertEquals(30_000.0, status!!.ms.toDouble(), 2_000.0)
        advance(5 * 60_000)
        resumeBehind()
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals("the shown delay is capped", TimeShiftStatus(Mode.Behind, 120_000), status)
        advance(5_000)

        wrapper.pause()
        advance(2_000)
        assertEquals(Mode.Paused, status?.mode)
        assertEquals("5 s of it was heard", 25_000.0, status!!.ms.toDouble(), 2_000.0)
        assertEquals(1, bufferDirs)
    }

    private fun capturing() = Thread.getAllStackTraces().keys.any { it.name == "timeshift-capture" && it.isAlive }

    // ---- what can be captured ----------------------------------------------

    @Test
    fun `unencoded credentials in the URL don't stop the capture`() {
        playLive(channel("x", live.url.removeSuffix("/live") + "/live/me too/p|w^1%/7.mp3"))
        pauseAndCapture(3)
        resumeBehind()
    }

    @Test
    fun `a stream that isn't http is plain Paused and plays live`() {
        playLive(channel("r", "rtsp://127.0.0.1/x"))
        wrapper.pause()
        advance(1_000)
        await("given up") { advance(1_000); !wakeLockHeld }
        assertEquals(PlaybackState.Paused, state)
        assertNull(status)
        assertEquals(0, live.sockets.size)
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
    }
}
