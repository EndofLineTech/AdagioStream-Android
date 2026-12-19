package com.adagiostream.android.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.PlaybackContract
import com.adagiostream.android.service.player.spokenDuration

/** Pure label builders for TalkBack, kept out of composables so they can be unit tested. */
internal object A11yLabels {
    /** Row actions replacing a drag handle: label to target index. */
    fun moveTargets(index: Int, lastIndex: Int): List<Pair<String, Int>> = buildList {
        if (index > 0) add("Move Up" to index - 1)
        if (index < lastIndex) add("Move Down" to index + 1)
    }

    fun baseRunners(first: Boolean, second: Boolean, third: Boolean): String {
        val bases = listOfNotNull("first".takeIf { first }, "second".takeIf { second }, "third".takeIf { third })
        return when (bases.size) {
            0 -> "Bases empty"
            3 -> "Bases loaded"
            1 -> "Runner on ${bases[0]}"
            else -> "Runners on ${bases[0]} and ${bases[1]}"
        }
    }

    fun playedTimes(n: Int): String = if (n == 1) "played 1 time" else "played $n times"

    fun groupHeader(group: String, count: Int): String =
        if (count == 1) "$group, 1 channel" else "$group, $count channels"

    fun favoriteChannel(channel: String, favorited: Boolean): String =
        if (favorited) "Remove $channel from favorites" else "Add $channel to favorites"

    fun favoritedState(favorited: Boolean): String = if (favorited) "Favorited" else "Not favorited"

    fun expandedState(expanded: Boolean): String = if (expanded) "Expanded" else "Collapsed"

    /** m:ss or h:mm:ss standing alone, not part of an address such as 1.5:8009. */
    private val CLOCK = Regex("""(?<![\w.:])\d+(:[0-5]\d){1,2}(?![\w:])""")

    /** [text] with its clock times in words: "Playing \u00B7 1:05" is "Playing, 1 minute 5 seconds". Rounded down to [stepSeconds]. */
    fun spokenTimes(text: String, stepSeconds: Long = 1): String = text.replace(CLOCK) { time ->
        val seconds = time.value.split(':').fold(0L) { total, part -> total * 60 + part.toLong() }
        spokenDuration(seconds / stepSeconds * stepSeconds * 1_000)
    }.replace(" \u00B7 ", ", ").replace(" \u2022 ", ", ")

    fun upNext(title: String, index: Int, playing: Boolean): String =
        if (playing) "$title, now playing" else "$title, track ${index + 1}"

    fun downloadAllProgress(done: Int, total: Int): String = "$done of $total complete"
}

/**
 * For a [text] with a running time. TalkBack speaks every change of a focused label, or of one in a focused
 * row, live region or not. So this one changes every ten seconds, like the seek bar.
 */
internal fun Modifier.spokenRunningTime(text: String): Modifier =
    semantics { contentDescription = A11yLabels.spokenTimes(text, stepSeconds = 10) }

/** Play or Pause: what a tap does, also while something opens. */
@Composable
internal fun PlayPauseIcon(state: PlaybackState, modifier: Modifier = Modifier) {
    val pauses = PlaybackContract.buttonPauses(state)
    Icon(
        imageVector = if (pauses) Icons.Default.Pause else Icons.Default.PlayArrow,
        contentDescription = if (pauses) "Pause" else "Play",
        modifier = modifier,
    )
}

/** The bar across a player that is connecting. */
@Composable
internal fun BufferingBar(modifier: Modifier = Modifier) =
    LinearProgressIndicator(modifier = modifier.fillMaxWidth().semantics { contentDescription = "Buffering" })

/**
 * Move Up / Move Down actions so TalkBack users can reorder without dragging.
 * Apply it to (or inside) a merged, focusable row; [onMove] gets (from, to) like the drag callback.
 */
internal fun Modifier.reorderActions(
    index: Int,
    lastIndex: Int,
    onMove: (from: Int, to: Int) -> Unit,
    mergeDescendants: Boolean = false,
): Modifier = semantics(mergeDescendants = mergeDescendants) {
    customActions = A11yLabels.moveTargets(index, lastIndex).map { (label, to) ->
        CustomAccessibilityAction(label) { onMove(index, to); true }
    }
}
