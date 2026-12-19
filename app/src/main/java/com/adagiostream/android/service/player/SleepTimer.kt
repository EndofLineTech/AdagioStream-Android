package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The app's one sleep timer, for every kind of content (beads_adagio-g9y, iOS docs/design/sleep-timer.md).
 * The decisions are pure and live here; [SleepTimerRunner] drives them for [VLCPlayerWrapper].
 */
sealed interface SleepTimer {
    data object Off : SleepTimer

    /** Pauses after [remainingMs] more milliseconds of audible real time; [minutes] = the chosen option. */
    data class Countdown(val remainingMs: Long, val minutes: Int) : SleepTimer {
        constructor(minutes: Int) : this(minutes * 60_000L, minutes)
    }

    /** Pauses once the book-global position reaches [chapterEnd] seconds. */
    data class EndOfChapter(val chapterEnd: Double) : SleepTimer

    data object EndOfEpisode : SleepTimer

    data object EndOfTrack : SleepTimer

    companion object {
        /** The minute options offered in the menu. */
        val MINUTE_OPTIONS = listOf(5, 10, 15, 30, 45, 60)

        /** The end of a countdown fades out over this long. */
        const val FADE_MS = 10_000L

        /** File lengths and chapter marks disagree a little: a chapter ending this close after its file ends with it. */
        const val CHAPTER_TOLERANCE_SECONDS = 0.5

        /** Firing this close to the end of an item counts as its end: there may be nothing left to open it at. */
        const val END_MS = 1_000L

        /** One tick, [elapsedMs] after the previous one. A non-Off timer returning [Off] means "fire" (pause now). */
        fun advance(timer: SleepTimer, elapsedMs: Long, playing: Boolean, positionSeconds: Double): SleepTimer = when (timer) {
            is Countdown -> when {
                !playing -> timer
                timer.remainingMs - elapsedMs <= 0 -> Off
                else -> timer.copy(remainingMs = timer.remainingMs - elapsedMs)
            }
            is EndOfChapter -> if (playing && positionSeconds >= timer.chapterEnd) Off else timer
            Off, EndOfEpisode, EndOfTrack -> timer // these end with the player's own end event: see [endsWith]
        }

        /** The player's volume under [timer], in percent: 100, then a straight line down over the last [FADE_MS]. */
        fun fadePercent(timer: SleepTimer): Int =
            if (timer is Countdown) ((timer.remainingMs * 100 + FADE_MS - 1) / FADE_MS).coerceAtMost(100).toInt() else 100

        /** Whether the file [source] is playing ends where [timer] has to pause. */
        fun endsWith(timer: SleepTimer, source: PlaybackSource?): Boolean = when (timer) {
            is EndOfChapter -> source is PlaybackSource.Audiobook &&
                (timer.chapterEnd <= source.fileEndSeconds + CHAPTER_TOLERANCE_SECONDS || source.fileEndSeconds >= source.totalDurationSeconds)
            EndOfEpisode -> source is PlaybackSource.Audiobook && source.episodeId != null
            EndOfTrack -> source is PlaybackSource.Library
            Off, is Countdown -> false
        }

        /** What an end-of-item timer is about; another value means the listener moved on to something else (spec S3). */
        fun itemKey(source: PlaybackSource?): String? = when (source) {
            is PlaybackSource.Radio -> "radio ${source.channel.id}"
            is PlaybackSource.Library -> "track ${source.currentTrack.id}"
            is PlaybackSource.Audiobook -> "book ${source.libraryItemId} ${source.episodeId}"
            null -> null
        }

        /** Toast for the option the listener has just chosen. */
        fun confirmation(timer: SleepTimer): String = when (timer) {
            Off -> "Sleep timer off"
            is Countdown -> "Sleep timer set for ${timer.minutes} minutes"
            is EndOfChapter -> "Playback will pause at the end of this chapter"
            EndOfEpisode -> "Playback will pause at the end of this episode"
            EndOfTrack -> "Playback will pause at the end of this track"
        }
    }
}

/** The system volume [level] of the [output] in use: Android keeps one for each. */
internal data class SystemVolume(val output: Any, val level: Double)

