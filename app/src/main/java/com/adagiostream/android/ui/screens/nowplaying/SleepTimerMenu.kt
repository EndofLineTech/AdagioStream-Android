package com.adagiostream.android.ui.screens.nowplaying

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.SleepTimer

/**
 * The sleep timer's pill and menu, on every Now Playing sheet (beads_adagio-g9y). Collects the
 * per-second countdown itself, so only this subtree recomposes each tick.
 */
@Composable
internal fun SleepTimerMenu(viewModel: NowPlayingViewModel) {
    val timer by viewModel.sleepTimer.collectAsStateWithLifecycle()
    var expanded by remember { mutableStateOf(false) }
    Box {
        val spoken = sleepTimerSpoken(timer)
        FilledTonalButton(onClick = { expanded = true }, modifier = Modifier.semantics { contentDescription = spoken }) {
            Icon(Icons.Default.Bedtime, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(sleepTimerLabel(timer), modifier = Modifier.clearAndSetSemantics {}) // the seconds aren't for TalkBack
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Text(
                "Sleep timer",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics { heading() },
            )
            val choose = { option: SleepTimer ->
                viewModel.setSleepTimer(option)
                expanded = false
            }
            SleepTimerItem("Off", selected = timer == SleepTimer.Off) { choose(SleepTimer.Off) }
            SleepTimer.MINUTE_OPTIONS.forEach { minutes ->
                SleepTimerItem("$minutes minutes", selected = (timer as? SleepTimer.Countdown)?.minutes == minutes) {
                    choose(SleepTimer.Countdown(minutes))
                }
            }
            viewModel.endOfItemOption()?.let { (label, option) ->
                SleepTimerItem(label, selected = sleepTimerLabel(timer) == label, available = option != null) {
                    viewModel.endOfItemOption()?.option?.let(choose) // the chapter may have changed while the menu was open
                }
            }
        }
    }
}

@Composable
private fun SleepTimerItem(text: String, selected: Boolean, available: Boolean = true, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Column {
                Text(text)
                if (!available) Text("Not available here", style = MaterialTheme.typography.bodySmall)
            }
        },
        leadingIcon = if (selected) {
            { Icon(Icons.Default.Check, contentDescription = null) }
        } else null,
        enabled = available,
        onClick = onClick,
        modifier = Modifier.semantics { this.selected = selected },
    )
}

/** The menu's end-of-item row; [option] null = shown, but not available at this position. */
internal data class EndOfItemOption(val label: String, val option: SleepTimer?)

/** The row for [source], or null if it has none. [chapterEnd]: of the chapter being played, null in a gap. */
internal fun endOfItemOption(source: PlaybackSource?, hasChapters: Boolean, chapterEnd: Double?): EndOfItemOption? = when (source) {
    is PlaybackSource.Library -> EndOfItemOption("End of track", SleepTimer.EndOfTrack)
    is PlaybackSource.Audiobook -> when {
        source.episodeId != null -> EndOfItemOption("End of episode", SleepTimer.EndOfEpisode)
        hasChapters -> EndOfItemOption("End of chapter", chapterEnd?.let(SleepTimer::EndOfChapter))
        else -> null
    }
    is PlaybackSource.Radio, null -> null // radio has no reliable track boundary
}

/** Pill text; the countdown rounds UP to whole seconds. */
internal fun sleepTimerLabel(timer: SleepTimer): String = when (timer) {
    SleepTimer.Off -> "Sleep timer"
    is SleepTimer.Countdown -> formatPlaybackTime((timer.remainingMs + 999) / 1000)
    is SleepTimer.EndOfChapter -> "End of chapter"
    SleepTimer.EndOfEpisode -> "End of episode"
    SleepTimer.EndOfTrack -> "End of track"
}

/** Pill for TalkBack: minutes, rounded UP, so it doesn't change every second. */
internal fun sleepTimerSpoken(timer: SleepTimer): String = "Sleep timer, " + when (timer) {
    SleepTimer.Off -> "off"
    is SleepTimer.Countdown -> when (val minutes = (timer.remainingMs + 59_999) / 60_000) {
        1L -> if (timer.remainingMs < 60_000) "less than a minute remaining" else "1 minute remaining"
        else -> "$minutes minutes remaining"
    }
    else -> sleepTimerLabel(timer).replaceFirstChar(Char::lowercase)
}
