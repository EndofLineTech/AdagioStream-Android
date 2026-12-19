package com.adagiostream.android.service.player

import android.os.Looper
import androidx.media3.common.Player
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * beads_adagio-ir7.12 (port of iOS aqz.3 RemoteCommandConfigurator tests): pins
 * the media-session command set and next/prev/seek/stop routing per source,
 * driven through the public Player API so handleSeek/handleStop wiring is covered.
 *
 * iOS divergence (PO decision pending): iOS enables the scrubber for library only;
 * Android also allows positional seek for audiobooks. Pinned as-is here.
 */
@RunWith(RobolectricTestRunner::class)
class SessionCommandRoutingTest {

    private val radioA = Channel(id = "a", name = "A", streamURL = "http://a", group = "G")
    private val radioB = Channel(id = "b", name = "B", streamURL = "http://b", group = "G")
    private val music = mockk<MusicPlaybackCoordinator>(relaxed = true) {
        every { nowPlayingArtworkUrl } returns MutableStateFlow(null)
        every { nowPlayingAlbumTitle } returns MutableStateFlow(null)
    }
    private val books = mockk<AudiobookPlaybackCoordinator>(relaxed = true) {
        every { speed } returns 1.0f
    }

    private fun player(source: PlaybackSource, channel: Channel? = null): Pair<VLCSessionPlayer, VLCPlayerWrapper> {
        val wrapper = mockk<VLCPlayerWrapper>(relaxed = true) {
            every { playbackSource } returns MutableStateFlow(source)
            every { playbackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Playing)
            every { currentChannel } returns MutableStateFlow(channel)
            every { timeShiftStatus } returns MutableStateFlow<TimeShiftStatus?>(null)
            every { channelList } returns MutableStateFlow(listOf(radioA, radioB))
        }
        val p = VLCSessionPlayer(wrapper, coordinator = music, audiobookCoordinator = books)
        shadowOf(Looper.getMainLooper()).idle()
        return p to wrapper
    }

    private val base = listOf(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
        Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_METADATA,
    )

    private fun commands(p: Player) = (0 until p.availableCommands.size()).map { p.availableCommands.get(it) }.toSet()

    @Test
    fun `radio - base commands, next-prev cycle channels, no seek, stop stops`() {
        val (p, w) = player(PlaybackSource.Radio(radioA), radioA)
        assertEquals(base.toSet(), commands(p))

        p.seekToNext()
        p.seekToPrevious()
        p.seekTo(5_000) // not available: Media3 drops it
        p.stop()
        shadowOf(Looper.getMainLooper()).idle()

        verify(exactly = 1) { w.playNext() }
        verify(exactly = 1) { w.playPrevious() }
        verify(exactly = 0) { w.seekToPositionMs(any()) }
        verify(exactly = 0) { w.play(any()) }
        verify(exactly = 0) { music.next(); music.previous(); books.nextChapter(); books.previousChapter() }
        verify(exactly = 1) { w.stop() }
    }

    /** parity-t68.41: Media3 must still pass the press on at the ends of the list, where the player wraps. */
    @Test
    fun `radio - next on the last channel and previous on the first reach the player`() {
        val (last, w1) = player(PlaybackSource.Radio(radioB), radioB)
        last.seekToNext()
        last.seekToNextMediaItem()
        verify(exactly = 2) { w1.playNext() }

        val (first, w2) = player(PlaybackSource.Radio(radioA), radioA)
        first.seekToPrevious()
        first.seekToPreviousMediaItem()
        verify(exactly = 2) { w2.playPrevious() }
    }

    @Test
    fun `library - queue next-prev, positional seek, shuffle-repeat, stop stops`() {
        val (p, w) = player(PlaybackSource.Library(TestFixtures.makeTracks(3), index = 1))
        assertEquals(
            base.toSet() + setOf(
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE, Player.COMMAND_SET_SHUFFLE_MODE, Player.COMMAND_SET_REPEAT_MODE,
            ),
            commands(p),
        )

        p.seekToNext()
        p.seekToPrevious()
        p.seekTo(5_000)
        p.stop()
        shadowOf(Looper.getMainLooper()).idle()

        verify(exactly = 1) { music.next() }
        verify(exactly = 1) { music.previous() }
        verify(exactly = 1) { w.seekToPositionMs(5_000) }
        verify(exactly = 0) { w.playNext(); w.playPrevious(); books.nextChapter(); books.previousChapter() }
        verify(exactly = 1) { w.stop() }
    }

    @Test
    fun `audiobook - chapter skip, book-global seek, speed, stop stops`() {
        val (p, w) = player(PlaybackSource.Audiobook("book-1", "Book", null, "Ch 1", 3600.0, null))
        assertEquals(
            base.toSet() + setOf(
                // Diverges from iOS (library-only scrubber) — PO decision pending.
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE, Player.COMMAND_SET_SPEED_AND_PITCH,
            ),
            commands(p),
        )

        p.seekToNext()
        p.seekToPrevious()
        p.seekTo(5_000)
        p.stop()
        shadowOf(Looper.getMainLooper()).idle()

        verify(exactly = 1) { books.nextChapter() }
        verify(exactly = 1) { books.previousChapter() }
        verify(exactly = 1) { books.seekTo(5.0) }
        verify(exactly = 0) { w.seekToPositionMs(any()); w.playNext(); w.playPrevious(); music.next(); music.previous() }
        verify(exactly = 1) { w.stop() }
    }
}
