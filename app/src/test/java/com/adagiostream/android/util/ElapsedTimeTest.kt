package com.adagiostream.android.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** Session listening timer math (beads_adagio-5p5; iOS start.addingTimeInterval(-accumulated)). */
class ElapsedTimeTest {

    @Test
    fun `running segment counts from when it started, not from when the UI first looked`() {
        // Playing for 10 min before the Now Playing sheet opens: the sheet must show 10:00+, not 0:00.
        assertEquals(600_000L + 5_000L, listeningElapsedMs(accumulatedMs = 5_000L, segmentStartMs = 1_000L, nowMs = 601_000L))
    }

    @Test
    fun `paused session shows only the accumulated time`() {
        assertEquals(5_000L, listeningElapsedMs(accumulatedMs = 5_000L, segmentStartMs = 0L, nowMs = 601_000L))
    }

    @Test
    fun `formatElapsed switches to hours past 59 minutes`() {
        assertEquals("59:59", formatElapsed(3599))
        assertEquals("1:00:00", formatElapsed(3600))
    }
}
