package com.adagiostream.android.service.player

import androidx.media3.common.C
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.util.UrlSanitizer

// ============================================================================
// PlaybackContract (baw.3.7 — DESIGN GATE)
//
// The single source of truth for how the player's per-source behaviour differs
// between live radio and on-demand library playback. VLCSessionPlayer.getState()
// and VLCPlayerWrapper's EndReached handler read their policy from HERE rather
// than hard-coding it, so the live-vs-library contract is locked by unit tests
// (PlaybackContractTest) — a future change that silently makes the live path
// seekable, gives it a finite duration, or stops treating a dropped live stream
// as a retryable error will fail CI.
//
// REGRESSION GUARD: the Radio (and null) branches below reproduce the EXACT
// values the live IPTV path has always emitted:
//   isSeekable=false, durationUs=TIME_UNSET, isDynamic=true, EndReached→retry.
// Do not change those without understanding that they ARE the live behaviour.
// ============================================================================

/**
 * What the player should do when libVLC reports `EndReached` for the active
 * source.
 *
 * libVLC fires `EndReached` both when a finite track finishes and when a live
 * stream drops (e.g. a wifi↔mobile network swap). The correct response is the
 * opposite in each case, so the source — not the event — decides.
 */
enum class EndReachedPolicy {
    /**
     * Live radio: a live stream should never legitimately end, so `EndReached`
     * is a transient failure. Retry the connection (existing live behaviour).
     */
    RetryAsError,

    /**
     * On-demand library: `EndReached` means the track finished. Auto-advance to
     * the next track in the queue (music semantics).
     */
    AutoAdvance,
}

/**
 * Pure, fully unit-testable policy mapping a [PlaybackSource] to the player's
 * seek / duration / dynamic-playlist / end-of-stream behaviour.
 *
 * A `null` source (nothing playing, or the seam not yet populated) is treated as
 * live — the conservative default that preserves the existing radio behaviour.
 */
object PlaybackContract {

    /** True for on-demand content (library tracks, audiobooks); live streams are never seekable. */
    fun isSeekable(source: PlaybackSource?): Boolean = when (source) {
        is PlaybackSource.Library, is PlaybackSource.Audiobook -> true
        is PlaybackSource.Radio, null -> false
    }

    /**
     * Track duration in microseconds for library items with a known, positive
     * duration; [C.TIME_UNSET] for live streams or unknown/zero durations
     * (matching the existing live MediaItemData).
     */
    fun durationUs(source: PlaybackSource?): Long = when (source) {
        is PlaybackSource.Library ->
            source.currentTrack.duration
                ?.takeIf { it > 0 }
                ?.let { it.toLong() * MICROS_PER_SECOND }
                ?: C.TIME_UNSET
        // Audiobooks report the WHOLE BOOK's global duration, not the loaded file's.
        is PlaybackSource.Audiobook ->
            source.totalDurationSeconds
                .takeIf { it > 0 }
                ?.let { (it * MICROS_PER_SECOND).toLong() }
                ?: C.TIME_UNSET
        is PlaybackSource.Radio, null -> C.TIME_UNSET
    }

    /**
     * Whether the Media3 playlist window is dynamic (grows / has no fixed end).
     * Live radio is dynamic (existing behaviour); a finite-length library track
     * window is not.
     */
    fun isDynamic(source: PlaybackSource?): Boolean = when (source) {
        is PlaybackSource.Library, is PlaybackSource.Audiobook -> false
        is PlaybackSource.Radio, null -> true
    }

    /** How to handle libVLC's `EndReached` for the active source. */
    fun endReachedPolicy(source: PlaybackSource?): EndReachedPolicy = when (source) {
        // Audiobook EndReached = the current FILE finished — the coordinator
        // chains the next file (or finishes the book), never a retry.
        is PlaybackSource.Library, is PlaybackSource.Audiobook -> EndReachedPolicy.AutoAdvance
        is PlaybackSource.Radio, null -> EndReachedPolicy.RetryAsError
    }

