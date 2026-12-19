package com.adagiostream.android.ui.screens.nowplaying

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.SleepTimer
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.ui.components.RetryableAsyncImage
import com.adagiostream.android.util.rememberListeningTime
import kotlinx.coroutines.delay
import kotlin.math.abs

/**
 * Audiobook full player (beads_adagio-ir7.15.2) — port of iOS NowPlayingView's
 * audiobook mode: cover, chapter / book / author, a chapter-relative scrubber
 * with a "Chapter X of Y • time left in book" caption, previous/next chapter,
 * play/pause, a speed menu, and the playback error. Podcast episodes play as
 * [PlaybackSource.Audiobook] too, so they get this sheet (no chapters → the
 * scrubber spans the whole episode), as on iOS.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudiobookNowPlayingSheet(
    book: PlaybackSource.Audiobook,
    onDismiss: () -> Unit,
    viewModel: NowPlayingViewModel,
) {
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val listeningTimeMs by viewModel.listeningTimeMs.collectAsStateWithLifecycle()
    val listeningSegmentStartMs by viewModel.listeningSegmentStartMs.collectAsStateWithLifecycle()
    val speed by viewModel.audiobookSpeed.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // Plain read: chapters only change with the book, and a new book recomposes via [book].
    val hasChapters = viewModel.audiobookChapters().isNotEmpty()
    val isActive = playbackState is PlaybackState.Playing || playbackState is PlaybackState.CatchingUp
    // Keyed on the book: a book change closes the list, so a tap can't seek book B
    // to a chapter read from book A. (Chapter changes keep the same libraryItemId.)
    var showChapters by remember(book.libraryItemId) { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (book.coverUrl != null) {
                RetryableAsyncImage(
                    model = book.coverUrl,
                    contentDescription = book.bookTitle,
                    modifier = Modifier
                        .size(160.dp)
                        .clip(RoundedCornerShape(16.dp)),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    modifier = Modifier.size(160.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // iOS yu8.4: chapter primary, book secondary, author caption.
            Text(
                text = book.chapterTitle ?: book.bookTitle,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            if (book.chapterTitle != null) {
                Text(
                    text = book.bookTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (!book.author.isNullOrEmpty()) {
                Text(
                    text = book.author,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (playbackState is PlaybackState.Buffering) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // The play button below re-opens the book after an error (ToggleAction.ReopenOnDemand).
            (playbackState as? PlaybackState.Error)?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = it.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }

            AudiobookScrubber(totalSeconds = book.totalDurationSeconds, viewModel = viewModel)

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Podcasts have no chapters: disabled rather than silently doing nothing.
                IconButton(onClick = { viewModel.audiobookPreviousChapter() }, enabled = hasChapters) {
                    Icon(Icons.Default.SkipPrevious, contentDescription = "Previous chapter", modifier = Modifier.size(36.dp))
                }
                FilledIconButton(onClick = { viewModel.togglePlayPause() }, modifier = Modifier.size(64.dp)) {
                    Icon(
                        imageVector = if (isActive) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (isActive) "Pause" else "Play",
                        modifier = Modifier.size(36.dp),
                    )
                }
                IconButton(onClick = { viewModel.audiobookNextChapter() }, enabled = hasChapters) {
                    Icon(Icons.Default.SkipNext, contentDescription = "Next chapter", modifier = Modifier.size(36.dp))
                }
                // ir7.15.3: Android-only chapter list; disabled like prev/next for podcasts.
                IconButton(onClick = { showChapters = true }, enabled = hasChapters) {
                    Icon(Icons.AutoMirrored.Filled.List, contentDescription = "Chapters", modifier = Modifier.size(36.dp))
                }
                // Android sibling-sheet parity (LibraryNowPlayingSheet); iOS dismisses with "Done".
                IconButton(onClick = { viewModel.stop() }) {
                    Icon(Icons.Default.Stop, contentDescription = "Stop", modifier = Modifier.size(36.dp))
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            SpeedMenu(speed = speed, onSelect = viewModel::setAudiobookSpeed)
            Spacer(modifier = Modifier.height(8.dp))
            SleepTimerMenu(hasChapters = hasChapters, viewModel = viewModel)

            rememberListeningTime(accumulatedMs = listeningTimeMs, segmentStartMs = listeningSegmentStartMs)?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (playbackState is PlaybackState.Paused) "Paused \u00B7 $it" else it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

    if (showChapters) {
        AudiobookChapterListSheet(viewModel = viewModel, onDismiss = { showChapters = false })
    }
}

/**
 * Scrubber + "Chapter X of Y" caption. Owns the 500 ms position/chapter poll so
 * only this subtree recomposes each tick, not the whole sheet (and not an open
 * speed menu) — same isolation as LibraryNowPlayingSheet's BitrateDisplay.
 */
