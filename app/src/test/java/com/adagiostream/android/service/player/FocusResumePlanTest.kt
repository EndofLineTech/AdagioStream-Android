package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * beads_adagio-ir7.1 (port of iOS lir): what to do on audio-focus regain after
 * a TRANSIENT loss. A short interruption resumes in place; an on-demand HTTP
 * item interrupted for at least the buffer duration is re-opened at the
 * captured position (the server may have closed the paused stream).
 */
class FocusResumePlanTest {

    private val channel = TestFixtures.makeChannel(id = "ch-1", name = "Live FM")
    private val otherChannel = TestFixtures.makeChannel(id = "ch-2", name = "Other FM", streamURL = "http://example.com/other")
    private val t1 = TestFixtures.makeTrack(id = "t-1")
    private val t2 = TestFixtures.makeTrack(id = "t-2")
    private val book = PlaybackSource.Audiobook("book-1", "Book", null, "Ch 1", 3600.0, null)
    private val lib = PlaybackSource.Library(listOf(t1, t2), 1)
    private val http = "https://music.example/stream/t-1"
    private val threshold = 10_000L

    private fun plan(
        captured: PlaybackSource,
        current: PlaybackSource?,
        url: String? = http,
        elapsedMs: Long = threshold,
        stopped: Boolean = false,
    ) = PlaybackContract.focusResumePlan(
        FocusCapture(captured, url, 42_000L, 1.5f, pausedAtMs = 1_000L, playerStopped = stopped),
        current, nowMs = 1_000L + elapsedMs, restartAfterMs = threshold,
    )

    // --- B1: threshold ---

    @Test
    fun `http item interrupted at least the buffer duration restarts at the captured position`() {
        assertEquals(FocusResumePlan.Restart(lib, 42_000L, 1.5f), plan(lib, lib))
        assertEquals(FocusResumePlan.Restart(book, 42_000L, 1.5f), plan(book, book, elapsedMs = 60_000L))
    }

    @Test
    fun `short interruption resumes in place without re-opening`() {
        assertEquals(FocusResumePlan.ResumeInPlace, plan(lib, lib, elapsedMs = threshold - 1))
        assertEquals(FocusResumePlan.ResumeInPlace, plan(book, book, elapsedMs = 0))
    }

    @Test
    fun `downloaded file is never re-opened however long the interruption`() {
        assertEquals(FocusResumePlan.ResumeInPlace, plan(lib, lib, url = "file:///data/t-1.flac", elapsedMs = 3_600_000L))
    }

    @Test
    fun `capture taken while the stream was still opening always re-opens`() {
        assertEquals(FocusResumePlan.Restart(lib, 42_000L, 1.5f), plan(lib, lib, elapsedMs = 0, stopped = true))
        assertEquals(FocusResumePlan.Restart(lib, 42_000L, 1.5f), plan(lib, lib, url = "file:///t.flac", stopped = true))
    }

    @Test
    fun `library restart uses the current snapshot when the queue was reordered`() {
        val reordered = PlaybackSource.Library(listOf(t2, t1), 0)
        assertEquals(FocusResumePlan.Restart(reordered, 42_000L, 1.5f), plan(lib, reordered))
    }

    @Test
    fun `radio keeps the time-shift resume path`() {
        val radio = PlaybackSource.Radio(channel)
        assertEquals(FocusResumePlan.ResumeRadio, plan(radio, radio, url = null))
    }

    // Safety net for updateLibrarySource/updateAudiobookSource, the only source
    // writes that don't drop the capture: never resume a different item.
    @Test
    fun `capture is dropped when the loaded item is not the captured one`() {
        val lib0 = PlaybackSource.Library(listOf(t1, t2), 0)
        assertEquals(FocusResumePlan.Drop, plan(lib0, book))
        assertEquals(FocusResumePlan.Drop, plan(lib0, PlaybackSource.Library(listOf(t1, t2), 1)))
        assertEquals(FocusResumePlan.Drop, plan(book, book.copy(libraryItemId = "book-2")))
        assertEquals(FocusResumePlan.Drop, plan(PlaybackSource.Radio(channel), PlaybackSource.Radio(otherChannel), url = null))
    }

    // --- S2-S4: state machine wiring ---

    private var now = 0L
    private val state = FocusResumeState { now }

    private fun transientLoss(source: PlaybackSource = lib) = state.capture(source, http, 42_000L, 1.0f)

    @Test
    fun `duck then transient loss then gain restores volume AND resumes`() {
        state.duck()
        transientLoss()
        val gain = state.onGain(lib, threshold)
        assertTrue(gain.restoreVolume)
        assertEquals(FocusResumePlan.ResumeInPlace, gain.plan)
        assertFalse(state.isDucking)
    }

