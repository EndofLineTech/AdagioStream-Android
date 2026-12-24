package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import kotlin.math.abs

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

    /** An opening-state capture stopped the player: VLC start events still queued are stale (S-1). */
    val holdsStoppedPlayer: Boolean get() = capture?.playerStopped == true

    /**
     * The sleep timer paused (ir7.15.4 L-a): no focus regain may resume. The
     * capture stays for the user's own play, which releases this.
     */
    var sleepHold = false
        private set

    fun holdForSleep() { sleepHold = true }

    fun releaseSleepHold() { sleepHold = false }

    fun duck() { isDucking = true }

    /** No gain will follow to end a duck. Returns whether there was one. */
    fun endDuck(): Boolean = isDucking.also { isDucking = false }

    fun capture(source: PlaybackSource, streamUrl: String?, positionMs: Long, rate: Float, playerStopped: Boolean = false) {
        capture = FocusCapture(source, streamUrl, positionMs, rate, clock(), playerStopped)
    }

    /** User pause, play* entry, cast handoff: no resume. Ducking is left alone. */
    fun cancel() { capture = null }

    /** Permanent loss / stop: nothing resumes and the duck is over. */
    fun reset() { capture = null; isDucking = false; sleepHold = false }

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

    /**
     * AUDIOFOCUS_GAIN: un-duck if ducked AND resume any capture (a duck can
     * precede a transient loss). Under [sleepHold] nothing resumes.
     */
    fun onGain(current: PlaybackSource?, restartAfterMs: Long): FocusGain {
        val wasDucking = isDucking
        isDucking = false
        return FocusGain(wasDucking, if (sleepHold) null else take(current, restartAfterMs))
    }
}

/** How long after a break something may start again by itself; later it could surprise, on the speaker or at night. */
const val AUTO_START_LIMIT_MS = 5 * 60_000L

/** How close to its length an on-demand item counts as ended. */
private const val ITEM_END_SECONDS = 10.0
private const val STREAM_END_MS = (ITEM_END_SECONDS * 1000).toLong()

/** How much of the server's length a stream may lack and still have ended. */
private const val MAX_MISSING = 0.05

/** Whether [positionSeconds] is the end of an item of [lengthSeconds]: a stream that is cut off ends too, just earlier. */
fun isItemEnd(positionSeconds: Double, lengthSeconds: Double) = lengthSeconds - positionSeconds <= ITEM_END_SECONDS

/**
 * Whether a stream that stopped at [placeMs] has really ended; otherwise it was cut off. Lengths are 0 if unknown.
 * The server's can be a little too long: then the player's own decides or, without one, a [secondStop] at that place.
 */
fun hasStreamEnded(placeMs: Long, serverLengthMs: Long, playerLengthMs: Long, secondStop: Boolean): Boolean {
    val missingMs = serverLengthMs - placeMs
    return when {
        serverLengthMs <= 0 -> playerLengthMs <= 0 || playerLengthMs - placeMs <= STREAM_END_MS
        missingMs <= STREAM_END_MS -> true
        missingMs > serverLengthMs * MAX_MISSING -> false
        else -> if (playerLengthMs > 0) abs(playerLengthMs - placeMs) <= STREAM_END_MS else secondStop
    }
}

internal fun isOnDemand(source: PlaybackSource?) = source != null && source !is PlaybackSource.Radio

/**
 * A transient loss hit an on-demand item still opening/buffering (e.g. right
 * after a focus-resume restart): no isPlaying yet, but it will start audibly,
 * so it is captured by stopping the player instead of pausing it.
 */
fun isOpeningOnDemand(source: PlaybackSource?, state: PlaybackState, isPlaying: Boolean, hasReceivedPlayingEvent: Boolean) =
    isOnDemand(source) && !isPlaying && !hasReceivedPlayingEvent && state is PlaybackState.Buffering

/** This much audio put out since an open or seek can't be from before it. */
internal const val LANDED_BUFFERS = 50

/**
 * Whether an on-demand item really is where its player says. libVLC sends Playing, and reports the old place
 * (0 for a new item), before it has sought to [targetMs]. [buffersHeard] counts audio put out since the open
 * or seek. The first of it can still be from before the seek, so it counts only near the target, until there
 * is so much that the seek must have failed: then the player is right, wherever it is.
 */
fun hasLanded(buffersHeard: Int, playerTimeMs: Long, targetMs: Long) =
    buffersHeard >= LANDED_BUFFERS || buffersHeard > 0 && playerTimeMs - targetMs in -1_000L..10_000L

/**
 * Before its first Playing event an on-demand item is at (or headed to) its
 * pending start — the stopped/opening player's own time is 0 and must not be
 * persisted or synced as the position (B-1). After an end it can be 0 or -1 too.
 */
fun reportedPositionMs(source: PlaybackSource?, hasReceivedPlayingEvent: Boolean, playerTimeMs: Long, pendingStartMs: Long) =
    if (isOnDemand(source) && (!hasReceivedPlayingEvent || playerTimeMs <= 0)) pendingStartMs else playerTimeMs.coerceAtLeast(0L)

/**
 * Paused before ever playing = an opening capture stopped the player and a
 * user pause then cancelled it. A plain play() would replay the media's
 * original `:start-time`; it must be re-opened at the pending start (N-1).
 * Error/Idle (ir7.3 S-B): the media is dead or never opened, so any play —
 * in-app, session, Android Auto, headset — re-opens at the pending start.
 */
fun needsReopenOnResume(source: PlaybackSource?, state: PlaybackState, hasReceivedPlayingEvent: Boolean) =
    isOnDemand(source) && (
        state is PlaybackState.Error || state is PlaybackState.Idle ||
            (!hasReceivedPlayingEvent && state is PlaybackState.Paused)
        )

/** Pending start after an on-demand failure: the failure point if it had played, else unchanged (ir7.3 S-A). */
fun failurePositionMs(hasReceivedPlayingEvent: Boolean, playerTimeMs: Long, pendingStartMs: Long) =
    if (hasReceivedPlayingEvent && playerTimeMs > 0) playerTimeMs else pendingStartMs
