package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.util.formatElapsed

/**
 * Time-shift rules for live radio (beads_adagio-6ir; spec: iOS docs/design/time-shift-buffer.md).
 * Pure: [VLCPlayerWrapper] owns the player and timers, [TimeShiftBuffer] the capture. Every time
 * is on one monotonic clock.
 *
 * Delay = how long the listener has paused this station: ordinary live listening is 0, although what is
 * heard then is already a player's buffer old. "Heard at" = now minus that delay.
 */
object TimeShiftPolicy {
    /** The delay behind live never exceeds this; the buffer rolls to keep the latest of it. */
    const val WINDOW_MS = 120_000L

    /** Paused longer than this: capture stops and the next play is live (E3). */
    const val IDLE_LIMIT_MS = 15 * 60_000L

    /** A shorter delay counts as live, less than this saved as no buffer (E4, E18). */
    const val MIN_MS = 2_000L

    /** The player is out of audio long before this; a shorter silence may be a bursty server. */
    private const val MIN_STARVED_MS = 10_000L

    /** Delay of a listener who is at [heardAtMs], as shown. */
    fun delayMs(heardAtMs: Long, nowMs: Long): Long = (nowMs - heardAtMs).coerceIn(0, WINDOW_MS)

    /** The pause point, or the oldest audio still in the window if that has rolled past it. */
    private fun resumeAtMs(heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot) = maxOf(heardAtMs, buffer.edgeMs - buffer.windowMs)

    private fun isUsable(heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot) =
        buffer.edgeMs - resumeAtMs(heardAtMs, buffer) >= MIN_MS

    /**
     * How long without data until a player that is [delayMs] behind (and [cushionMs] ahead of the
     * speaker) has nothing left, so the stream is given up. While live a stall only rebuffers.
     */
    fun starvedAfterMs(delayMs: Long, cushionMs: Long): Long =
        if (delayMs < MIN_MS) Long.MAX_VALUE else maxOf(MIN_STARVED_MS, delayMs + cushionMs)

    sealed interface HoldAction {
        /** Idle limit, or a dead capture with nothing usable: plain Paused, the next play is live. */
        data object Discard : HoldAction
        data class Show(val status: TimeShiftStatus?) : HoldAction
    }

    /** Re-evaluated every second while paused or interrupted. */
    fun holdAction(pausedForMs: Long, heardAtMs: Long, interrupted: Boolean, buffer: TimeShiftBuffer.Snapshot): HoldAction = when {
        pausedForMs >= IDLE_LIMIT_MS -> HoldAction.Discard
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

        /** Un-pause the player: it holds the very next sample. */
        data object InPlace : ResumePlan

        /** Start a new player on the buffer, for a listener now at [heardAtMs]. */
        data class Reopen(val heardAtMs: Long) : ResumePlan
    }

    /**
     * Resume at the pause point, or at the oldest audio allowed (see [resumeAtMs]).
     * [playerHeld]: the paused player is still there.
     */
    fun resumePlan(playerHeld: Boolean, pausedForMs: Long, heardAtMs: Long, buffer: TimeShiftBuffer.Snapshot): ResumePlan = when {
        pausedForMs >= IDLE_LIMIT_MS -> ResumePlan.GoLive
        playerHeld && resumeAtMs(heardAtMs, buffer) == heardAtMs -> ResumePlan.InPlace
        !isUsable(heardAtMs, buffer) -> ResumePlan.GoLive
        else -> ResumePlan.Reopen(resumeAtMs(heardAtMs, buffer))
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
     * Saved time in 5 s steps, for surfaces outside the app (widget, notification); null (plain Paused) before
     * the first step, never zero. The delay is constant, so exact.
     */
    val coarse: TimeShiftStatus?
        get() = if (mode == Mode.Behind) this else copy(ms = ms / 5_000 * 5_000).takeIf { it.ms > 0 }

    /**
     * What a screen reader says: [spoken], with a growing buffer in 30 s steps (just the mode, Paused or
     * Interrupted, before the first). TalkBack re-reads a focused node whenever its description changes, so this changes at most
     * 4 times in the 2 min window (beads_adagio-lp6). [coarse] keeps 5 s steps for the widget and notification.
     */
    val spokenCoarse: String
        get() = if (mode == Mode.Behind) spoken else copy(ms = ms / 30_000 * 30_000).takeIf { it.ms > 0 }?.spoken ?: "$mode"
}

/** Accessibility label of the LIVE control, and the name of its car / notification action. */
const val JUMP_TO_LIVE = "Jump to live"

/** The Advanced setting's wording, approved by the product owner and identical on iOS. */
object SaveAudioCopy {
    const val TITLE = "Save audio when paused"
    const val DESCRIPTION = "Keeps up to 2 minutes of live radio when you pause, so you can pick up where you left off. Turn this off if a station won't play."
}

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

internal fun spokenDuration(ms: Long): String {
    val total = ms / 1000
    fun unit(n: Long, name: String) = if (n == 1L) "1 $name" else "$n ${name}s"
    val (h, m, s) = Triple(total / 3600, total / 60 % 60, total % 60)
    return listOfNotNull(
        unit(h, "hour").takeIf { h > 0 },
        unit(m, "minute").takeIf { m > 0 },
        unit(s, "second").takeIf { s > 0 || total < 60 },
    ).joinToString(" ")
}
