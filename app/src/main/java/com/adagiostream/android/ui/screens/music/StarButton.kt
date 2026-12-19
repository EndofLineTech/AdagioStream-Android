package com.adagiostream.android.ui.screens.music

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * A toggle button that renders a filled star when [starred] is true and an
 * outlined star when false (baw.5.2).
 *
 * Used for tracks (album, genre, playlist rows), the album detail header and
 * the artist detail top bar (beads_adagio-4ik, iOS NavidromeStarButton).
 * [onToggle] is called when the user taps the button; callers are responsible
 * for optimistic state updates.
 */
@Composable
fun StarButton(starred: Boolean, onToggle: () -> Unit, itemName: String) {
    // Announce "<name>, Starred" once: the name is the label, the state rides on stateDescription.
    IconToggleButton(
        checked = starred,
        onCheckedChange = { onToggle() },
        modifier = Modifier.semantics {
            contentDescription = itemName
            stateDescription = if (starred) "Starred" else "Not starred"
        },
    ) {
        Icon(if (starred) Icons.Filled.Star else Icons.Outlined.Star, contentDescription = null)
    }
}

internal const val STAR_OFFLINE_MESSAGE = "You're offline. Turn off Offline Mode to change stars."
internal const val STAR_FAILED_MESSAGE = "Failed to update star."

/** Star-toggle failure alert (iOS "Star Error"); null [message] shows nothing. */
@Composable
fun StarErrorDialog(message: String?, onDismiss: () -> Unit) {
    if (message == null) return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Star Error") },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
    )
}

/**
 * Read-only starred marker for compact browse rows such as search results
 * (beads_adagio-4ik, iOS NavidromeStarIndicator). Renders nothing when not starred.
 */
@Composable
fun StarredIndicator(starred: Boolean) {
    if (starred) {
        Icon(
            Icons.Filled.Star,
            contentDescription = "Starred",
            modifier = Modifier.size(14.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}
