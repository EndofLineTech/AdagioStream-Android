package com.adagiostream.android.service.player

/**
 * What was playing when a TRANSIENT focus loss paused it (beads_adagio-ir7.1).
 * [pausedAtMs] decides restart-vs-resume on regain; [playerStopped] means the
 * loss hit while the stream was still opening, so the player was stopped
 * (not paused) and must be re-opened whatever the interruption length.
 */
data class FocusCapture(
    val source: PlaybackSource,
    val streamUrl: String?,
    val positionMs: Long,
    val rate: Float,
    val pausedAtMs: Long,
    val playerStopped: Boolean = false,
)

/** Result of a focus regain: un-duck first if [restoreVolume], then apply [plan] (null = nothing to resume). */
data class FocusGain(val restoreVolume: Boolean, val plan: FocusResumePlan?)

/**
 * Audio-focus resume state machine, kept free of libVLC/AudioManager so the
 * wiring is unit-testable. VLCPlayerWrapper owns the side effects.
 */
class FocusResumeState(private val clock: () -> Long = System::currentTimeMillis) {
    var capture: FocusCapture? = null
        private set
    var isDucking = false
        private set

    fun duck() { isDucking = true }

    fun capture(source: PlaybackSource, streamUrl: String?, positionMs: Long, rate: Float, playerStopped: Boolean = false) {
        capture = FocusCapture(source, streamUrl, positionMs, rate, clock(), playerStopped)
    }

    /** User pause, play* entry, cast handoff: no resume. Ducking is left alone. */
    fun cancel() { capture = null }

    /** Permanent loss / stop: nothing resumes and the duck is over. */
    fun reset() { capture = null; isDucking = false }

    /** User seek while interrupted — the restart must honour it. */
    fun updatePosition(positionMs: Long) { capture = capture?.copy(positionMs = positionMs) }

    /** User rate change while interrupted — the restart must honour it. */
    fun updateRate(rate: Float) { capture = capture?.copy(rate = rate) }

    /** Consumes the capture into a plan against what is loaded [current]ly. */
    fun take(current: PlaybackSource?, restartAfterMs: Long): FocusResumePlan? {
        val c = capture ?: return null
        capture = null
        return PlaybackContract.focusResumePlan(c, current, clock(), restartAfterMs)
    }

    /** AUDIOFOCUS_GAIN: un-duck if ducked AND resume any capture (a duck can precede a transient loss). */
    fun onGain(current: PlaybackSource?, restartAfterMs: Long): FocusGain {
        val wasDucking = isDucking
        isDucking = false
        return FocusGain(wasDucking, take(current, restartAfterMs))
    }
}
