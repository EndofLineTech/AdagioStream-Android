package com.adagiostream.android.ui.screens.channels

import com.adagiostream.android.ui.components.A11yLabels
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.ui.components.ChannelListItem
import com.adagiostream.android.ui.components.GroupHeader
import com.adagiostream.android.ui.screens.epg.EPGBottomSheet
import com.adagiostream.android.ui.screens.favorites.FavoritesViewModel
import com.adagiostream.android.ui.screens.m3us.AddToPlaylistSheet
import com.adagiostream.android.service.playlist.CustomPlaylistManager

/**
 * Whether the pinned Favorites section atop the channel list should render
 * (beads_adagio-15x.1).
 *
 * Pure so the filtering rule — hidden while a search is active, hidden when
 * there are no favorites — is unit-testable without Compose.
 */
internal fun shouldShowPinnedFavorites(searchQuery: String, favoritesCount: Int): Boolean =
    searchQuery.isBlank() && favoritesCount > 0

/**
 * What an empty Live or Guide list says: [message] (null if already shown above), a [hint], or a Retry button.
 * [isTitle]: [message] is a heading (as iOS's empty-state titles), not a sentence.
 */
internal data class EmptyListContent(
    val message: String?,
    val hint: String? = null,
    val showRetry: Boolean = false,
    val isTitle: Boolean = false,
)

/** Title, then hint, as on iOS: the title in a heading style when [EmptyListContent.isTitle]. */
@Composable
internal fun EmptyListText(content: EmptyListContent, modifier: Modifier = Modifier) {
    content.message?.let {
        Text(
            text = it,
            style = if (content.isTitle) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = if (content.isTitle) modifier.semantics { heading() } else modifier,
        )
    }
    content.hint?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = modifier,
        )
    }
}

/**
 * Shared by Live and the Guide once loading is over. Order: a search with no match is plain empty; then a
 * load error (with "Pull down to retry" where the screen can pull, else a Retry button); then
 * every-group-hidden; then, on Live ([hasAccounts] given), No Accounts or No Channels; else plain empty.
 * [errorShownAbove] is the red line Live already shows, not repeated. Copy is iOS's, with Android's
 * Settings paths (Settings → Manage Groups / Manage Accounts).
 */
internal fun emptyListContent(
    searchQuery: String,
    loadError: String?,
    providerGroupCount: Int,
    hasPullToRefresh: Boolean,
    errorShownAbove: String?,
    hasAccounts: Boolean? = null,
): EmptyListContent = when {
    searchQuery.isNotBlank() -> EmptyListContent("No channels available")
    loadError != null -> EmptyListContent(
        message = loadError.takeIf { it != errorShownAbove },
        hint = "Pull down to retry".takeIf { hasPullToRefresh },
        showRetry = !hasPullToRefresh,
    )
    providerGroupCount > 0 ->
        EmptyListContent("All Groups Hidden", "Enable groups in Settings → Manage Groups to see channels here.", isTitle = true)
    hasAccounts == false -> EmptyListContent("No Accounts", "Add an account in Settings → Manage Accounts to get started.", isTitle = true)
    hasAccounts == true -> EmptyListContent("No Channels", "No channels loaded from your accounts.", isTitle = true)
    else -> EmptyListContent("No channels available")
}

