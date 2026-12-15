package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.service.audiobookshelf.SleepTimer.Countdown
import com.adagiostream.android.service.audiobookshelf.SleepTimer.EndOfChapter
import com.adagiostream.android.service.audiobookshelf.SleepTimer.Off
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure sleep-timer step logic (beads_adagio-ir7.15.4). */
class SleepTimerTest {

    @Test
    fun `countdown subtracts elapsed wall time while playing`() {
        assertEquals(Countdown(4_000), SleepTimer.advance(Countdown(5_000), 1_000, playing = true, positionSeconds = 0.0))
    }

    @Test
    fun `countdown is frozen while paused`() {
        assertEquals(Countdown(5_000), SleepTimer.advance(Countdown(5_000), 60_000, playing = false, positionSeconds = 0.0))
    }

    @Test
    fun `countdown reaching zero turns Off - the fire signal`() {
        assertEquals(Off, SleepTimer.advance(Countdown(1_000), 1_000, playing = true, positionSeconds = 0.0))
        assertEquals(Off, SleepTimer.advance(Countdown(500), 1_000, playing = true, positionSeconds = 0.0))
    }

    @Test
    fun `end of chapter fires once the position reaches the chapter end`() {
        assertEquals(EndOfChapter(90.0), SleepTimer.advance(EndOfChapter(90.0), 1_000, true, positionSeconds = 89.9))
        assertEquals(Off, SleepTimer.advance(EndOfChapter(90.0), 1_000, true, positionSeconds = 90.0))
        assertEquals(Off, SleepTimer.advance(EndOfChapter(90.0), 1_000, true, positionSeconds = 92.5))
    }

    @Test
    fun `Off stays Off`() {
        assertEquals(Off, SleepTimer.advance(Off, 1_000, true, 1_000.0))
    }
}
