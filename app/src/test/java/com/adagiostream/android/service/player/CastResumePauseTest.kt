package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.testutil.TestFixtures
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * v41, 81t: on resume the SDK's new client has no media session until its first status, and a pause sent
 * before then fails quietly. The pause waits for that status, which must not read as playing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CastResumePauseTest {
    private var status: MediaStatus? = null
    private var pausesArrived = 0
    /** As the SDK's client: one entry per registration, so registering twice fires twice. */
    private val callbacks = mutableListOf<RemoteMediaClient.Callback>()
    private val client = mockk<RemoteMediaClient>(relaxed = true) {
        every { mediaStatus } answers { status }
        every { playerState } answers { status?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN }
        every { registerCallback(any()) } answers { callbacks += firstArg<RemoteMediaClient.Callback>() }
        every { unregisterCallback(any()) } answers { callbacks -= firstArg<RemoteMediaClient.Callback>() }
        every { pause() } answers { if (status != null) pausesArrived++; mockk(relaxed = true) }
    }
    private val session = mockk<CastSession>(relaxed = true) { every { remoteMediaClient } returns client }
    private val cast = CastManager(RuntimeEnvironment.getApplication())

    private fun statusArrives(playerState: Int) {
        status = mockk(relaxed = true) { every { this@mockk.playerState } returns playerState }
        callbacks.toList().forEach { it.onStatusUpdated() }
    }

    @Test
    fun `a pending pause goes out with the first status, not before, and that status is not read as playing`() {
        cast.onCastSessionResumed = { cast.pauseOnFirstStatus() }
        cast.sessionManagerListener.onSessionResumed(session, true)
        verify(exactly = 0) { client.pause() }
        verify(exactly = 1) { client.requestStatus() } // the status it waits for, asked for

        statusArrives(MediaStatus.PLAYER_STATE_PLAYING)
        assertEquals(1, pausesArrived)
        assertEquals(PlaybackState.Idle, cast.remotePlaybackState.value)

        statusArrives(MediaStatus.PLAYER_STATE_PAUSED)
        assertEquals(PlaybackState.Paused, cast.remotePlaybackState.value)
        statusArrives(MediaStatus.PLAYER_STATE_PLAYING) // the listener plays it from the receiver
        assertEquals(1, pausesArrived)
        assertEquals(PlaybackState.Playing, cast.remotePlaybackState.value)
    }

    @Test
    fun `a resumed session that plays on sends no pause`() {
        cast.sessionManagerListener.onSessionResumed(session, true)
        statusArrives(MediaStatus.PLAYER_STATE_PLAYING)
        verify(exactly = 0) { client.pause() }
        assertEquals(PlaybackState.Playing, cast.remotePlaybackState.value)
    }

    private fun assertNoPause() {
        statusArrives(MediaStatus.PLAYER_STATE_PLAYING)
        verify(exactly = 0) { client.pause() }
        assertEquals(PlaybackState.Playing, cast.remotePlaybackState.value)
    }

    @Test
    fun `a load drops a pending pause`() {
        cast.onCastSessionResumed = { cast.pauseOnFirstStatus() }
        cast.sessionManagerListener.onSessionResumed(session, true)
        cast.loadMedia(TestFixtures.makeChannel(), "http://127.0.0.1/s")
        assertNoPause()
    }

    @Test
    fun `the session's end drops a pending pause`() {
        cast.onCastSessionResumed = { cast.pauseOnFirstStatus() }
        cast.sessionManagerListener.onSessionResumed(session, true)
        cast.sessionManagerListener.onSessionEnded(session, 0)
        cast.sessionManagerListener.onSessionStarted(session, "s2") // the same client again
        assertNoPause()
    }

    @Test
    fun `a client the SDK hands over twice does not pass the playing status on after the pause`() {
        cast.sessionManagerListener.onSessionStarted(session, "s1")
        cast.onCastSessionResumed = { cast.pauseOnFirstStatus() }
        cast.sessionManagerListener.onSessionResumed(session, true) // the same client, registered again
        statusArrives(MediaStatus.PLAYER_STATE_PLAYING)
        assertEquals(1, pausesArrived)
        assertEquals(PlaybackState.Idle, cast.remotePlaybackState.value)
    }
}
