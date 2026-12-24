package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.TimeShiftPolicy.HoldAction
import com.adagiostream.android.service.player.TimeShiftPolicy.ResumePlan
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** beads_adagio-6ir: time-shift window, resume, idle limit and copy (docs/design/time-shift-buffer.md). */
class TimeShiftPolicyTest {
    private val t0 = 1_000_000L

    private fun snap(edgeMs: Long, ended: Boolean = false) = TimeShiftBuffer.Snapshot(ended, edgeMs)

    private fun resume(pausedFor: Long, delayBefore: Long = 0, held: Boolean = false, snap: TimeShiftBuffer.Snapshot = snap(t0 + pausedFor)) =
        TimeShiftPolicy.resumePlan(held, pausedFor, heardAtMs = t0 - delayBefore, snap)

    // ---- resume point (AC1, AC2, AC5) ----

    @Test
    fun `the paused player simply continues, however short the pause`() {
        for (pausedFor in listOf(1L, 300L, 30_000L, 120_000L)) assertEquals(ResumePlan.InPlace, resume(pausedFor, held = true))
        assertEquals("also on a frozen buffer", ResumePlan.InPlace, resume(600_000, held = true, snap = snap(t0 + 60_000, ended = true)))
    }

    @Test
    fun `a player lost in the pause is reopened at the pause point`() {
        assertEquals(ResumePlan.Reopen(t0), resume(30_000))
        assertEquals(ResumePlan.Reopen(t0), resume(120_000))
        assertEquals(30_000L, TimeShiftPolicy.delayMs(t0, t0 + 30_000))
    }

    @Test
    fun `a pause longer than the window resumes 120 s behind the edge`() {
        assertEquals(ResumePlan.Reopen(t0 + 60_000), resume(180_000))
        assertEquals(120_000L, TimeShiftPolicy.delayMs(t0 + 60_000, t0 + 180_000))
    }

    @Test
    fun `a pause adds to the delay until that would pass the cap`() {
        assertEquals(ResumePlan.InPlace, resume(30_000, delayBefore = 60_000, held = true))
        assertEquals(90_000L, TimeShiftPolicy.delayMs(t0 - 60_000, t0 + 30_000))
        assertEquals(ResumePlan.Reopen(t0), resume(120_000, delayBefore = 90_000, held = true))
    }

    @Test
    fun `a frozen buffer keeps its last 120 s however long ago it froze, and the delay still caps`() {
        val frozen = snap(edgeMs = t0 + 60_000, ended = true)
        assertEquals(ResumePlan.Reopen(t0), resume(600_000, snap = frozen))
        assertEquals(120_000L, TimeShiftPolicy.delayMs(t0, t0 + 600_000))
        assertEquals(ResumePlan.Reopen(t0 + 80_000), resume(600_000, snap = snap(t0 + 200_000, ended = true)))
    }

