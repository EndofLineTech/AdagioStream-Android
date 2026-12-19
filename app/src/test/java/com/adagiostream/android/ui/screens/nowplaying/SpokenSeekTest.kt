package com.adagiostream.android.ui.screens.nowplaying

import org.junit.Assert.assertEquals
import org.junit.Test

/** beads_adagio-ayw: what the seek bar tells TalkBack, and where its requests lead. */
class SpokenSeekTest {
    @Test fun `while playing the position is told in steps`() {
        assertEquals(false, spokenPositionIsStale(20_000, 29_000, isMoving = true))
        assertEquals(true, spokenPositionIsStale(20_000, 30_000, isMoving = true))
        assertEquals(true, spokenPositionIsStale(20_000, 5_000, isMoving = true))
    }

    /** At 0 Compose offers no way back. */
    @Test fun `the start is left as soon as playback moves`() {
        assertEquals(false, spokenPositionIsStale(0, 900, isMoving = true))
        assertEquals(true, spokenPositionIsStale(0, 1_000, isMoving = true))
        assertEquals(false, spokenPositionIsStale(1_000, 2_000, isMoving = true))
    }

    @Test fun `when playback stops the position is exact`() {
        assertEquals(true, spokenPositionIsStale(20_000, 24_000, isMoving = false))
        assertEquals(false, spokenPositionIsStale(24_000, 24_000, isMoving = false))
    }

    /** TalkBack adds a step to what it was told; the player has gone on since. */
    @Test fun `one step goes from where the player is`() {
        assertEquals(37_000L, spokenSeekTarget(30_000, 20_000, 27_000, 60_000))
        assertEquals(17_000L, spokenSeekTarget(10_000, 20_000, 27_000, 60_000))
        assertEquals(60_000L, spokenSeekTarget(60_000, 50_000, 57_000, 60_000))
        // 65 s in 5 stops and 6 steps of 10.8 s, as Compose divides it
        assertEquals(37_833L, spokenSeekTarget(30_833, 20_000, 27_000, 65_000))
        // Under 20 s there are no stops, and Compose moves a twentieth.
        assertEquals(6_750L, spokenSeekTarget(5_750, 5_000, 6_000, 15_000))
    }

    @Test fun `any other value is the place itself`() {
        assertEquals(45_000L, spokenSeekTarget(45_000, 20_000, 27_000, 60_000))
        assertEquals(0L, spokenSeekTarget(0, 20_000, 27_000, 60_000))
        assertEquals(0L, spokenSeekTarget(-9_000, 1_000, 8_000, 60_000)) // a step back from the start
        assertEquals(60_000L, spokenSeekTarget(90_000, 20_000, 27_000, 60_000))
    }
}
