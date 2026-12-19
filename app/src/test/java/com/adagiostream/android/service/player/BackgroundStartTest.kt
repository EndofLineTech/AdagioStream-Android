package com.adagiostream.android.service.player

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.videolan.libvlc.MediaPlayer

/** parity-t68.14: in the car a resume starts with the app in the background, where Android may refuse the service. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackgroundStartTest : FakeVlcTest() {
    override fun createWrapper() = VLCPlayerWrapper(
        object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName = throw IllegalStateException("not allowed")
        },
        1,
        mockk(relaxed = true) {
            every { isCasting } returns MutableStateFlow(false)
            every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
        },
    )

    @Test
    fun `a book and a track play though the service start is refused`() {
        opens { wrapper.playAudiobookFile("http://127.0.0.1/b", PlaybackSource.Audiobook("b", "B", null, null, 400.0, null), 0, 1f) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)

        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
    }
}