    /**
     * What to do on audio-focus regain after a TRANSIENT loss (beads_adagio-ir7.1,
     * port of iOS lir). [current] is what is loaded now; the capture only resumes
     * the SAME item. An on-demand item is re-opened only when it must be: the
     * player was stopped mid-open, or an HTTP(S) stream sat paused for at least
     * [restartAfterMs] (the buffer duration — iOS uses the same threshold), after
     * which the server may have closed it. Anything shorter, or a local file,
     * resumes in place so a short Assistant prompt doesn't rebuffer.
     */
    fun focusResumePlan(capture: FocusCapture, current: PlaybackSource?, nowMs: Long, restartAfterMs: Long): FocusResumePlan {
        val captured = capture.source
        val same = when (captured) {
            is PlaybackSource.Radio -> current is PlaybackSource.Radio && current.channel.id == captured.channel.id
            is PlaybackSource.Library -> current is PlaybackSource.Library && current.currentTrack.id == captured.currentTrack.id
            is PlaybackSource.Audiobook -> current is PlaybackSource.Audiobook && current.libraryItemId == captured.libraryItemId
        }
        val isHttp = capture.streamUrl?.let { it.startsWith("http://", true) || it.startsWith("https://", true) } == true
        val longEnough = nowMs - capture.pausedAtMs >= restartAfterMs
        return when {
            !same || current == null -> FocusResumePlan.Drop // null: smart-cast only; `same` already implies non-null
            current is PlaybackSource.Radio -> FocusResumePlan.ResumeRadio
            // Current snapshot, not the captured one: a queue reorder during the
            // interruption (updateLibrarySource) keeps the same track at a new index.
            capture.playerStopped || (isHttp && longEnough) -> FocusResumePlan.Restart(current, capture.positionMs, capture.rate)
            else -> FocusResumePlan.ResumeInPlace
        }
    }

    /**
     * What to do when the input ends (beads_adagio-ir7.2, port of iOS j41/mal).
     * "Never played" = 0 played audio buffers AND time <= 0. Decoded-audio is
     * deliberately not used: an unplayable source (MP4 with moov at the end, no
     * HTTP Range) decodes 0–1 blocks depending on timing. A null source is an
     * intentional stop() and is never a failure.
     *
     * beads_adagio-te9: a remote playlist (.m3u/.pls) ends right after libVLC 3.x
     * parses it into [subItems] — playing nothing, so it looks never-played. Play
     * its first entry instead, up to [MAX_PLAYLIST_EXPANSIONS] nested levels
     * ([expansions] so far this play) so a self-referencing playlist still fails.
     */
    fun terminalEventAction(
        source: PlaybackSource?,
        event: TerminalEvent,
        readBytes: Long,
        playedAbuffers: Long,
        timeMs: Long,
        subItems: Int = 0,
        expansions: Int = 0,
    ): TerminalAction {
        val neverPlayed = playedAbuffers == 0L && timeMs <= 0L
        // Only a parent that never played: an item that played and ended keeps normal end handling.
        if (source != null && event == TerminalEvent.EndReached && neverPlayed && subItems > 0 && expansions < MAX_PLAYLIST_EXPANSIONS) {
            return TerminalAction.PlaySubItem
        }
        return when (source) {
            null -> TerminalAction.Default
            is PlaybackSource.Library, is PlaybackSource.Audiobook -> when {
                // iOS parity: "couldn't be played" only if nothing ever played.
                event == TerminalEvent.Error -> if (neverPlayed) TerminalAction.FailNeverPlayed else TerminalAction.FailPlaybackError
                // Stopped with 0 bytes is left alone (iOS parity); EndReached fails
                // whenever nothing played, so an unplayable file can't skip the queue.
                neverPlayed && (event == TerminalEvent.EndReached || readBytes > 0) -> TerminalAction.FailNeverPlayed
                else -> TerminalAction.Default
            }
            is PlaybackSource.Radio -> when {
                event == TerminalEvent.Error -> TerminalAction.Default
                readBytes == 0L -> TerminalAction.RetryZeroBytes
                neverPlayed -> TerminalAction.FailNeverPlayed
                else -> TerminalAction.Default
            }
        }
    }

    /**
     * te9: a remote playlist picks the URL we open next, so its entry may only be a
     * network stream. `file://` would expose app files, `fd://N` an arbitrary open
     * descriptor (OkHttp sockets, cache files). A null URI is rejected too.
     */
    fun isPlayableSubItemUri(uri: String?): Boolean = uri != null && UrlSanitizer.isSharableStreamUrl(uri)

    /**
     * beads_adagio-4f3: the URL the time-shift capture and Cast use for a station: the
     * playlist entry VLC resolved ([resolvedEntry], set by a te9 expansion of [resolvedFor]),
     * else the channel URL. Only when [resolvedFor] is this channel's URL, so a stale entry
     * never crosses stations. http(s) only: OkHttp and the Cast receiver speak nothing else.
     */
    fun liveStreamUrl(channelUrl: String, resolvedFor: String?, resolvedEntry: String?): String =
        resolvedEntry?.takeIf { resolvedFor == channelUrl && UrlSanitizer.isHttpUrl(it) } ?: channelUrl