    @Test
    fun `gain after a long interruption restarts`() {
        transientLoss()
        now += threshold
        assertEquals(FocusResumePlan.Restart(lib, 42_000L, 1.0f), state.onGain(lib, threshold).plan)
    }

    @Test
    fun `plain duck then gain only restores volume`() {
        state.duck()
        assertEquals(FocusGain(restoreVolume = true, plan = null), state.onGain(lib, threshold))
    }

    @Test
    fun `permanent loss never resumes`() {
        state.duck()
        transientLoss()
        state.reset()
        assertEquals(FocusGain(restoreVolume = false, plan = null), state.onGain(lib, threshold))
    }

    @Test
    fun `user pause cancels the pending resume`() {
        transientLoss()
        state.cancel()
        assertNull(state.onGain(lib, threshold).plan)
    }

    @Test
    fun `seek and rate change during the interruption are honoured by the restart`() {
        transientLoss()
        state.updatePosition(90_000L)
        state.updateRate(2.0f)
        now += threshold
        assertEquals(FocusResumePlan.Restart(lib, 90_000L, 2.0f), state.onGain(lib, threshold).plan)
    }

    @Test
    fun `seek or rate change with no capture is a no-op`() {
        state.updatePosition(90_000L)
        state.updateRate(2.0f)
        assertNull(state.capture)
    }

    @Test
    fun `capture is consumed once`() {
        transientLoss()
        state.onGain(lib, threshold)
        assertNull(state.onGain(lib, threshold).plan)
    }

    // --- Round 2: opening-state capture (B-1, S-1, N-2) ---

    private val radio = PlaybackSource.Radio(channel)

    @Test
    fun `transient loss is an opening capture only for an on-demand item still buffering before its first Playing`() {
        assertTrue(isOpeningOnDemand(lib, PlaybackState.Buffering, isPlaying = false, hasReceivedPlayingEvent = false))
        assertTrue(isOpeningOnDemand(book, PlaybackState.Buffering, isPlaying = false, hasReceivedPlayingEvent = false))
        assertFalse(isOpeningOnDemand(radio, PlaybackState.Buffering, isPlaying = false, hasReceivedPlayingEvent = false))
        assertFalse(isOpeningOnDemand(null, PlaybackState.Buffering, isPlaying = false, hasReceivedPlayingEvent = false))
        assertFalse(isOpeningOnDemand(lib, PlaybackState.Buffering, isPlaying = true, hasReceivedPlayingEvent = false))
        assertFalse(isOpeningOnDemand(lib, PlaybackState.Buffering, isPlaying = false, hasReceivedPlayingEvent = true))
        assertFalse(isOpeningOnDemand(lib, PlaybackState.Paused, isPlaying = false, hasReceivedPlayingEvent = false))
    }

    @Test
    fun `on-demand item before its first Playing reports the pending start, not the stopped player's zero`() {
        assertEquals(42_000L, reportedPositionMs(lib, hasReceivedPlayingEvent = false, playerTimeMs = 0L, pendingStartMs = 42_000L))
        assertEquals(42_000L, reportedPositionMs(book, hasReceivedPlayingEvent = false, playerTimeMs = -1L, pendingStartMs = 42_000L))
    }

    @Test
    fun `once playing, or for radio, the player's own time is reported`() {
        assertEquals(50_000L, reportedPositionMs(lib, hasReceivedPlayingEvent = true, playerTimeMs = 50_000L, pendingStartMs = 42_000L))
        assertEquals(0L, reportedPositionMs(radio, hasReceivedPlayingEvent = false, playerTimeMs = -1L, pendingStartMs = 42_000L))
        assertEquals(0L, reportedPositionMs(null, hasReceivedPlayingEvent = false, playerTimeMs = -1L, pendingStartMs = 42_000L))
    }

    @Test
    fun `stopped on-demand item needs a re-open on play only when paused before its first Playing`() {
        assertTrue(needsReopenOnResume(lib, PlaybackState.Paused, hasReceivedPlayingEvent = false))
        assertTrue(needsReopenOnResume(book, PlaybackState.Paused, hasReceivedPlayingEvent = false))
        assertFalse(needsReopenOnResume(lib, PlaybackState.Paused, hasReceivedPlayingEvent = true))
        assertFalse(needsReopenOnResume(lib, PlaybackState.Buffering, hasReceivedPlayingEvent = false))
        assertFalse(needsReopenOnResume(radio, PlaybackState.Paused, hasReceivedPlayingEvent = false))
    }

