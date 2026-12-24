package com.adagiostream.android.ui.components

import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.STARTS_AFTER_CALL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** beads_adagio-ir7.15.1: one mini player for radio, library and audiobook (iOS MiniPlayerView parity). */
class MiniPlayerContentTest {

    private val channel = Channel(id = "c1", name = "Jazz FM", streamURL = "http://x/s", group = "Radio")
    private val track = Track(id = "t1", albumId = "a1", artistId = "ar1", title = "So What", artist = "Miles Davis", updatedAt = 0)
    private val library = PlaybackSource.Library(listOf(track), 0)
    private val book = PlaybackSource.Audiobook(
        libraryItemId = "b1", bookTitle = "Dune", author = "Frank Herbert",
        chapterTitle = "Chapter 3", totalDurationSeconds = 100.0, coverUrl = null,
    )

    // --- visibility / source selection ---

    @Test
    fun `radio playing shows radio`() {
        assertEquals(PlaybackSource.Radio(channel), miniPlayerSource(channel, PlaybackSource.Radio(channel), PlaybackState.Playing))
    }

    @Test
    fun `library playing shows library`() {
        assertEquals(library, miniPlayerSource(null, library, PlaybackState.Playing))
    }

    @Test
    fun `audiobook paused shows audiobook`() {
        assertEquals(book, miniPlayerSource(null, book, PlaybackState.Paused))
    }

    @Test
    fun `on-demand error keeps the mini player visible`() {
        assertEquals(library, miniPlayerSource(null, library, PlaybackState.Error("Track failed")))
        assertEquals(book, miniPlayerSource(null, book, PlaybackState.Error("Book failed")))
    }

    @Test
    fun `idle hides the mini player for every source`() {
        assertNull(miniPlayerSource(channel, PlaybackSource.Radio(channel), PlaybackState.Idle))
        assertNull(miniPlayerSource(null, library, PlaybackState.Idle))
        assertNull(miniPlayerSource(null, book, PlaybackState.Idle))
    }

    @Test
    fun `nothing loaded hides the mini player`() {
        assertNull(miniPlayerSource(null, null, PlaybackState.Buffering))
    }

    @Test
    fun `a debounced channel switch out of library shows the radio channel`() {
        // play(channel) sets currentChannel before doPlay() swaps the source.
        assertEquals(PlaybackSource.Radio(channel), miniPlayerSource(channel, library, PlaybackState.Buffering))
    }

    // --- per-source lines ---

    @Test
    fun `radio has no on-demand lines`() {
        assertNull(onDemandMiniPlayerLines(PlaybackSource.Radio(channel), PlaybackState.Playing))
    }

    @Test
    fun `library shows title and artist`() {
        assertEquals(
            MiniPlayerLines("So What", "Miles Davis", isError = false),
            onDemandMiniPlayerLines(library, PlaybackState.Playing),
        )
    }

    @Test
    fun `library without artist has no subtitle`() {
        val noArtist = PlaybackSource.Library(listOf(track.copy(artist = null)), 0)
        assertEquals(MiniPlayerLines("So What", null, isError = false), onDemandMiniPlayerLines(noArtist, PlaybackState.Paused))
    }

    @Test
    fun `audiobook shows chapter then book`() {
        assertEquals(
            MiniPlayerLines("Chapter 3", "Dune", isError = false),
            onDemandMiniPlayerLines(book, PlaybackState.Playing),
        )
    }

    @Test
    fun `audiobook without chapters falls back to the book title`() {
        assertEquals(
            MiniPlayerLines("Dune", "Dune", isError = false),
            onDemandMiniPlayerLines(book.copy(chapterTitle = null), PlaybackState.Playing),
        )
    }

    @Test
    fun `error replaces the subtitle for library and audiobook`() {
        assertEquals(
            MiniPlayerLines("So What", "Track failed", isError = true),
            onDemandMiniPlayerLines(library, PlaybackState.Error("Track failed")),
        )
        assertEquals(
            MiniPlayerLines("Chapter 3", "Book failed", isError = true),
            onDemandMiniPlayerLines(book, PlaybackState.Error("Book failed")),
        )
    }

    /** parity-gyw: a book cut off is paused, and says why as an error does. */
    @Test
    fun `the reason for a pause replaces the subtitle like an error`() {
        assertEquals(
            MiniPlayerLines("Chapter 3", "Lost", isError = true),
            onDemandMiniPlayerLines(book, PlaybackState.Paused, pausedMessage = "Lost"),
        )
    }

    @Test
    fun `a choice held by a call says so, in the plain style (461t)`() {
        assertEquals(
            MiniPlayerLines("Chapter 3", STARTS_AFTER_CALL, isError = false),
            onDemandMiniPlayerLines(book, PlaybackState.Paused, pausedMessage = STARTS_AFTER_CALL),
        )
    }

    // --- library progress hairline ---

    @Test
    fun `progress fraction is position over duration, clamped`() {
        assertEquals(0.25f, progressFraction(30_000L, 120_000L)!!, 0.0001f)
        assertEquals(1f, progressFraction(200_000L, 120_000L)!!, 0.0001f)
        assertEquals(0f, progressFraction(-5L, 120_000L)!!, 0.0001f)
    }

    @Test
    fun `unknown duration has no progress`() {
        assertNull(progressFraction(30_000L, null))
        assertNull(progressFraction(30_000L, 0L))
    }

    // --- LIVE button (PR #38 review) ---

    @Test
    fun `LIVE button shows only for time-shifted radio`() {
        assertTrue(showLiveButton(PlaybackSource.Radio(channel), isTimeShifted = true))
        assertFalse(showLiveButton(PlaybackSource.Radio(channel), isTimeShifted = false))
        assertFalse(showLiveButton(library, isTimeShifted = true))
        assertFalse(showLiveButton(book, isTimeShifted = true))
    }

    // --- now-playing sheet (beads_adagio-b2m) ---

    @Test
    fun `sheet shows when requested for radio, library or audiobook`() {
        assertTrue(nowPlayingSheetShown(requested = true, source = PlaybackSource.Radio(channel)))
        assertTrue(nowPlayingSheetShown(requested = true, source = library))
        // beads_adagio-ir7.15.2: audiobooks now have a full player.
        assertTrue(nowPlayingSheetShown(requested = true, source = book))
        assertFalse(nowPlayingSheetShown(requested = false, source = library))
        assertFalse(nowPlayingSheetShown(requested = false, source = book))
    }

    @Test
    fun `sheet is not shown once playback stops`() {
        // Not shown => MainScreen clears the flag, so it can't pop back on the next play.
        assertFalse(nowPlayingSheetShown(requested = true, source = null))
        // A stopped (Idle) audiobook yields no mini-player source, which drops the sheet too.
        assertFalse(nowPlayingSheetShown(requested = true, source = miniPlayerSource(null, book, PlaybackState.Idle)))
    }
}