    /**
     * Gate before [terminalEventAction] (beads_adagio-ir7.2). Dedupe first:
     * libVLC can send EndReached AND Stopped (or Error AND Stopped) for one
     * failure, and once a retry is pending or Error is shown the rest are
     * ignored. Then anything we caused keeps existing behaviour: a switch /
     * re-open / opening-state stop, a pending focus capture, the time-shift
     * buffer, a torn-down player with no media.
     */
    fun terminalGuard(
        retryPending: Boolean,
        isError: Boolean,
        switching: Boolean,
        captured: Boolean,
        bufferedFile: Boolean,
        hasMedia: Boolean,
    ): TerminalGuard = when {
        retryPending || isError -> TerminalGuard.Ignore
        switching || captured || bufferedFile || !hasMedia -> TerminalGuard.Default
        else -> TerminalGuard.Evaluate
    }

    /**
     * Play/pause button (beads_adagio-ir7.2 review B1). On-demand sources have
     * no channel, so Error/Idle must re-open the loaded item, not replay a channel.
     */
    fun toggleAction(state: PlaybackState, source: PlaybackSource?): ToggleAction = when (state) {
        PlaybackState.Playing, PlaybackState.CatchingUp -> ToggleAction.Pause
        PlaybackState.Paused -> ToggleAction.Resume
        is PlaybackState.Error, PlaybackState.Idle ->
            if (source is PlaybackSource.Library || source is PlaybackSource.Audiobook) ToggleAction.ReopenOnDemand
            else ToggleAction.PlayChannel
        PlaybackState.Buffering -> ToggleAction.PlayChannel
    }

    /**
     * Cast only ever carries channels (onCastSessionStarted), so on-demand
     * transport stays local even while a cast session is connected (ir7.3 #1).
     */
    fun castOwnsTransport(isCasting: Boolean, hasChannel: Boolean) = isCasting && hasChannel

    /**
     * Whether a sleep-timer pause posted for book [postedItemId] may still pause + hold
     * (ir7.15.6). Keyed to the book, not the player generation: a focus-loss stop of an
     * opening file bumps the generation but must not void the pause (review M).
     * ponytail: a same-id reload (restart, another episode of the show) inside the post's
     * ms window gets paused too — redundant, never an auto-resume; key to a per-load
     * counter captured on Main if that ever matters.
     */
    internal fun sleepPauseApplies(current: PlaybackSource?, postedItemId: String): Boolean =
        (current as? PlaybackSource.Audiobook)?.libraryItemId == postedItemId

    /**
     * Whether starting [next] zeroes the session listening timer (beads_adagio-5p5), mirroring
     * iOS AudioPlayerService: radio resets only on a channel change (retries/replays keep
     * counting), every library track start resets, and an audiobook keeps counting across
     * its files. Deviation: iOS never resets between two different books (its timer leaks
     * across them); a new book starts at zero here.
     * [isReopen]: re-opening the same item to resume (focus restart, error retry) is not a new start.
     */
    fun resetsListeningTime(previous: PlaybackSource?, next: PlaybackSource, isReopen: Boolean = false): Boolean = if (isReopen) false else when (next) {
        is PlaybackSource.Radio -> (previous as? PlaybackSource.Radio)?.channel?.id != next.channel.id
        is PlaybackSource.Library -> true
        is PlaybackSource.Audiobook -> (previous as? PlaybackSource.Audiobook)?.libraryItemId != next.libraryItemId
    }

    /** Whether the timer's segment runs in [state]; leaving these states folds it in (dead time never counts). */
    fun countsListening(state: PlaybackState): Boolean = state is PlaybackState.Playing || state is PlaybackState.CatchingUp

    /** What resume() does — every play (in-app, session, AA, headset) routes here (ir7.3 #1/#2). */
    fun resumeRoute(
        state: PlaybackState,
        source: PlaybackSource?,
        isCasting: Boolean,
        hasChannel: Boolean,
        hasFocusCapture: Boolean,
        hasReceivedPlayingEvent: Boolean,
    ): ResumeRoute = when {
        castOwnsTransport(isCasting, hasChannel) -> ResumeRoute.CastPlay
        hasFocusCapture -> ResumeRoute.FocusPlan
        needsReopenOnResume(source, state, hasReceivedPlayingEvent) -> ResumeRoute.Reopen
        // Radio Error: dead media — play(channel) resets retries and opens fresh.
        state is PlaybackState.Error && hasChannel -> ResumeRoute.PlayChannel
        state is PlaybackState.Paused && source is PlaybackSource.Radio -> ResumeRoute.Radio
        else -> ResumeRoute.ResumeLocal
    }

