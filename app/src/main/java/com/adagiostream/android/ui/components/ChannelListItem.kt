package com.adagiostream.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ESPNGameInfo
import com.adagiostream.android.model.TrackMetadata

/** Long-press menu entries in iOS order and wording (ChannelRowView): Program Guide, Add to M3U. */
internal fun channelRowMenu(
    onShowGuide: (() -> Unit)?,
    onAddToPlaylist: (() -> Unit)?,
): List<Pair<String, () -> Unit>> = listOfNotNull(
    onShowGuide?.let { "Program Guide" to it },
    onAddToPlaylist?.let { "Add to M3U" to it },
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChannelListItem(
    channel: Channel,
    onClick: () -> Unit,
    onFavoriteToggle: () -> Unit,
    modifier: Modifier = Modifier,
    trackMetadata: TrackMetadata? = null,
    espnGame: ESPNGameInfo? = null,
    currentProgram: String? = null,
    onLongClick: (() -> Unit)? = null,
    onShowGuide: (() -> Unit)? = null,
    leadingContent: @Composable (() -> Unit)? = null,
) {
    // With a guide action, long press opens a menu (as iOS's context menu); otherwise onLongClick runs directly.
    var showMenu by remember { mutableStateOf(false) }
    val menu = channelRowMenu(onShowGuide, onLongClick)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClickLabel = if (onShowGuide != null) "Show channel actions" else "Add to playlist",
                onLongClick = if (onShowGuide != null) ({ showMenu = true }) else onLongClick,
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingContent != null) {
            leadingContent()
        }

        if (channel.logoURL != null) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF303030)),
                contentAlignment = Alignment.Center,
            ) {
                RetryableAsyncImage(
                    model = channel.logoURL,
                    contentDescription = null, // the name is read from the row text
                    modifier = Modifier.size(48.dp),
                    contentScale = ContentScale.Fit,
                )
            }
        } else {
            Icon(
                imageVector = Icons.Default.Radio,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = channel.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
            )
            val subtitleText = when {
                trackMetadata != null -> "${trackMetadata.artist} \u2013 ${trackMetadata.title}"
                espnGame != null -> espnGame.displayText
                currentProgram != null -> currentProgram
                else -> channel.group
            }
            val subtitleColor = if (espnGame != null && espnGame.state == ESPNGameInfo.GameState.LIVE && trackMetadata == null) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (espnGame != null && espnGame.isMLBLive && trackMetadata == null) {
                    BaseballDiamond(
                        onFirst = espnGame.onFirst == true,
                        onSecond = espnGame.onSecond == true,
                        onThird = espnGame.onThird == true,
                        size = 16.dp,
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = subtitleColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        IconButton(
            onClick = onFavoriteToggle,
            modifier = Modifier.semantics {
                contentDescription = A11yLabels.favoriteChannel(channel.name, channel.isFavorite)
                stateDescription = A11yLabels.favoritedState(channel.isFavorite)
            },
        ) {
            Icon(
                imageVector = if (channel.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = null,
                tint = if (channel.isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
            menu.forEach { (label, action) ->
                DropdownMenuItem(text = { Text(label) }, onClick = { showMenu = false; action() })
            }
        }
    }
}
