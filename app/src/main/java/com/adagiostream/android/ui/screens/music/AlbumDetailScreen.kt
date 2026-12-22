package com.adagiostream.android.ui.screens.music

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.adagiostream.android.service.navidrome.NavidromeCoverArtRequest
import com.adagiostream.android.service.navidrome.Track
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.adagiostream.android.ui.components.A11yLabels

/**
 * Album detail screen — shows tracks for a single album (baw.2.3).
 *
 * Receives the `albumId` from the nav back-stack arguments and delegates
 * to [NavidromeLibraryViewModel.loadTracks].
 *
 * PLAYBACK (baw.3.8): Tapping a track enqueues the WHOLE loaded album and starts
 * from the tapped index (PO decision), giving auto-advance immediately. The tap
 * delegates to [NavidromeLibraryViewModel.playTrack].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlbumDetailScreen(
    viewModel: NavidromeLibraryViewModel = hiltViewModel(),
    downloadsViewModel: DownloadsViewModel = hiltViewModel(),
    onBack: () -> Unit,
    backStackEntry: NavBackStackEntry? = null,
) {
    val api by viewModel.api.collectAsStateWithLifecycle()
    val selectedAlbum by viewModel.selectedAlbum.collectAsStateWithLifecycle()
    val artistName by viewModel.selectedAlbumArtistName.collectAsStateWithLifecycle()
    val tracksState by viewModel.tracksState.collectAsStateWithLifecycle()
    val tracks by viewModel.albumTracks.collectAsStateWithLifecycle()
    val downloadStates by downloadsViewModel.downloadStates.collectAsStateWithLifecycle()

    var addToPlaylistTrackId by remember { mutableStateOf<String?>(null) }
    // Set once a sheet opens: only then can an edit error come, so only then is the playlist ViewModel made.
    var sheetUsed by rememberSaveable { mutableStateOf(false) }

    // The albumId comes from nav args. loadTracks fetches by ID — this screen's
    // ViewModel is nav-scoped and fresh, so the previous screen's album list is
    // NOT available here (beads_adagio-bkd).
    val albumIdArg = backStackEntry?.arguments?.getString("albumId")

    val offlineMode by viewModel.offlineMode.collectAsStateWithLifecycle()

    // No api gate here: the VM decides (network when online, download cache when
    // offline). Gating on `api` — which ignores offline mode — left the state at
    // Idle, rendered as an endless spinner (beads_adagio-qz2).
    LaunchedEffect(api, offlineMode, albumIdArg) {
        if (albumIdArg == null) return@LaunchedEffect
        viewModel.loadTracks(albumIdArg)
    }

    val starError by viewModel.starError.collectAsStateWithLifecycle()
    Column(modifier = Modifier.fillMaxSize()) {
        StarErrorDialog(starError, viewModel::clearStarError)
        TopAppBar(
            title = { Text(selectedAlbum?.title ?: "Album") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                    )
                }
            },
        )

        when (tracksState) {
            NavidromeLibraryViewModel.LoadState.Idle,
            NavidromeLibraryViewModel.LoadState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = "Loading tracks…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            NavidromeLibraryViewModel.LoadState.Empty -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (offlineMode) {
                            "No downloaded tracks from ${selectedAlbum?.title ?: "this album"}."
                        } else {
                            "${selectedAlbum?.title ?: "This album"} has no tracks in your library."
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(32.dp),
                    )
                }
            }

            is NavidromeLibraryViewModel.LoadState.Error -> {
                val message = (tracksState as NavidromeLibraryViewModel.LoadState.Error).message
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.padding(32.dp),
                    ) {
                        Text("Couldn't load tracks", style = MaterialTheme.typography.titleMedium)
                        Text(
                            message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(onClick = { viewModel.retryTracks() }) { Text("Retry") }
                    }
                }
            }

            NavidromeLibraryViewModel.LoadState.Loaded -> {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    // Album header
                    item {
                        AlbumHeader(
                            album = selectedAlbum,
                            artistName = artistName,
                            // Cover art is a network fetch — suppressed offline (mirrors MusicPlaybackCoordinator).
                            api = api.takeIf { !offlineMode },
                            onToggleStar = { viewModel.toggleAlbumStar() },
                        )
                    }

                    // "Download All" — bulk enqueue the whole album (baw.6.2).
                    item {
                        DownloadAllButton(
                            tracks = tracks,
                            downloadStates = downloadStates,
                            onDownloadAll = { downloadsViewModel.downloadAll(tracks) },
                        )
                    }

                    items(tracks, key = { it.id }) { track ->
                        TrackRow(
                            track = track,
                            downloadState = downloadStates[track.id] ?: DownloadUiState.NOT_DOWNLOADED,
                            onClick = { viewModel.playTrack(track) },
                            onToggleStar = { viewModel.toggleStar(track) },
                            onAddToPlaylist = { addToPlaylistTrackId = track.id; sheetUsed = true },
                            onDownloadTap = { state -> downloadsViewModel.onButtonTap(track, state) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(start = 64.dp))
                    }
                }
            }
        }
    }

    // "Add to Playlist" bottom sheet (baw.4.3).
    addToPlaylistTrackId?.let { trackId ->
        AddToPlaylistSheet(
            trackId = trackId,
            onDismiss = { addToPlaylistTrackId = null },
        )
    }

    // A failed playlist add, also when the sheet is already gone (beads_adagio-mod1).
    if (sheetUsed) PlaylistEditErrorDialog()
}

@Composable
private fun AlbumHeader(
    album: com.adagiostream.android.service.navidrome.Album?,
    artistName: String?,
    api: com.adagiostream.android.service.navidrome.NavidromeApi?,
    onToggleStar: () -> Unit,
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (api != null && album?.coverArt != null) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(NavidromeCoverArtRequest(api = api, coverArtId = album.coverArt, size = 600))
                    .build(),
                contentDescription = null,
                modifier = Modifier
                    .size(200.dp)
                    .clip(MaterialTheme.shapes.medium),
            )
        } else {
            Box(
                modifier = Modifier.size(200.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.Album,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(80.dp),
                )
            }
        }

        Text(
            text = album?.title ?: "",
            style = MaterialTheme.typography.titleLarge,
        )
        // Show artist NAME (from getAlbum's "artist" field) — never artistId.
        // iOS bug came from threading artistId to the display layer here.
        if (artistName != null) {
            Text(
                text = artistName,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (album?.year != null) {
            Text(
                text = album.year.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Album star toggle (beads_adagio-4ik; iOS AlbumDetailView header)
        if (album != null) StarButton(starred = album.starred, onToggle = onToggleStar, itemName = album.title)
    }
}

@Composable
private fun DownloadAllButton(
    tracks: List<Track>,
    downloadStates: Map<String, DownloadUiState>,
    onDownloadAll: () -> Unit,
) {
    // Already-downloaded count for the label.
    val completed = tracks.count { downloadStates[it.id] == DownloadUiState.COMPLETED }
    val allDownloaded = tracks.isNotEmpty() && completed == tracks.size
    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Button(
            onClick = onDownloadAll,
            enabled = !allDownloaded,
            modifier = Modifier.fillMaxWidth().semantics {
                if (allDownloaded) {
                    contentDescription = "All tracks downloaded"
                } else {
                    contentDescription = "Download all tracks in this album"
                    stateDescription = A11yLabels.downloadAllProgress(completed, tracks.size)
                }
            },
        ) {
            Icon(
                imageVector = Icons.Filled.Download,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                if (allDownloaded) "All downloaded" else "Download All ($completed/${tracks.size})",
            )
        }
    }
}

@Composable
private fun TrackRow(
    track: Track,
    downloadState: DownloadUiState,
    onClick: () -> Unit,
    onToggleStar: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onDownloadTap: (DownloadUiState) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Track number badge
        Text(
            text = track.trackNumber?.toString() ?: "–",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(28.dp).then(
                if (track.trackNumber != null) {
                    Modifier.semantics { contentDescription = "Track ${track.trackNumber}" }
                } else {
                    Modifier.clearAndSetSemantics { }
                },
            ),
        )

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Play count indicator (baw.5.3)
            if (track.playCount != null && track.playCount > 0) {
                Text(
                    text = "▶ ${track.playCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.semantics { contentDescription = A11yLabels.playedTimes(track.playCount) },
                )
            }
        }

        // Star toggle (baw.5.2)
        StarButton(starred = track.starred ?: false, onToggle = onToggleStar, itemName = track.title)

        // Download button — 5 states (baw.6.2)
        TrackDownloadButton(state = downloadState, onTap = { onDownloadTap(downloadState) }, title = track.title)

        if (track.duration != null) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = formatDuration(track.duration),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // "Add to Playlist" overflow (baw.4.3).
        IconButton(onClick = onAddToPlaylist, modifier = Modifier.size(36.dp)) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "Add ${track.title} to a playlist",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private fun formatDuration(seconds: Int): String {
    val m = seconds / 60
    val s = seconds % 60
    return "%d:%02d".format(m, s)
}