    /**
     * Network came back (beads_adagio-ir7.4): reconnect the current channel only
     * from a terminal Error. Other states resolve on their own (Buffering/Playing)
     * or are user-driven (Idle/Paused); a channel switch or cast owns playback.
     */
    fun shouldReconnectOnNetwork(state: PlaybackState, switching: Boolean, casting: Boolean): Boolean =
        !switching && !casting && state is PlaybackState.Error

    /**
     * Whether a libVLC Buffering event shows as Buffering: only before audio starts. Mid-playback
     * refills (live or behind live) send no new Playing event, so they would leave it stuck and
     * stop the listening timer (beads_adagio-6ir).
     */
    fun showsBuffering(percent: Float, state: PlaybackState): Boolean = percent < 100f && !countsListening(state)

    /** Permanent focus loss pauses loaded radio, keeping its buffer (time-shift spec E11); anything else stops. */
    fun pausesOnFocusLoss(source: PlaybackSource?, state: PlaybackState): Boolean =
        source is PlaybackSource.Radio && (countsListening(state) || state is PlaybackState.Paused)

    private const val MICROS_PER_SECOND = 1_000_000L
}

/** libVLC events that end the current input (beads_adagio-ir7.2). */
enum class TerminalEvent {
    /**
     * Kept for safety, not expected on libVLC 3.x (ir7.17): Stopped only follows our
     * own stop(), whose events the wrapper drops as stale, so the Stopped ->
     * FailNeverPlayed/RetryZeroBytes mapping should never fire.
     */
    Stopped,
    EndReached,
    Error,
}

/** Outcome of [PlaybackContract.terminalEventAction]. */
enum class TerminalAction {
    /** Existing behaviour: Stopped no-op, EndReached per [EndReachedPolicy], radio Error retries. */
    Default,

    /** Halt with [NEVER_PLAYED_MESSAGE]; never auto-advance. */
    FailNeverPlayed,

    /** On-demand error after audio played: halt with [PLAYBACK_ERROR_MESSAGE]; never auto-advance. */
    FailPlaybackError,

    /** Radio closed with 0 bytes (e.g. Icecast at its listener cap): retry via retryConnection. */
    RetryZeroBytes,

    /** The input was a playlist libVLC expanded into sub-items (te9): play the first one. */
    PlaySubItem,
}

/** Nested playlist levels followed per play (m3u -> pls -> stream is 2). */
const val MAX_PLAYLIST_EXPANSIONS = 3

const val NEVER_PLAYED_MESSAGE = "This stream couldn't be played."
const val PLAYBACK_ERROR_MESSAGE = "Playback error"

/** Radio 0-byte retries exhausted (e.g. Icecast at its listener cap). */
const val ZERO_BYTES_MESSAGE = "Station isn't accepting connections"

/** Outcome of [PlaybackContract.terminalGuard]. */
enum class TerminalGuard {
    /** Already handled (retry pending / Error shown): drop the event. */
    Ignore,

    /** Event we caused: existing behaviour, skip the never-played check. */
    Default,

    /** Run [PlaybackContract.terminalEventAction]. */
    Evaluate,
}

/** Outcome of [PlaybackContract.toggleAction]. */
enum class ToggleAction { Pause, Resume, PlayChannel, ReopenOnDemand }

/** Outcome of [PlaybackContract.resumeRoute]. */
enum class ResumeRoute { CastPlay, FocusPlan, Reopen, PlayChannel, Radio, ResumeLocal }

/** Outcome of [PlaybackContract.focusResumePlan]. */
sealed interface FocusResumePlan {
    /** Stale capture: tear down its time-shift state, resume nothing. */
    data object Drop : FocusResumePlan

    /** Live radio: resume from the time-shift buffer, or live without one. */
    data object ResumeRadio : FocusResumePlan

    /** On-demand, short interruption or local file: plain resume of the paused player. */
    data object ResumeInPlace : FocusResumePlan

    /**
     * On-demand: re-open [source] at [positionMs] and [rate]. The paused HTTP
     * stream may have been closed by the server during a long interruption, so
     * a plain play() would hit EndReached and auto-advance.
     */
    data class Restart(val source: PlaybackSource, val positionMs: Long, val rate: Float) : FocusResumePlan
}
