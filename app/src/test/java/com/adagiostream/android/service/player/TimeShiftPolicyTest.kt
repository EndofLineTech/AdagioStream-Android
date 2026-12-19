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

    private fun snap(edgeMs: Long, bytes: Long = 500_000, playable: Boolean = true, ended: Boolean = false) =
        TimeShiftBuffer.Snapshot(bytes, playable, ended, edgeMs)

    private fun resume(pausedFor: Long, delayBefore: Long = 0, held: Boolean = false, snap: TimeShiftBuffer.Snapshot? = snap(t0 + pausedFor)) =
        TimeShiftPolicy.resumePlan(held, pausedFor, heardAtMs = t0 - delayBefore, snap)

    // ---- resume point (AC1, AC2, AC5) ----

    @Test
    fun `a pause inside the window resumes at the pause point`() {
        assertEquals(ResumePlan.FromBuffer(t0), resume(30_000))
        assertEquals(ResumePlan.FromBuffer(t0), resume(120_000))
        assertEquals(30_000L, TimeShiftPolicy.delayMs(t0, t0 + 30_000))
    }

    @Test
    fun `a pause longer than the window resumes 120 s behind the edge`() {
        assertEquals(ResumePlan.FromBuffer(t0 + 60_000), resume(180_000))
        assertEquals(120_000L, TimeShiftPolicy.delayMs(t0 + 60_000, t0 + 180_000))
    }

    @Test
    fun `pausing again while behind continues in place until the delay would pass the cap`() {
        assertEquals(ResumePlan.InPlace, resume(30_000, delayBefore = 60_000, held = true))
        assertEquals(90_000L, TimeShiftPolicy.delayMs(t0 - 60_000, t0 + 30_000))
        assertEquals(ResumePlan.FromBuffer(t0), resume(120_000, delayBefore = 90_000, held = true))
    }

    @Test
    fun `a frozen buffer keeps its last 120 s however long ago it froze, and the delay still caps`() {
        val frozen = snap(edgeMs = t0 + 60_000, ended = true)
        assertEquals(ResumePlan.FromBuffer(t0), resume(600_000, snap = frozen))
        assertEquals(120_000L, TimeShiftPolicy.delayMs(t0, t0 + 600_000))
        assertEquals(ResumePlan.FromBuffer(t0 + 80_000), resume(600_000, snap = snap(t0 + 200_000, ended = true)))
    }

    @Test
    fun `a window cut short by the storage limit acts like a full one`() {
        val short = snap(edgeMs = t0 + 100_000).copy(windowMs = 40_000)
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 40_000)), hold(100_000, snap = short))
        assertEquals(ResumePlan.FromBuffer(t0 + 60_000), resume(100_000, snap = short))
        assertEquals("the held player's place is gone", ResumePlan.FromBuffer(t0 + 60_000), resume(100_000, held = true, snap = short))
        assertEquals(ResumePlan.InPlace, resume(40_000, held = true, snap = snap(t0 + 40_000).copy(windowMs = 40_000)))
    }

    // ---- no usable buffer (E4, E17, E18, AC11) ----

    @Test
    fun `a pause shorter than the grace second resumes the held player`() {
        assertEquals(ResumePlan.InPlace, resume(500, held = true, snap = null))
    }

    @Test
    fun `under 2 s, under 4 KB or an unplayable capture goes live`() {
        assertEquals(ResumePlan.GoLive, resume(1_900))
        assertEquals(ResumePlan.GoLive, resume(30_000, snap = snap(t0 + 30_000, bytes = 4_095)))
        assertEquals(ResumePlan.GoLive, resume(30_000, snap = snap(t0 + 30_000, playable = false)))
        assertEquals(ResumePlan.GoLive, resume(30_000, snap = null))
        assertEquals(ResumePlan.FromBuffer(t0), resume(2_000, snap = snap(t0 + 2_000, bytes = 4_096)))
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
        snap: TimeShiftBuffer.Snapshot? = snap(t0 + pausedFor),
    ) = TimeShiftPolicy.holdAction(pausedFor, t0 - delayBefore, interrupted, snap)

    @Test
    fun `saved time counts up and stops at the window`() {
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 5_000)), hold(5_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 120_000)), hold(300_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 90_000)), hold(30_000, delayBefore = 60_000))
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Interrupted, 20_000)), hold(20_000, interrupted = true))
    }

    @Test
    fun `nothing is shown before there is a usable buffer`() {
        assertEquals(HoldAction.Show(null), hold(500, snap = null))
        assertEquals(HoldAction.Show(null), hold(1_500))
        assertEquals(HoldAction.Show(null), hold(9_000, snap = snap(t0 + 9_000, playable = false)))
    }

    @Test
    fun `a dead capture freezes the saved time, or is discarded when unusable`() {
        assertEquals(HoldAction.Show(TimeShiftStatus(Mode.Paused, 40_000)), hold(90_000, snap = snap(t0 + 40_000, ended = true)))
        assertEquals(HoldAction.Discard, hold(9_000, snap = snap(t0 + 1_000, ended = true)))
        assertEquals(HoldAction.Discard, hold(9_000, snap = snap(t0 + 9_000, playable = false, ended = true)))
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
    fun `zero is never shown or spoken`() {
        for (mode in listOf(Mode.Paused, Mode.Interrupted)) {
            val status = TimeShiftStatus(mode, 4_999)
            assertNull(status.coarse)
            assertEquals("Paused", status.spokenCoarse)
            assertEquals("Paused", radioStatusText(PlaybackState.Paused, status.coarse))
        }
        assertEquals("Paused, 5 seconds saved", TimeShiftStatus(Mode.Paused, 5_000).spokenCoarse)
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
        assertNull(radioStatusText(PlaybackState.Playing, null))
        assertNull(radioStatusText(PlaybackState.Buffering, null))
    }
}
