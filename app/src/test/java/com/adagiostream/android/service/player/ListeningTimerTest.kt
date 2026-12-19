package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Session listening timer (beads_adagio-5p5). */
class ListeningTimerTest {
    private var now = 1_000L
    private val timer = ListeningTimer { now }

    @Test
    fun `fold on error stops dead time counting`() {
        timer.start()
        now += 5_000
        // playback errors / retry pending: the state change folds the segment
        timer.fold()
        now += 60_000 // dead time before the retry
        timer.start() // retry reaches Playing
        now += 2_000
        timer.fold()
        assertEquals(7_000L, timer.accumulatedMs.value)
    }

    @Test
    fun `repeated start mid-segment keeps the original start`() {
        timer.start()
        now += 3_000
        timer.start()
        now += 2_000
        timer.fold()
        assertEquals(5_000L, timer.accumulatedMs.value)
    }

    @Test
    fun `fold twice counts once, reset zeroes`() {
        timer.start()
        now += 1_000
        timer.fold()
        timer.fold()
        assertEquals(1_000L, timer.accumulatedMs.value)
        timer.reset()
        assertEquals(0L, timer.accumulatedMs.value)
        assertEquals(0L, timer.segmentStartMs.value)
    }

    @Test
    fun `only playing states count as listening`() {
        assertTrue(PlaybackContract.countsListening(PlaybackState.Playing))
        assertTrue(PlaybackContract.countsListening(PlaybackState.CatchingUp))
        assertFalse(PlaybackContract.countsListening(PlaybackState.Buffering)) // retry pending
        assertFalse(PlaybackContract.countsListening(PlaybackState.Error("x")))
        assertFalse(PlaybackContract.countsListening(PlaybackState.Paused))
        assertFalse(PlaybackContract.countsListening(PlaybackState.Idle))
    }
}
