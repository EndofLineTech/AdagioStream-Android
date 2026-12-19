package com.adagiostream.android.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** Ticks every second and returns a formatted elapsed time string, or null when [startedAt] is null. */
@Composable
fun rememberElapsedTime(startedAt: Long?): String? {
    if (startedAt == null) return null

    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(5_000L)
        }
    }

    val elapsed = ((now - startedAt) / 1000L).coerceAtLeast(0)
    return formatElapsed(elapsed)
}

/**
 * Ticks every second while a segment is running and returns the formatted session
 * listening time, or null when nothing has been listened to yet.
 *
 * [segmentStartMs] is the player's own segment start (0 = paused/stopped), so a
 * surface opened mid-session shows the full time rather than counting from the
 * moment it was composed (beads_adagio-5p5).
 */
@Composable
fun rememberListeningTime(accumulatedMs: Long, segmentStartMs: Long): String? {
    if (accumulatedMs == 0L && segmentStartMs == 0L) return null

    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }

    LaunchedEffect(segmentStartMs) {
        while (segmentStartMs > 0L) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }

    return formatElapsed(listeningElapsedMs(accumulatedMs, segmentStartMs, now) / 1000L)
}

/** Accumulated time plus the running segment, if any (iOS: start.addingTimeInterval(-accumulated)). */
internal fun listeningElapsedMs(accumulatedMs: Long, segmentStartMs: Long, nowMs: Long): Long =
    accumulatedMs + if (segmentStartMs > 0L) (nowMs - segmentStartMs).coerceAtLeast(0L) else 0L

internal fun formatElapsed(totalSeconds: Long): String {
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) {
        "%d:%02d:%02d".format(h, m, s)
    } else {
        "%d:%02d".format(m, s)
    }
}