    // beads_adagio-ir7.3 (S-B): session/AA/headset play from Error routes through
    // resume(); it must re-open at the failure point, not mediaPlayer.play() the
    // dead media at its original :start-time. Idle keeps the toggle's re-open.
    @Test
    fun `on-demand Error or Idle always needs a re-open on resume, radio never does`() {
        assertTrue(needsReopenOnResume(lib, PlaybackState.Error("x"), hasReceivedPlayingEvent = false))
        assertTrue(needsReopenOnResume(book, PlaybackState.Error("x"), hasReceivedPlayingEvent = true))
        assertTrue(needsReopenOnResume(lib, PlaybackState.Idle, hasReceivedPlayingEvent = false))
        assertFalse(needsReopenOnResume(radio, PlaybackState.Error("x"), hasReceivedPlayingEvent = false))
        assertFalse(needsReopenOnResume(null, PlaybackState.Error("x"), hasReceivedPlayingEvent = false))
    }

    // beads_adagio-ir7.3 (S-A): fail() parks the item un-played at its failure
    // point, so the reported (saved/synced) position is that point, not -1 -> 0.
    @Test
    fun `after a mid-track failure the reported position is the failure point`() {
        val start = failurePositionMs(hasReceivedPlayingEvent = true, playerTimeMs = 90_000L, pendingStartMs = 42_000L)
        assertEquals(90_000L, start)
        assertEquals(90_000L, reportedPositionMs(lib, hasReceivedPlayingEvent = false, playerTimeMs = -1L, pendingStartMs = start))
        assertEquals(90_000L, reportedPositionMs(book, hasReceivedPlayingEvent = false, playerTimeMs = 0L, pendingStartMs = start))
    }

    @Test
    fun `a failure before the first Playing keeps the pending start`() {
        assertEquals(42_000L, failurePositionMs(hasReceivedPlayingEvent = false, playerTimeMs = 5_000L, pendingStartMs = 42_000L))
        assertEquals(42_000L, failurePositionMs(hasReceivedPlayingEvent = true, playerTimeMs = -1L, pendingStartMs = 42_000L))
    }

    @Test
    fun `start events are ignored only while an opening capture holds the player stopped`() {
        assertFalse(state.holdsStoppedPlayer)
        state.capture(lib, http, 42_000L, 1.0f, playerStopped = false)
        assertFalse(state.holdsStoppedPlayer)
        state.capture(lib, http, 42_000L, 1.0f, playerStopped = true)
        assertTrue(state.holdsStoppedPlayer)
        state.cancel()
        assertFalse(state.holdsStoppedPlayer)
    }

    // --- ir7.15.4 L-a: a sleep-timer pause is never undone by a focus regain ---

    // Ordering 1: the timer's pause is still queued on vlc-player when a transient
    // loss sees the book playing and captures it (ResumeInPlace without the hold).
    @Test
    fun `sleep hold then a transient loss of a playing book never resumes on gain`() {
        state.holdForSleep()
        transientLoss(book)
        assertNull(state.onGain(book, threshold).plan)
        state.releaseSleepHold()
        assertEquals("kept for the listener's own play", FocusResumePlan.ResumeInPlace, state.take(book, threshold))
    }

    // Ordering 2: the timer's pause was a no-op on a still-opening file; the loss
    // then stops it through the opening branch (Restart plan without the hold).
    @Test
    fun `sleep hold then an opening-state capture never restarts on gain`() {
        state.holdForSleep()
        state.capture(book, http, 42_000L, 1.0f, playerStopped = true)
        assertNull(state.onGain(book, threshold).plan)
    }

    @Test
    fun `sleep hold still restores a ducked volume on gain`() {
        state.duck()
        state.holdForSleep()
        transientLoss(book)
        assertEquals(FocusGain(restoreVolume = true, plan = null), state.onGain(book, threshold))
    }

    @Test
    fun `the sleep hold outlives a gain until released`() {
        state.holdForSleep()
        transientLoss(book)
        state.onGain(book, threshold)
        transientLoss(book)
        assertNull(state.onGain(book, threshold).plan)
    }

    @Test
    fun `an explicit user play releases the sleep hold and focus resume works again`() {
        state.holdForSleep()
        state.releaseSleepHold()
        transientLoss(book)
        assertEquals(FocusResumePlan.ResumeInPlace, state.onGain(book, threshold).plan)
    }

    @Test
    fun `reset clears the sleep hold`() {
        state.holdForSleep()
        state.reset()
        assertFalse(state.sleepHold)
    }
}
