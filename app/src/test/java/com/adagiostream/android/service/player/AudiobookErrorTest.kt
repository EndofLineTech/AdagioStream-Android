package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.CountDownLatch

/**
 * beads_adagio-xp98: a book file libVLC can't play fails as on iOS (AudioPlayerService.swift `.error`:
 * `audiobookSession != nil, neverPlayedAudio` -> failNeverPlayed), keeps the listening place, and Play opens it there again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AudiobookErrorTest : FakeVlcTest() {
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns MutableStateFlow(false)
        every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    }
    private var ended = 0

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast).also { it.onAudiobookFileEnded = { ended++ } }

    private val book = PlaybackSource.Audiobook("book", "Book", null, null, 400.0, null, fileStartSeconds = 0.0, fileEndSeconds = 400.0)
    private val other = book.copy(libraryItemId = "other", bookTitle = "Other")
    private fun open(source: PlaybackSource.Audiobook = book) = opens { wrapper.playAudiobookFile("http://127.0.0.1/b", source, 42_000, 1f) }

    private fun assertFailedAndResumable(message: String, placeMs: Long) {
        assertEquals(PlaybackState.Error(message), state)
        assertEquals(placeMs, wrapper.currentPositionMs())
        assertEquals(0, ended)
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(placeMs, wrapper.currentPositionMs())
    }

    @Test
    fun `a book file that fails before Opening fails, not Buffering, and Play opens it at the same place`() {
        open()
        vlc(MediaPlayer.Event.EncounteredError)
        assertFailedAndResumable(NEVER_PLAYED_MESSAGE, 42_000)
    }

    @Test
    fun `a book file that fails while opening fails the same way`() {
        open()
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        assertFailedAndResumable(NEVER_PLAYED_MESSAGE, 42_000)
    }

    @Test
    fun `a book file that fails mid-play keeps the place it reached`() {
        open()
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 50
        time = 60_000
        vlc(MediaPlayer.Event.EncounteredError)
        assertFailedAndResumable(PLAYBACK_ERROR_MESSAGE, 60_000)
    }

    @Test
    fun `a late error from the book that was left does not fail the new one`() {
        open()
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        val hold = CountDownLatch(1)
        wrapper.playerThread.run("test") { hold.await() } // the left book's stop can't finish yet
        wrapper.playAudiobookFile("http://127.0.0.1/o", other, 0, 1f)
        vlc(MediaPlayer.Event.EncounteredError) // the left book's, before the stop boundary
        assertEquals(PlaybackState.Buffering, state)
        val before = plays.get()
        hold.countDown()
        await("other opened") { plays.get() > before }
        assertEquals(PlaybackState.Buffering, state)
    }
}