@Composable
private fun AudiobookScrubber(totalSeconds: Double, viewModel: NowPlayingViewModel) {
    // Polled like PositionSeekBar: the coordinator exposes position/chapter as plain reads.
    var globalSeconds by remember { mutableDoubleStateOf(viewModel.audiobookPositionSeconds()) }
    var chapter by remember { mutableStateOf(viewModel.audiobookCurrentChapter()) }
    LaunchedEffect(Unit) {
        while (true) {
            globalSeconds = viewModel.audiobookPositionSeconds()
            chapter = viewModel.audiobookCurrentChapter()
            delay(500L)
        }
    }
    val scope = audiobookScrubScope(chapter, totalSeconds)

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        // Scrubbing stays enabled for audiobooks (PO decision).
        val durationMs = (scope.durationSeconds * 1000).toLong()
        // ponytail: a zero-length chapter hides the scrubber; iOS shows "--:--" instead.
        // Add a placeholder if such chapters turn up in real books.
        if (durationMs > 0) {
            Spacer(modifier = Modifier.height(8.dp))
            // key: restart the seek bar's drag/snap-back state when the chapter changes.
            key(scope.startSeconds) {
                PositionSeekBar(
                    positionMs = { (scope.positionOf(viewModel.audiobookPositionSeconds()) * 1000).toLong() },
                    durationMs = durationMs,
                    onSeek = { ms -> viewModel.audiobookSeekTo(scope.globalOf(ms / 1000.0)) },
                )
            }
        }
        bookProgressCaption(viewModel.audiobookChapters(), chapter, globalSeconds, totalSeconds)?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Apple-Podcasts-style speed menu (iOS 72i.3): a pill showing the rate, opening the steps. */
@Composable
private fun SpeedMenu(speed: Float, onSelect: (Float) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        FilledTonalButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics { contentDescription = "Playback speed ${speedLabel(speed)}" },
        ) {
            Text(speedLabel(speed))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            AudiobookPlaybackCoordinator.SPEED_STEPS.forEach { step ->
                DropdownMenuItem(
                    text = { Text(speedLabel(step)) },
                    leadingIcon = if (isSelectedSpeed(step, speed)) {
                        { Icon(Icons.Default.Check, contentDescription = "Selected") }
                    } else null,
                    onClick = {
                        onSelect(step)
                        expanded = false
                    },
                )
            }
        }
    }
}

/**
 * Sleep timer pill + menu (beads_adagio-ir7.15.4). Collects the per-second
 * countdown itself so only this subtree recomposes each tick (review N1).
 */
