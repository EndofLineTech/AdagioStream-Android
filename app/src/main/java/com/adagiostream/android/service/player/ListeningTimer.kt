package com.adagiostream.android.service.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Session listening timer (beads_adagio-5p5): accumulated time plus the running segment's
 * start. [clock] must be monotonic (SystemClock.elapsedRealtime), so a wall-clock change
 * can't make the timer jump; every reader of [segmentStartMs] uses the same clock.
 */
class ListeningTimer(private val clock: () -> Long) {
    private val _accumulatedMs = MutableStateFlow(0L)
    val accumulatedMs: StateFlow<Long> = _accumulatedMs

    /** Running segment start on [clock] (0 = not running). */
    private val _segmentStartMs = MutableStateFlow(0L)
    val segmentStartMs: StateFlow<Long> = _segmentStartMs

    /** Starts a segment; a repeated start mid-segment keeps the original one. */
    fun start() {
        if (_segmentStartMs.value == 0L) _segmentStartMs.value = clock()
    }

    /** Folds the running segment into the accumulated time. */
    fun fold() {
        val start = _segmentStartMs.value
        if (start > 0L) {
            _accumulatedMs.value += clock() - start
            _segmentStartMs.value = 0L
        }
    }

    fun reset() {
        _accumulatedMs.value = 0L
        _segmentStartMs.value = 0L
    }
}