/** As iOS ChannelListView: an orange warning listing "<name>: <error>" for each failed account, with Retry. */
@Composable
internal fun FailedAccountsBanner(errors: List<String>, onRetry: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFFF9800))
        Text(
            text = errors.joinToString("\n"),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Retry") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelsScreen(
    viewModel: ChannelsViewModel = hiltViewModel(),
    favoritesViewModel: FavoritesViewModel = hiltViewModel(),
    onOpenGuide: () -> Unit = {},
    onManageFavorites: () -> Unit = {},
) {
    val groups by viewModel.filteredGroups.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val feedMetadata by viewModel.feedMetadata.collectAsStateWithLifecycle()
    val espnGames by viewModel.espnGames.collectAsStateWithLifecycle()
    val epgEntries by viewModel.epgEntries.collectAsStateWithLifecycle()
    val customPlaylists by viewModel.customPlaylists.collectAsStateWithLifecycle()
    val favorites by favoritesViewModel.favorites.collectAsStateWithLifecycle()
    val expandedGroups by viewModel.expandedGroups.collectAsStateWithLifecycle()
    val providerGroupCount by viewModel.providerGroupCount.collectAsStateWithLifecycle()
    val hasChannelAccounts by viewModel.hasChannelAccounts.collectAsStateWithLifecycle()
    val loadError by viewModel.loadError.collectAsStateWithLifecycle()
    val failedAccountErrors by viewModel.failedAccountErrors.collectAsStateWithLifecycle()
    var showEPGChannel by remember { mutableStateOf<Channel?>(null) }
    var addToPlaylistChannel by remember { mutableStateOf<Channel?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { viewModel.updateSearch(it) },
                modifier = Modifier.weight(1f).semantics { contentDescription = "Search channels" },
                placeholder = { Text("Search channels") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.updateSearch("") }) {
                            Icon(Icons.Default.Clear, contentDescription = "Clear")
                        }
                    }
                },
                singleLine = true,
            )
            IconButton(onClick = onOpenGuide) {
                Icon(Icons.Default.CalendarMonth, contentDescription = "Program guide")
            }
            Box {
                IconButton(onClick = { showOverflowMenu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Group options")
                }
                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Expand All") },
                        onClick = {
                            showOverflowMenu = false
                            viewModel.expandAllGroups()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Collapse All") },
                        onClick = {
                            showOverflowMenu = false
                            viewModel.collapseAllGroups()
                        },
                    )
                }
            }
        }

        if (isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        error?.let { msg ->
            Text(
                text = msg,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        // parity-2mr: some accounts loaded and others failed (when none loaded, the red error above says so).
        if (error == null && failedAccountErrors.isNotEmpty()) {
            FailedAccountsBanner(failedAccountErrors, onRetry = { viewModel.refresh() })
        }

        PullToRefreshBox(
            isRefreshing = isLoading,
            onRefresh = { viewModel.refresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            if (groups.isEmpty() && !isLoading) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    item {
                        val content = emptyListContent(
                            searchQuery, loadError ?: error, providerGroupCount,
                            hasPullToRefresh = true, errorShownAbove = error, hasAccounts = hasChannelAccounts,
                        )
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            EmptyListText(content, Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    if (shouldShowPinnedFavorites(searchQuery, favorites.size)) {
                        val favoritesExpanded =
                            isSectionExpanded(FAVORITES_EXPAND_KEY, searchQuery, expandedGroups)
                        item(key = "pinned_favorites_header") {
                            PinnedFavoritesHeader(
                                count = favorites.size,
                                isExpanded = favoritesExpanded,
                                onToggle = { viewModel.toggleGroupExpanded(FAVORITES_EXPAND_KEY) },
                                onManageClick = onManageFavorites,
                            )
                        }
                        if (favoritesExpanded) {
                            items(favorites, key = { "pinned_favorite_${it.id}" }) { channel ->
                                val epgProgram = epgEntries.epgFor(channel)?.firstOrNull { it.isCurrentlyAiring }?.title
                                ChannelListItem(
                                    channel = channel,
                                    onClick = { favoritesViewModel.playChannel(channel) },
                                    onFavoriteToggle = { favoritesViewModel.toggleFavorite(channel) },
                                    trackMetadata = feedMetadata[channel.id],
                                    espnGame = espnGames[channel.id],
                                    currentProgram = epgProgram,
                                    onLongClick = { addToPlaylistChannel = channel },
                                    onShowGuide = { showEPGChannel = channel },
                                )
                            }
                        }
                        item(key = "pinned_favorites_divider") {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        }
                    }
                    groups.forEach { group ->
                        val isExpanded = isSectionExpanded(group.name, searchQuery, expandedGroups)

                        item(key = "header_${group.name}") {
                            GroupHeaderWithMenu(
                                name = group.name,
                                count = group.channels.size,
                                isExpanded = isExpanded,
                                isFavorite = viewModel.isGroupFavorite(group.name),
                                onToggle = { viewModel.toggleGroupExpanded(group.name) },
                                onToggleFavorite = { viewModel.toggleGroupFavorite(group.name) },
                                // Other modes label sections by account/source, which are not hideable groups (as iOS).
                                onHide = if (viewModel.canHideGroup(group.name)) ({ viewModel.hideGroup(group.name) }) else null,
                            )
                        }

                        if (isExpanded) {
                            items(
                                items = group.channels,
                                key = { "channel_${it.id}" },
                            ) { channel ->
                                val epgProgram = epgEntries.epgFor(channel)?.firstOrNull { it.isCurrentlyAiring }?.title
                                ChannelListItem(
                                    channel = channel,
                                    onClick = { viewModel.playChannel(channel, group.channels) },
                                    onFavoriteToggle = { viewModel.toggleFavorite(channel) },
                                    trackMetadata = feedMetadata[channel.id],
                                    espnGame = espnGames[channel.id],
                                    currentProgram = epgProgram,
                                    onLongClick = { addToPlaylistChannel = channel },
                                    onShowGuide = { showEPGChannel = channel },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    showEPGChannel?.let { epgChannel ->
        LaunchedEffect(epgChannel) {
            if (epgChannel.xtreamStreamId != null) {
                viewModel.loadEPGForChannel(epgChannel)
            }
        }
        EPGBottomSheet(
            entries = epgEntries.epgFor(epgChannel) ?: emptyList(),
            channelName = epgChannel.name,
            onDismiss = { showEPGChannel = null },
        )
    }

    addToPlaylistChannel?.let { channel ->
        AddToPlaylistSheet(
            channel = channel,
            playlistManager = viewModel.playlistManager,
            playlists = customPlaylists,
            onDismiss = { addToPlaylistChannel = null },
        )
    }
}

/**
 * Header for the Favorites section atop the channel list (beads_adagio-15x.1),
 * collapsible like every group section (beads_adagio-59p.4.1) via the
 * [FAVORITES_EXPAND_KEY] sentinel.
 *
 * The Favorites tab was removed from the bottom nav; reordering favorites
 * still needs a home, so "Manage" reopens the existing [FavoritesScreen] —
 * reusing its drag-to-reorder UX rather than re-implementing it inline here.
 */
@Composable
private fun PinnedFavoritesHeader(
    count: Int,
    isExpanded: Boolean,
    onToggle: () -> Unit,
    onManageClick: () -> Unit,
) {
    val rotation by animateFloatAsState(
        targetValue = if (isExpanded) 180f else 0f,
        label = "chevron",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                heading()
                stateDescription = A11yLabels.expandedState(isExpanded)
            }
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Default.Star,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(end = 8.dp),
        )
        Text(
            text = "Favorites",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onManageClick) {
            Text("Manage")
        }
        Text(
            text = "$count",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = Icons.Default.ExpandMore,
            contentDescription = null, // state is on the row
            modifier = Modifier.rotate(rotation),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun GroupHeaderWithMenu(
    name: String,
    count: Int,
    isExpanded: Boolean,
    isFavorite: Boolean,
    onToggle: () -> Unit,
    onToggleFavorite: () -> Unit,
    onHide: (() -> Unit)?,
) {
    var showMenu by remember { mutableStateOf(false) }

    Box {
        GroupHeader(
            name = name,
            count = count,
            isExpanded = isExpanded,
            onToggle = onToggle,
            showStar = isFavorite,
            onLongClickLabel = "Group options",
            onLongClick = { showMenu = true },
        )
        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
        ) {
            DropdownMenuItem(
                text = { Text(if (isFavorite) "Unfavorite Group" else "Favorite Group") },
                onClick = {
                    showMenu = false
                    onToggleFavorite()
                },
            )
            if (onHide != null) {
                DropdownMenuItem(
                    text = { Text("Hide Group") },
                    onClick = {
                        showMenu = false
                        onHide()
                    },
                )
            }
        }
    }
}