/** Runs [SleepTimer] against the player. Main thread only. */
internal class SleepTimerRunner(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val isAudible: () -> Boolean,
    /** The player has been told to stop: nothing it is told after that can be heard before the next item. */
    private val isStopped: () -> Boolean,
    private val bookPosition: () -> Double,
    private val systemVolume: () -> SystemVolume,
    private val setVolume: (percent: Int) -> Unit,
    private val pause: (fired: SleepTimer) -> Unit,
) {
    private val _timer = MutableStateFlow<SleepTimer>(SleepTimer.Off)
    val timer: StateFlow<SleepTimer> = _timer
    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Toasts. */
    val events: SharedFlow<String> = _events

    private var job: Job? = null
    private var itemKey: String? = null
    private var isPlaying = false
    private var volume = 100
    /** The system volume the fade started at: any other value on the same output is the listener's own doing, and ends the fade. */
    private var volumeAtFadeStart: SystemVolume? = null
    private var fadeAborted = false
    private var seekSettledAtMs = 0L

    /** The listener chose [option] from the menu. */
    fun choose(option: SleepTimer) {
        if (itemKey == null) return
        _timer.value = option
        volumeAtFadeStart = null
        fadeAborted = false
        fade()
        _events.tryEmit(SleepTimer.confirmation(option))
        job?.cancel()
        job = scope.launch {
            var last = clock()
            while (_timer.value != SleepTimer.Off) {
                val remainingMs = (_timer.value as? SleepTimer.Countdown)?.remainingMs ?: 0L
                delay(if (remainingMs > SleepTimer.FADE_MS + SLOW_TICK_MS) SLOW_TICK_MS else FAST_TICK_MS)
                val now = clock()
                tick(now - last, now)
                last = now
            }
        }
    }

    private fun tick(elapsedMs: Long, now: Long) {
        val before = _timer.value
        if (before == SleepTimer.Off) return // turned off since the last tick: not a fire
        // Right after a seek the player still reports the old position, which can be past the new chapter's end.
        if (before is SleepTimer.EndOfChapter && now < seekSettledAtMs) return
        val position = if (before is SleepTimer.EndOfChapter) bookPosition() else 0.0
        val after = SleepTimer.advance(before, elapsedMs, isAudible(), position)
        _timer.value = after
        // Fired: stay silent until the player has really paused, see [onState].
        if (after == SleepTimer.Off) pause(before) else if (isPlaying) fade()
    }

    private fun fade() {
        val percent = SleepTimer.fadePercent(_timer.value)
        if (percent < 100) {
            val now = systemVolume()
            // Headphones have their own level: only a change on the same output is the listener's.
            if (volumeAtFadeStart?.output == now.output && volumeAtFadeStart != now) fadeAborted = true
            volumeAtFadeStart = now
        }
        setPlayerVolume(if (fadeAborted) 100 else percent)
    }

    private fun setPlayerVolume(percent: Int) {
        if (percent == volume) return
        volume = percent
        setVolume(percent)
    }

    /** Every playback state goes through here, so no way of ending the fade leaves the volume down. */
    fun onState(state: PlaybackState) {
        isPlaying = PlaybackContract.countsListening(state)
        when {
            isPlaying -> fade()
            volume == 100 -> Unit
            isStopped() -> setPlayerVolume(100)
            // Another station was chosen, and the old one is heard until it is stopped, which comes back here.
            state is PlaybackState.Buffering -> Unit
            else -> scope.launch {
                delay(RESTORE_DELAY_MS) // libVLC pauses a moment after it is told to
                if (!isPlaying) setPlayerVolume(100)
            }
        }
    }

    /** What plays now; null = stopped. A countdown is about the listener and goes on, an item timer is about its item. */
    fun onSource(source: PlaybackSource?) {
        val key = SleepTimer.itemKey(source)
        val changed = key != itemKey
        itemKey = key
        val timer = _timer.value
        // Only the listener changes stations, so is awake. A track or episode may have followed by itself.
        // Not by the volume: a pause has restored it already.
        if (changed && source is PlaybackSource.Radio && SleepTimer.fadePercent(timer) < 100) fadeAborted = true
        if (key == null) _timer.value = SleepTimer.Off
        else if (changed && timer != SleepTimer.Off && timer !is SleepTimer.Countdown) turnOff()
    }

    /** See [AudiobookFilePlayer.retargetSleepTimer]. */
    fun retargetChapter(chapterEnd: Double?) {
        if (_timer.value !is SleepTimer.EndOfChapter) return
        seekSettledAtMs = clock() + SEEK_SETTLE_MS
        if (chapterEnd != null) _timer.value = SleepTimer.EndOfChapter(chapterEnd) else turnOff()
    }

    /** [source]'s file has ended. True = that is where the timer was set to pause, and it is now off. */
    fun firesAtEndOf(source: PlaybackSource?): Boolean {
        if (!SleepTimer.endsWith(_timer.value, source)) return false
        _timer.value = SleepTimer.Off
        return true
    }

    private fun turnOff() {
        _timer.value = SleepTimer.Off
        _events.tryEmit("Sleep timer turned off")
    }

    private companion object {
        const val SLOW_TICK_MS = 1_000L
        const val FAST_TICK_MS = 200L
        const val RESTORE_DELAY_MS = 300L
        const val SEEK_SETTLE_MS = 1_500L
    }
}
