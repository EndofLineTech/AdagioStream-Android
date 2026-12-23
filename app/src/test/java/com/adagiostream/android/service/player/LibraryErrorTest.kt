package com.adagiostream.android.service.player

import android.app.Application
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

/**
 * beads_adagio-baw.8: a library track libVLC can't play stops with an error, as on iOS
 * (AudioPlayerService.swift `.error`: halt, "Stream playback error", never advance()).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LibraryErrorTest : FakeVlcTest() {
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns MutableStateFlow(false)
        every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    }
    private var ended = 0

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast).also { it.onLibraryTrackEnded = { ended++ } }

    private val tracks = TestFixtures.makeTracks(3)
    private fun playTrack(index: Int) = opens { wrapper.playLibraryTrack("http://127.0.0.1/t$index", PlaybackSource.Library(tracks, index), 0) }

    @Test
    fun `a track that fails before Opening stops with an error, not Buffering`() {
        playTrack(0)
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Error(NEVER_PLAYED_MESSAGE), state)
        assertEquals(0, ended)
    }

    @Test
    fun `a track that fails while opening stops with an error`() {
        playTrack(0)
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Error(NEVER_PLAYED_MESSAGE), state)
        assertEquals(0, ended)
    }

    @Test
    fun `a track that fails mid-play stops with the playback error`() {
        playTrack(0)
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 5
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Error(PLAYBACK_ERROR_MESSAGE), state)
        assertEquals(0, ended)
    }
}
