package com.adagiostream.android.ui.screens.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.ui.components.A11yLabels
import kotlinx.coroutines.launch

/**
 * Audiobook chapter list (beads_adagio-ir7.15.3, Android-only — iOS has none).
 * Opened from [AudiobookNowPlayingSheet]; tapping a row seeks to the chapter's
 * start via the coordinator's whole-book seek, then closes.
 *
 * The current chapter is read once on open (no poll): the list is short-lived,
 * and the sheet's per-tick state stays in AudiobookScrubber (PR #42 review N1).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudiobookChapterListSheet(
    viewModel: NowPlayingViewModel,
    onDismiss: () -> Unit,
) {
    val chapters = remember { viewModel.audiobookChapters() }
    val rows = remember(chapters) { chapterRows(chapters) }
    val currentIndex = remember(chapters) { currentChapterIndex(chapters, viewModel.audiobookCurrentChapter()) }
    // Opens with the current chapter near the top (a couple of rows of context above it).
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = ((currentIndex ?: 0) - 2).coerceAtLeast(0))
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Text(
            text = "Chapters",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 480.dp),
        ) {
            itemsIndexed(rows) { index, row ->
                val isCurrent = index == currentIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                            else MaterialTheme.colorScheme.surface,
                        )
                        .clickable(onClickLabel = "play from this chapter") {
                            viewModel.audiobookSeekTo(row.seekSeconds)
                            // Animate the sheet out before removing it, like a swipe-dismiss.
                            scope.launch { sheetState.hide() }.invokeOnCompletion { onDismiss() }
                        }
                        .semantics { selected = isCurrent }
                        // M3 list-item height; single-line rows were 44dp (< 48dp touch target).
                        .heightIn(min = 56.dp)
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    Text(
                        text = row.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = color,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = row.startLabel,
                        modifier = Modifier.semantics { contentDescription = "starts at ${A11yLabels.spokenTimes(row.startLabel)}" },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isCurrent) color else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

// ---- Pure logic (unit-tested in AudiobookChapterListLogicTest) ----------------

/** One chapter-list row: display title, start-time label, and the book-global seek target. */
internal data class ChapterRow(val title: String, val startLabel: String, val seekSeconds: Double)

/** Rows for [chapters] (already sorted by the coordinator). Blank titles become "Chapter N". */
internal fun chapterRows(chapters: List<AbsChapter>): List<ChapterRow> =
    chapters.mapIndexed { i, c ->
        val start = c.start.coerceAtLeast(0.0)
        ChapterRow(
            title = c.title.ifBlank { "Chapter ${i + 1}" },
            startLabel = formatPlaybackTime(start.toLong()),
            seekSeconds = start,
        )
    }

/** Index of [current] in [chapters], or null when there is none / it isn't listed. */
internal fun currentChapterIndex(chapters: List<AbsChapter>, current: AbsChapter?): Int? =
    current?.let { chapters.indexOf(it) }?.takeIf { it >= 0 }
