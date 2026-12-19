package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.util.formatElapsed

/**
 * Time-shift rules for live radio (beads_adagio-6ir; spec: iOS docs/design/time-shift-buffer.md).
 * Pure: [VLCPlayerWrapper] owns the player and timers, [TimeShiftBuffer] the capture. Every time
 * is on one monotonic clock. "Heard" = when the audio at the playhead aired.
 */
object TimeShiftPolicy {
    /** The delay behind live never exceeds this; the buffer rolls to keep the latest of it. */
    const val WINDOW_MS = 120_000L

    /** Paused longer than this: capture stops and the next play is live (E3). */
    const val IDLE_LIMIT_MS = 15 * 60_000L

    /** Less than this saved is treated as no buffer (E4, E18). */
    const val MIN_MS = 2_000L
    const val MIN_BYTES = 4_096L

    /** A pause shorter than this resumes the paused player in place, with no capture (E18). */
    const val GRACE_MS = 1_000L

    /** How far behind live a listener is who hears at [nowMs] what aired at [heardAtMs]. */
    fun delayMs(heardAtMs: Long, nowMs: Long): Long = (nowMs - heardAtMs).coerceIn(0, WINDOW_MS)

    /** The pause point, or the oldest audio still in the window if that has rolled past it. */
    private fun resumeAtMs(heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot) = maxOf(heardAtMs, buffer.edgeMs - buffer.windowMs)

    private fun isUsable(heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot) =
        buffer.playable && buffer.bytes >= MIN_BYTES && buffer.edgeMs - resumeAtMs(heardAtMs, buffer) >= MIN_MS

    sealed interface HoldAction {
        /** Idle limit, or a dead capture with nothing usable: plain Paused, the next play is live. */
        data object Discard : HoldAction
        data class Show(val status: TimeShiftStatus?) : HoldAction
    }

    /** Re-evaluated every second while paused or interrupted. [buffer] null = still in the grace second. */
    fun holdAction(pausedForMs: Long, heardAtMs: Long, interrupted: Boolean, buffer: TimeShiftBuffer.Snapshot?): HoldAction = when {
        pausedForMs >= IDLE_LIMIT_MS -> HoldAction.Discard
        buffer == null -> HoldAction.Show(null)
        isUsable(heardAtMs, buffer) -> HoldAction.Show(
            TimeShiftStatus(
                if (interrupted) TimeShiftStatus.Mode.Interrupted else TimeShiftStatus.Mode.Paused,
                delayMs(resumeAtMs(heardAtMs, buffer), buffer.edgeMs),
            ),
        )
        buffer.ended -> HoldAction.Discard
        else -> HoldAction.Show(null)
    }

    sealed interface ResumePlan {
        data object GoLive : ResumePlan

        /** Un-pause the player that was paused in place. */
        data object InPlace : ResumePlan

        /** Play the buffer from what aired at [heardAtMs]. */
        data class FromBuffer(val heardAtMs: Long) : ResumePlan
    }

    /**
     * Resume at the pause point, or at the oldest audio kept (see [resumeAtMs]).
     * [playerHeld]: the player is paused, not stopped, so it still holds the pause point.
     */
    fun resumePlan(playerHeld: Boolean, pausedForMs: Long, heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot?): ResumePlan = when {
        pausedForMs >= IDLE_LIMIT_MS -> ResumePlan.GoLive
        buffer == null -> if (playerHeld) ResumePlan.InPlace else ResumePlan.GoLive
        playerHeld && resumeAtMs(heardAtMs, buffer) == heardAtMs -> ResumePlan.InPlace
        !isUsable(heardAtMs, buffer) -> ResumePlan.GoLive
        else -> ResumePlan.FromBuffer(resumeAtMs(heardAtMs, buffer))
    }
}

/** What the status line and LIVE control show; null where used = live, or paused with no buffer. */
data class TimeShiftStatus(val mode: Mode, val ms: Long) {
    enum class Mode { Paused, Interrupted, Behind }

    val text: String
        get() = formatElapsed(ms / 1000).let {
            if (mode == Mode.Behind) "$it behind live" else "$mode \u00B7 $it saved"
        }

    /** Screen-reader form of [text]. */
    val spoken: String
        get() = spokenDuration(ms).let { if (mode == Mode.Behind) "$it behind live" else "$mode, $it saved" }

    /**
     * Saved time in 5 s steps, for screen readers and surfaces outside the app; null (plain Paused) before
     * the first step, never zero. The delay is constant, so exact.
     */
    val coarse: TimeShiftStatus?
        get() = if (mode == Mode.Behind) this else copy(ms = ms / 5_000 * 5_000).takeIf { it.ms > 0 }

    /** What a screen reader says: [spoken], in [coarse] steps. */
    val spokenCoarse: String get() = coarse?.spoken ?: "Paused"
}

/** Accessibility label of the LIVE control, and the name of its car / notification action. */
const val JUMP_TO_LIVE = "Jump to live"

/** One-shot moments the UI announces to screen readers. */
sealed class TimeShiftEvent(val announcement: String) {
    data class Resumed(val delayMs: Long) : TimeShiftEvent("Playing ${spokenDuration(delayMs)} behind live")
    data object JumpedToLive : TimeShiftEvent("Live")

    /** Live again after the stream dropped; also shown as a toast (E4/E5). */
    data object BackToLive : TimeShiftEvent("Back to live")
}

/** Status line for radio where the spec sets the copy; null = the surface's own text (live, buffering, error). */
internal fun radioStatusText(state: PlaybackState, timeShift: TimeShiftStatus?): String? =
    timeShift?.text ?: if (state is PlaybackState.Paused) "Paused" else null

private fun spokenDuration(ms: Long): String {
    val total = ms / 1000
    fun unit(n: Long, name: String) = if (n == 1L) "1 $name" else "$n ${name}s"
    val (m, s) = total / 60 to total % 60
    return listOfNotNull(
        unit(m, "minute").takeIf { m > 0 },
        unit(s, "second").takeIf { s > 0 || m == 0L },
    ).joinToString(" ")
}
