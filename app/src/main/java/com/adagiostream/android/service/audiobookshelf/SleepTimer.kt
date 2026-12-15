package com.adagiostream.android.service.audiobookshelf

/**
 * Audiobook sleep timer state (beads_adagio-ir7.15.4, Android-only — iOS has
 * none). Owned by [AudiobookPlaybackCoordinator] so it survives the sheet
 * closing and the app backgrounding; [advance] is the whole decision, kept
 * pure so tests drive it with an injected clock.
 */
sealed interface SleepTimer {
    data object Off : SleepTimer

    /** Pauses after [remainingMs] more milliseconds of PLAYING wall-clock time. */
    data class Countdown(val remainingMs: Long) : SleepTimer

    /** Pauses once the book-global position reaches [chapterEnd] seconds. */
    data class EndOfChapter(val chapterEnd: Double) : SleepTimer

    companion object {
        /** The minute options offered in the sheet. */
        val MINUTE_OPTIONS = listOf(5, 10, 15, 30, 45, 60)

        /**
         * One tick: [elapsedMs] wall-clock since the previous tick. A non-Off
         * timer returning [Off] means "fire" (pause now).
         *
         * Countdown only counts while [playing] (PO-facing choice: a manual
         * pause freezes the timer rather than letting it expire unheard).
         */
        fun advance(timer: SleepTimer, elapsedMs: Long, playing: Boolean, positionSeconds: Double): SleepTimer =
            when (timer) {
                Off -> Off
                is Countdown -> when {
                    !playing -> timer
                    timer.remainingMs - elapsedMs <= 0 -> Off
                    else -> Countdown(timer.remainingMs - elapsedMs)
                }
                is EndOfChapter -> if (positionSeconds >= timer.chapterEnd) Off else timer
            }
    }
}
