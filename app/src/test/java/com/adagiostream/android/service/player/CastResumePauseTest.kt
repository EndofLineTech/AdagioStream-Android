package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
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
    private val callback = slot<RemoteMediaClient.Callback>()
    private val client = mockk<RemoteMediaClient>(relaxed = true) {
        every { mediaStatus } answers { status }
        every { playerState } answers { status?.playerState ?: MediaStatus.PLAYER_STATE_UNKNOWN }
        every { registerCallback(capture(callback)) } answers { }
        every { pause() } answers { if (status != null) pausesArrived++; mockk(relaxed = true) }
    }
    private val session = mockk<CastSession>(relaxed = true) { every { remoteMediaClient } returns client }
    private val cast = CastManager(RuntimeEnvironment.getApplication())

    private fun statusArrives(playerState: Int) {
        status = mockk(relaxed = true) { every { this@mockk.playerState } returns playerState }
        callback.captured.onStatusUpdated()
    }

    @Test
    fun `a pending pause goes out with the first status, not before, and that status is not read as playing`() {
        cast.onCastSessionResumed = { cast.pauseOnFirstStatus() }
        cast.sessionManagerListener.onSessionResumed(session, true)
        verify(exactly = 0) { client.pause() }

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
}
