package com.adagiostream.android.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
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

    private val clock = Regex("""\d+(:\d\d){1,2}""")

    /** [text] with its clock times in words: "Playing \u00B7 1:05" is "Playing, 1 minute 5 seconds". */
    fun spokenTimes(text: String): String = text.replace(clock) { time ->
        spokenDuration(time.value.split(':').fold(0L) { total, part -> total * 60 + part.toLong() } * 1_000)
    }.replace(Regex(" [\u00B7\u2022] "), ", ")

    /** As on iOS, Play while a station connects, although a tap then pauses. */
    fun playPause(state: PlaybackState): String = if (PlaybackContract.countsListening(state)) "Pause" else "Play"

    fun upNext(title: String, index: Int, playing: Boolean): String =
        if (playing) "$title, now playing" else "$title, track ${index + 1}"

    fun downloadAllProgress(done: Int, total: Int): String = "$done of $total complete"
}

/** For a [text] with clock times in it. Not a live region: many of them count up every second. */
internal fun Modifier.spokenTimes(text: String): Modifier = semantics { contentDescription = A11yLabels.spokenTimes(text) }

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