@Composable
private fun SleepTimerMenu(hasChapters: Boolean, viewModel: NowPlayingViewModel) {
    val timer by viewModel.audiobookSleepTimer.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    val label = sleepTimerLabel(timer)
    Box {
        FilledTonalButton(
            onClick = { expanded = true },
            modifier = Modifier.semantics {
                contentDescription = if (timer == SleepTimer.Off) "Sleep timer off" else "Sleep timer $label"
            },
        ) {
            Icon(Icons.Default.Bedtime, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(label)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            SleepTimerItem("Off", selected = timer == SleepTimer.Off) {
                viewModel.cancelSleepTimer()
                expanded = false
            }
            SleepTimer.MINUTE_OPTIONS.forEach { minutes ->
                SleepTimerItem("$minutes minutes", selected = (timer as? SleepTimer.Countdown)?.minutes == minutes) {
                    viewModel.startSleepTimer(minutes)
                    expanded = false
                }
            }
            if (hasChapters) {
                SleepTimerItem("End of chapter", selected = timer is SleepTimer.EndOfChapter) {
                    viewModel.startSleepTimerEndOfChapter()
                    expanded = false
                }
            }
        }
    }
}

/** A sleep-timer row with SpeedMenu's leading check on the active option. */
@Composable
private fun SleepTimerItem(text: String, selected: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text) },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = "Selected") }
        } else null,
        onClick = onClick,
    )
}

// ---- Pure logic (unit-tested in AudiobookNowPlayingLogicTest) ----------------

/** Pill text: "Sleep timer" when off, the countdown rounded UP to whole seconds, or "End of chapter". */
internal fun sleepTimerLabel(timer: SleepTimer): String = when (timer) {
    SleepTimer.Off -> "Sleep timer"
    is SleepTimer.Countdown -> formatPlaybackTime((timer.remainingMs + 999) / 1000)
    is SleepTimer.EndOfChapter -> "End of chapter"
}

/** The span the scrubber covers, in book-global seconds. */
internal data class ScrubScope(val startSeconds: Double, val durationSeconds: Double) {
    /** Book-global position → scrubber value, clamped into the scope. */
    fun positionOf(globalSeconds: Double): Double = (globalSeconds - startSeconds).coerceIn(0.0, durationSeconds)

    /** Scrubber value → book-global seek target, clamped into the scope. */
    fun globalOf(scrubSeconds: Double): Double = startSeconds + scrubSeconds.coerceIn(0.0, durationSeconds)
}

/**
 * iOS 4xw.3: with chapters the scrubber is CHAPTER-relative (crossing chapters
 * is the prev/next buttons' job); without, it spans the whole book.
 */
internal fun audiobookScrubScope(chapter: AbsChapter?, totalSeconds: Double): ScrubScope =
    if (chapter != null) ScrubScope(chapter.start, (chapter.end - chapter.start).coerceAtLeast(0.0))
    else ScrubScope(0.0, totalSeconds.coerceAtLeast(0.0))

/**
 * iOS 3h6.8: "Chapter X of Y • h:mm:ss left in book" under the chapter-relative
 * scrubber. Null without chapters or when [current] isn't in [chapters]; the
 * time-left part is dropped when the book duration is unknown.
 */
internal fun bookProgressCaption(
    chapters: List<AbsChapter>,
    current: AbsChapter?,
    globalSeconds: Double,
    totalSeconds: Double,
): String? {
    val index = chapters.indexOf(current ?: return null).takeIf { it >= 0 } ?: return null
    val position = "Chapter ${index + 1} of ${chapters.size}"
    if (totalSeconds <= 0) return position
    val remaining = (totalSeconds - globalSeconds).coerceAtLeast(0.0)
    return "$position • ${formatPlaybackTime(Math.round(remaining))} left in book"
}

/** m:ss under an hour, h:mm:ss from an hour up (iOS `durationString`). Negative → 0:00. */
internal fun formatPlaybackTime(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** "1x", "1.25x", "0.75x" — whole rates without a decimal (iOS `speedLabel`). */
internal fun speedLabel(rate: Float): String = "${rate.toString().removeSuffix(".0")}x"

/** Whether [step] is the active [speed] (tolerates float noise from persistence). */
internal fun isSelectedSpeed(step: Float, speed: Float): Boolean = abs(step - speed) < 0.01f