    @Test
    fun `a window cut short by the storage limit acts like a full one`() {
        val short = snap(edgeMs = t0 + 100_000).copy(windowMs = 40_000)
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 40_000)), hold(100_000, snap = short))
        assertEquals(ResumePlan.Reopen(t0 + 60_000), resume(100_000, snap = short))
        assertEquals("the held player's place is gone", ResumePlan.Reopen(t0 + 60_000), resume(100_000, held = true, snap = short))
        assertEquals(ResumePlan.InPlace, resume(40_000, held = true, snap = snap(t0 + 40_000).copy(windowMs = 40_000)))
    }

    // ---- no usable buffer (E4, E17, E18, AC11) ----

    @Test
    fun `a lost player with less than 2 s saved goes live`() {
        assertEquals(ResumePlan.GoLive, resume(1_999))
        assertEquals(ResumePlan.Reopen(t0), resume(2_000))
        assertEquals("storage was full", ResumePlan.GoLive, resume(30_000, snap = snap(0, ended = true)))
    }

    @Test
    fun `a stall ends the stream only behind live, once the player must have run dry`() {
        assertEquals(Long.MAX_VALUE, TimeShiftPolicy.starvedAfterMs(0, 10_000))
        assertEquals(Long.MAX_VALUE, TimeShiftPolicy.starvedAfterMs(1_999, 10_000))
        assertEquals(10_000L, TimeShiftPolicy.starvedAfterMs(3_000, 5_000))
        assertEquals(40_000L, TimeShiftPolicy.starvedAfterMs(30_000, 10_000))
    }

    @Test
    fun `the 15 min idle limit discards and the next play is live`() {
        val min15 = 15 * 60_000L
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 120_000)), hold(min15 - 1))
        assertEquals(HoldAction.Discard, hold(min15))
        assertEquals(ResumePlan.GoLive, resume(min15))
        assertEquals(ResumePlan.GoLive, resume(min15, held = true))
    }

    // ---- status while held (AC3, E1, E4) ----

    private fun hold(
        pausedFor: Long, delayBefore: Long = 0, interrupted: Boolean = false,
        snap: TimeShiftBuffer.Snapshot = snap(t0 + pausedFor),
    ) = TimeShiftPolicy.holdAction(pausedFor, t0 - delayBefore, interrupted, snap)

    @Test
    fun `saved time counts up and stops at the window`() {
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 5_000)), hold(5_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 120_000)), hold(300_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 90_000)), hold(30_000, delayBefore = 60_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Interrupted, 20_000)), hold(20_000, interrupted = true))
    }

    @Test
    fun `nothing is shown before 2 s are saved`() {
        assertEquals(HoldAction.Show(null), hold(1_500))
    }

    @Test
    fun `a dead capture freezes the saved time, or is discarded when unusable`() {
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 40_000)), hold(90_000, snap = snap(t0 + 40_000, ended = true)))
        assertEquals(HoldAction.Discard, hold(9_000, snap = snap(t0 + 1_000, ended = true)))
        assertEquals(HoldAction.Discard, hold(9_000, snap = snap(0, ended = true)))
    }

    // ---- copy (§7, §9, AC22, AC24) ----

    @Test
    fun `status copy matches the spec`() {
        assertEquals("Paused \u00B7 0:45 saved", TimeShiftStatus(Mode.Paused, 45_000).text)
        assertEquals("Paused \u00B7 2:00 saved", TimeShiftStatus(Mode.Paused, 120_000).text)
        assertEquals("Interrupted \u00B7 0:20 saved", TimeShiftStatus(Mode.Interrupted, 20_999).text)
        assertEquals("1:20 behind live", TimeShiftStatus(Mode.Behind, 80_000).text)
    }

    @Test
    fun `the setting's copy is the approved one`() {
        assertEquals("Save audio when paused", SaveAudioCopy.TITLE)
        assertEquals(
            "Keeps up to 2 minutes of live radio when you pause, so you can pick up where you left off. Turn this off if a station won't play.",
            SaveAudioCopy.DESCRIPTION,
        )
    }

    @Test
    fun `spoken copy spells the time out`() {
        assertEquals("1 minute 20 seconds behind live", TimeShiftStatus(Mode.Behind, 80_000).spoken)
        assertEquals("2 minutes behind live", TimeShiftStatus(Mode.Behind, 120_000).spoken)
        assertEquals("1 second behind live", TimeShiftStatus(Mode.Behind, 1_000).spoken)
        assertEquals("Paused, 45 seconds saved", TimeShiftStatus(Mode.Paused, 45_000).spoken)
        assertEquals("Interrupted, 1 minute 1 second saved", TimeShiftStatus(Mode.Interrupted, 61_000).spoken)
        assertEquals("Playing 1 minute 20 seconds behind live", TimeShiftEvent.Resumed(80_000).announcement)
        assertEquals("Live", TimeShiftEvent.JumpedToLive.announcement)
        assertEquals("Back to live", TimeShiftEvent.BackToLive.announcement)
    }

    @Test
    fun `the coarse form steps every 5 s while saving but keeps the exact delay`() {
        assertEquals(45_000L, TimeShiftStatus(Mode.Paused, 49_000).coarse?.ms)
        assertEquals(49_000L, TimeShiftStatus(Mode.Behind, 49_000).coarse?.ms)
    }

    @Test
    fun `the spoken form steps every 5 s while saving, as on iOS (9ml9)`() {
        for (mode in listOf(Mode.Paused, Mode.Interrupted)) {
            fun spoken(ms: Long) = TimeShiftStatus(mode, ms).spokenCoarse
            assertEquals("$mode, 5 seconds saved", spoken(5_000))
            assertEquals("$mode, 5 seconds saved", spoken(9_999))
            assertEquals("$mode, 20 seconds saved", spoken(24_999))
            assertEquals("$mode, 1 minute saved", spoken(60_000))
            assertEquals("$mode, 1 minute 5 seconds saved", spoken(65_000))
            assertEquals("$mode, 2 minutes saved", spoken(120_000))
            // Always the amount on screen, rounded down to the same step as the widget and notification.
            for (ms in 5_000L..120_000L step 1_000) assertEquals(TimeShiftStatus(mode, ms).coarse!!.spoken, spoken(ms))
        }
        // A fixed delay doesn't grow, so it stays exact.
        assertEquals("49 seconds behind live", TimeShiftStatus(Mode.Behind, 49_000).spokenCoarse)
    }

    @Test
    fun `zero is never shown or spoken`() {
        for (mode in listOf(Mode.Paused, Mode.Interrupted)) {
            val status = TimeShiftStatus(mode, 4_999)
            assertNull(status.coarse)
            // iOS says plain Paused before the first 5 s, interrupted too (TimeShift.spokenStatus, 9ml9).
            assertEquals("Paused", status.spokenCoarse)
            assertEquals("Paused", radioStatusText(PlaybackState.Paused, status.coarse))
        }
        // The exact form starts at the 2 s minimum, and so does the delay after a resume.
        assertEquals(HoldAction.Show(null), hold(1_999))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 2_000)), hold(2_000))
        assertEquals(ResumePlan.GoLive, resume(1_999))
    }

    @Test
    fun `radio status text - time shift first, plain Paused, else the surface's own`() {
        val behind = TimeShiftStatus(Mode.Behind, 80_000)
        assertEquals("1:20 behind live", radioStatusText(PlaybackState.CatchingUp, behind))
        assertEquals("Paused", radioStatusText(PlaybackState.Paused, null))
        assertEquals("held by a call, first", "Starts after your call", radioStatusText(PlaybackState.Paused, behind, "Starts after your call"))
        assertEquals("1:20 behind live", radioStatusText(PlaybackState.CatchingUp, behind, "Starts after your call"))
        assertNull(radioStatusText(PlaybackState.Playing, null))
        assertNull(radioStatusText(PlaybackState.Buffering, null))
    }
}
