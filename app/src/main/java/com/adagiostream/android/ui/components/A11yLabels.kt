package com.adagiostream.android.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics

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

    fun downloadAllProgress(done: Int, total: Int): String = "$done of $total complete"
}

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
