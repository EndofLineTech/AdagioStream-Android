package com.adagiostream.android.ui.screens.nowplaying

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adagiostream.android.model.ArtworkDisplayMode
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.RepeatMode
import com.adagiostream.android.service.player.radioStatusText
import com.adagiostream.android.service.player.spokenDuration
import com.adagiostream.android.ui.components.A11yLabels
import com.adagiostream.android.ui.components.BaseballDiamond
import com.adagiostream.android.ui.components.BufferingBar
import com.adagiostream.android.ui.components.CastButton
import com.adagiostream.android.ui.components.LiveButton
import com.adagiostream.android.ui.components.PlayPauseIcon
import com.adagiostream.android.ui.components.RetryableAsyncImage
import com.adagiostream.android.ui.components.showLiveButton
import com.adagiostream.android.ui.components.spokenRunningTime
import com.adagiostream.android.ui.components.timeShiftSemantics
import com.adagiostream.android.util.BitrateFormatter
import com.adagiostream.android.util.rememberListeningTime
import kotlinx.coroutines.delay
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NowPlayingSheet(
    onDismiss: () -> Unit,
    artworkDisplayMode: ArtworkDisplayMode = ArtworkDisplayMode.COVER_ART,
    viewModel: NowPlayingViewModel = hiltViewModel(),
) {
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val currentChannel by viewModel.currentChannel.collectAsStateWithLifecycle()
    val listeningTimeMs by viewModel.listeningTimeMs.collectAsStateWithLifecycle()
    val listeningSegmentStartMs by viewModel.listeningSegmentStartMs.collectAsStateWithLifecycle()
    val isFavorite by viewModel.isFavorite.collectAsStateWithLifecycle()
    val trackMetadata by viewModel.currentTrackMetadata.collectAsStateWithLifecycle()
    val timeShift by viewModel.timeShift.collectAsStateWithLifecycle()
    val isTrackLoved by viewModel.isTrackLoved.collectAsStateWithLifecycle()
    val espnGame by viewModel.currentESPNGame.collectAsStateWithLifecycle()
    val streamTitle by viewModel.streamTitle.collectAsStateWithLifecycle()
    val epgEntries by viewModel.currentEPGEntries.collectAsStateWithLifecycle()
    val isCasting by viewModel.isCasting.collectAsStateWithLifecycle()
    val castDeviceName by viewModel.castDeviceName.collectAsStateWithLifecycle()
    val isLibrarySource by viewModel.isLibrarySource.collectAsStateWithLifecycle()
    val playbackSource by viewModel.playbackSource.collectAsStateWithLifecycle()
    val pausedMessage by viewModel.pausedMessage.collectAsStateWithLifecycle()

    // Library (on-demand) playback is a fundamentally different surface from
    // live radio — no channel, no EPG/ESPN, a real seekable position, and a
    // reorderable queue (baw.9.3 / baw.9.5). Branch out to a dedicated
    // composable rather than threading `channel == null` checks through the
    // entire radio-oriented body below, which stays untouched.
    if (isLibrarySource) {
        LibraryNowPlayingSheet(onDismiss = onDismiss, viewModel = viewModel)
        return
    }
    // beads_adagio-ir7.15.2: audiobook full player (iOS NowPlayingView audiobook mode).
    (playbackSource as? PlaybackSource.Audiobook)?.let { book ->
        AudiobookNowPlayingSheet(book = book, onDismiss = onDismiss, viewModel = viewModel)
        return
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val channel = currentChannel ?: return

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()) // large text on a small screen
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val mainImageUrl = if (artworkDisplayMode == ArtworkDisplayMode.COVER_ART) {
                trackMetadata?.albumArtURL ?: channel.logoURL
            } else {
                channel.logoURL
            }
            val mainImageScale = if (artworkDisplayMode == ArtworkDisplayMode.COVER_ART && trackMetadata?.albumArtURL != null) {
                ContentScale.Crop
            } else {
                ContentScale.Fit
            }
            if (mainImageUrl != null) {
                RetryableAsyncImage(
                    model = mainImageUrl,
                    contentDescription = null, // the name is below it
                    modifier = Modifier
                        .size(160.dp)
                        .clip(RoundedCornerShape(16.dp)),
                    contentScale = mainImageScale,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Radio,
                    contentDescription = null,
                    modifier = Modifier.size(160.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = channel.name,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )

            Text(
                text = channel.group,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (isCasting && castDeviceName != null) {
                Text(
                    text = "Casting to $castDeviceName",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            val listeningTime = rememberListeningTime(accumulatedMs = listeningTimeMs, segmentStartMs = listeningSegmentStartMs)
            val status = radioStatusText(playbackState, timeShift, pausedMessage) ?: when (playbackState) {
                is PlaybackState.Buffering -> "Buffering..."
                is PlaybackState.Playing -> "Playing"
                is PlaybackState.Error -> (playbackState as PlaybackState.Error).message
                else -> ""
            }
            Text(
                text = if (playbackState is PlaybackState.Playing && timeShift == null && listeningTime != null) "$status \u00B7 $listeningTime" else status,
                // Without the time, which TalkBack would speak every second.
                modifier = if (timeShift != null) Modifier.timeShiftSemantics(timeShift) else Modifier.semantics { contentDescription = status },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            BitrateDisplay(viewModel)

            if (trackMetadata == null && espnGame != null) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = espnGame!!.nowPlayingTitle,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (espnGame!!.isMLBLive) {
                        BaseballDiamond(
                            onFirst = espnGame!!.onFirst == true,
                            onSecond = espnGame!!.onSecond == true,
                            onThird = espnGame!!.onThird == true,
                            size = 28.dp,
                        )
                        Spacer(modifier = Modifier.size(8.dp))
                    }
                    Text(
                        text = espnGame!!.nowPlayingSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else if (trackMetadata == null && streamTitle != null) {
                // As iOS: the stream's own title outranks the guide.
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = streamTitle!!.title,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                )
                streamTitle!!.artist?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else if (trackMetadata == null && espnGame == null) {
                val currentEPG = epgEntries.firstOrNull { it.isCurrentlyAiring }
                if (currentEPG != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = currentEPG.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (trackMetadata != null) {
                Spacer(modifier = Modifier.height(12.dp))
                // Only show separate album art when in CHANNEL_LOGO mode
                // (in COVER_ART mode, the main image already shows album art)
                if (artworkDisplayMode == ArtworkDisplayMode.CHANNEL_LOGO && trackMetadata!!.albumArtURL != null) {
                    RetryableAsyncImage(
                        model = trackMetadata!!.albumArtURL,
                        contentDescription = null, // the song is below it
                        modifier = Modifier
                            .size(80.dp)
                            .clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = trackMetadata!!.title,
                            style = MaterialTheme.typography.titleMedium,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = trackMetadata!!.artist,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                    IconButton(
                        onClick = { viewModel.toggleLovedTrack() },
                        modifier = Modifier.align(Alignment.CenterEnd)
                            .semantics { stateDescription = if (isTrackLoved) "Loved" else "Not loved" },
                    ) {
                        Icon(
                            imageVector = if (isTrackLoved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (isTrackLoved) "Remove from Loved" else "Love",
                            tint = if (isTrackLoved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (playbackState is PlaybackState.Buffering) {
                Spacer(modifier = Modifier.height(8.dp))
                BufferingBar(Modifier.clearAndSetSemantics {}) // the status line says so
            }

            if (playbackState is PlaybackState.Error) {
                Spacer(modifier = Modifier.height(8.dp))
                TextButton(onClick = { viewModel.togglePlayPause() }) {
                    Text("Retry")
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                // Six targets take 304 dp: on a 320 dp screen that is more than the sheet's margins leave.
                modifier = Modifier.requiredWidthIn(min = 304.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { viewModel.playPrevious() }) {
                    Icon(
                        Icons.Default.SkipPrevious,
                        contentDescription = "Previous channel",
                        modifier = Modifier.size(36.dp),
                    )
                }

                FilledIconButton(
                    onClick = { viewModel.togglePlayPause() },
                    modifier = Modifier.size(64.dp),
                ) {
                    PlayPauseIcon(playbackState, Modifier.size(36.dp))
                }

                IconButton(onClick = { viewModel.playNext() }) {
                    Icon(
                        Icons.Default.SkipNext,
                        contentDescription = "Next channel",
                        modifier = Modifier.size(36.dp),
                    )
                }

                IconButton(
                    onClick = { viewModel.toggleFavorite() },
                    modifier = Modifier.semantics { stateDescription = A11yLabels.favoritedState(isFavorite) },
                ) {
                    Icon(
                        imageVector = if (isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                        contentDescription = A11yLabels.favoriteChannel(channel.name, isFavorite),
                        modifier = Modifier.size(36.dp),
                        tint = if (isFavorite) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                CastButton(modifier = Modifier.size(48.dp))

                IconButton(onClick = { viewModel.stop() }) {
                    Icon(
                        Icons.Default.Stop,
                        contentDescription = "Stop",
                        modifier = Modifier.size(36.dp),
                    )
                }
            }

            if (playbackSource?.let { showLiveButton(it, timeShift != null) } == true) {
                Spacer(modifier = Modifier.height(12.dp))
                LiveButton(onClick = { viewModel.seekToLive() }, style = MaterialTheme.typography.labelLarge)
            }

            Spacer(modifier = Modifier.height(16.dp))
            SleepTimerMenu(viewModel)

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

}

/**
 * Now Playing surface for on-demand library (Navidrome) tracks (baw.9.3 / baw.9.5).
 *
 * Deliberately separate from the radio-oriented [NowPlayingSheet] body: there is
 * no channel/EPG/ESPN concept here, playback is source-agnostic play/pause/stop,
 * and next/previous drive the library queue via [NowPlayingViewModel.libraryNext] /
 * [NowPlayingViewModel.libraryPrevious] rather than the radio-only channel methods.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryNowPlayingSheet(
    onDismiss: () -> Unit,
    viewModel: NowPlayingViewModel,
) {
    val playbackState by viewModel.playbackState.collectAsStateWithLifecycle()
    val track by viewModel.currentLibraryTrack.collectAsStateWithLifecycle()
    val artworkUrl by viewModel.libraryArtworkUrl.collectAsStateWithLifecycle()
    val albumTitle by viewModel.libraryAlbumTitle.collectAsStateWithLifecycle()
    val durationMs by viewModel.libraryDurationMs.collectAsStateWithLifecycle()
    val listeningTimeMs by viewModel.listeningTimeMs.collectAsStateWithLifecycle()
    val listeningSegmentStartMs by viewModel.listeningSegmentStartMs.collectAsStateWithLifecycle()
    val isShuffleEnabled by viewModel.isShuffleEnabled.collectAsStateWithLifecycle()
    val repeatMode by viewModel.repeatMode.collectAsStateWithLifecycle()
    val pausedMessage by viewModel.pausedMessage.collectAsStateWithLifecycle()
    var showUpNext by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentTrack = track ?: return

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()) // large text on a small screen
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (artworkUrl != null) {
                RetryableAsyncImage(
                    model = artworkUrl,
                    contentDescription = null, // the title is below it
                    modifier = Modifier
                        .size(160.dp)
                        .clip(RoundedCornerShape(16.dp)),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                    contentDescription = null,
                    modifier = Modifier.size(160.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            Text(
                text = currentTrack.title,
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )

            if (currentTrack.artist != null) {
                Text(
                    text = currentTrack.artist,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (albumTitle != null) {
                Text(
                    text = albumTitle!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (playbackState is PlaybackState.Buffering) {
                Spacer(modifier = Modifier.height(8.dp))
                BufferingBar()
            }

            // beads_adagio-ir7.3: show the error; the play button below re-opens (retry). Or why it is paused (461t).
            ((playbackState as? PlaybackState.Error)?.message ?: pausedMessage)?.let {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (playbackState is PlaybackState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }

            // Positional seek bar — library-only (baw.9.5). Radio keeps its
            // existing "LIVE" seek-to-live button and gets no scrubber; a real,
            // seekable duration only exists for on-demand tracks (PlaybackContract).
            if (durationMs != null && durationMs!! > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                PositionSeekBar(
                    positionMs = viewModel::currentPositionMs,
                    durationMs = durationMs!!,
                    onSeek = viewModel::seekTo,
                    isPlaying = playbackState is PlaybackState.Playing,
                )
            }

            // Session listening timer (beads_adagio-5p5; iOS NowPlayingView) — same
            // source and format as the radio/audiobook sheets and mini player.
            rememberListeningTime(accumulatedMs = listeningTimeMs, segmentStartMs = listeningSegmentStartMs)?.let {
                Spacer(modifier = Modifier.height(8.dp))
                val text = if (playbackState is PlaybackState.Paused) "Paused \u00B7 $it" else it
                Text(
                    text = text,
                    modifier = Modifier.spokenRunningTime(text),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { viewModel.libraryPrevious() }) {
                    Icon(
                        Icons.Default.SkipPrevious,
                        contentDescription = "Previous track",
                        modifier = Modifier.size(36.dp),
                    )
                }

                FilledIconButton(
                    onClick = { viewModel.togglePlayPause() },
                    modifier = Modifier.size(64.dp),
                ) {
                    PlayPauseIcon(playbackState, Modifier.size(36.dp))
                }

                IconButton(onClick = { viewModel.libraryNext() }) {
                    Icon(
                        Icons.Default.SkipNext,
                        contentDescription = "Next track",
                        modifier = Modifier.size(36.dp),
                    )
                }

                // Up Next — reorderable queue (baw.9.3). Library-only; radio has no queue.
                IconButton(onClick = { showUpNext = true }) {
                    Icon(
                        Icons.AutoMirrored.Filled.QueueMusic,
                        contentDescription = "Up Next",
                        modifier = Modifier.size(36.dp),
                    )
                }

                IconButton(onClick = { viewModel.stop() }) {
                    Icon(
                        Icons.Default.Stop,
                        contentDescription = "Stop",
                        modifier = Modifier.size(36.dp),
                    )
                }
            }

            // Shuffle + Repeat row (beads_adagio-now; iOS NowPlayingView libraryTransportControls).
            // Library-only: radio and audiobooks/podcasts render other sheets, as on iOS.
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val activeTint = MaterialTheme.colorScheme.primary
                val inactiveTint = MaterialTheme.colorScheme.onSurfaceVariant
                IconButton(
                    onClick = { viewModel.toggleShuffle() },
                    modifier = Modifier.semantics {
                        selected = isShuffleEnabled
                        stateDescription = if (isShuffleEnabled) "on" else "off"
                    },
                ) {
                    Icon(
                        Icons.Default.Shuffle,
                        contentDescription = "Shuffle",
                        tint = if (isShuffleEnabled) activeTint else inactiveTint,
                    )
                }
                IconButton(
                    onClick = { viewModel.cycleRepeatMode() },
                    modifier = Modifier.semantics { stateDescription = repeatMode.name.lowercase() },
                ) {
                    Icon(
                        if (repeatMode == RepeatMode.One) Icons.Default.RepeatOne else Icons.Default.Repeat,
                        contentDescription = "Repeat",
                        tint = if (repeatMode != RepeatMode.Off) activeTint else inactiveTint,
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            SleepTimerMenu(viewModel)

            Spacer(modifier = Modifier.height(32.dp))
        }
    }

    if (showUpNext) {
        UpNextSheet(onDismiss = { showUpNext = false })
    }
}

/**
 * Positional seek bar for library tracks (baw.9.5) and audiobooks (ir7.15.2,
 * where [positionMs]/[onSeek] are chapter-relative).
 *
 * Polls [positionMs] every 500ms — the same
 * ticker-in-a-`LaunchedEffect` pattern already used for the listening-time
 * clock ([com.adagiostream.android.util.rememberListeningTime]) — rather than
 * threading position through a StateFlow the wrapper would have to poll itself.
 * While the user is dragging, the live poll is suppressed and the slider
 * tracks the drag position; the seek only actually fires on release
 * ([androidx.compose.material3.Slider]'s `onValueChangeFinished`), matching
 * standard scrubber UX and avoiding a flood of seeks mid-drag.
 *
 * SNAP-BACK GUARD (baw.16): libVLC applies a seek asynchronously, so the poll
 * right after release can still read the pre-seek position and the slider
 * visibly jumps backward before catching up. After release, the displayed
 * position is pinned to the seek target until a poll lands within
 * [SEEK_SETTLE_TOLERANCE_MS] of it, or [SEEK_SETTLE_TIMEOUT_MS] elapses
 * (covers a seek that never lands exactly, e.g. keyframe rounding).
 */
@Composable
internal fun PositionSeekBar(
    positionMs: () -> Long,
    durationMs: Long,
    onSeek: (Long) -> Unit,
    isPlaying: Boolean,
    label: String = "Seek",
) {
    // The audiobook scope (current chapter) changes under a running poll loop.
    val currentPositionMs by rememberUpdatedState(positionMs)
    var isDragging by remember { mutableStateOf(false) }
    var dragPositionMs by remember { mutableLongStateOf(0L) }
    var livePositionMs by remember { mutableLongStateOf(positionMs()) }
    var pendingSeekMs by remember { mutableStateOf<Long?>(null) }
    var pendingSeekDeadline by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        while (true) {
            if (!isDragging) {
                val polled = currentPositionMs()
                val target = pendingSeekMs
                livePositionMs = when {
                    target == null -> polled
                    abs(polled - target) <= SEEK_SETTLE_TOLERANCE_MS -> {
                        pendingSeekMs = null
                        polled
                    }
                    System.currentTimeMillis() >= pendingSeekDeadline -> {
                        pendingSeekMs = null
                        polled
                    }
                    else -> target
                }
            }
            delay(500L)
        }
    }

    val displayedPositionMs = if (isDragging) dragPositionMs else livePositionMs
    val sliderValue = (displayedPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

    fun seek(toMs: Long) {
        onSeek(toMs)
        livePositionMs = toMs
        pendingSeekMs = toMs
        pendingSeekDeadline = System.currentTimeMillis() + SEEK_SETTLE_TIMEOUT_MS
        isDragging = false
    }

    // TalkBack speaks every change of a focused slider's value. So what it gets follows the player only in
    // large steps, and pauses and the listener's own seeks at once.
    var spokenMs by remember { mutableLongStateOf(displayedPositionMs) }
    if (pendingSeekMs != null || spokenPositionIsStale(spokenMs, displayedPositionMs, isPlaying || isDragging)) spokenMs = displayedPositionMs

    Column(modifier = Modifier.fillMaxWidth()) {
        Slider(
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = "${spokenDuration(spokenMs)} of ${spokenDuration(durationMs)}"
                // In seconds, for steps of ten as on iOS.
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = (spokenMs / 1000f).coerceIn(0f, durationMs / 1000f),
                    range = 0f..durationMs / 1000f,
                    steps = seekSteps(durationMs),
                )
                setProgress { seconds ->
                    seek(spokenSeekTarget((seconds * 1000).toLong(), spokenMs, displayedPositionMs, durationMs))
                    true
                }
            },
            value = sliderValue,
            onValueChange = { fraction ->
                isDragging = true
                dragPositionMs = (fraction * durationMs).toLong()
            },
            onValueChangeFinished = { seek(dragPositionMs) },
        )
        Row(
            modifier = Modifier.fillMaxWidth().clearAndSetSemantics {}, // the slider says both
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatTrackTime(displayedPositionMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatTrackTime(durationMs),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** How close a poll must land to the seek target to count as "settled" (baw.16). */
private const val SEEK_SETTLE_TOLERANCE_MS = 750L

/** Longest we'll pin the display to the seek target before trusting the poll anyway (baw.16). */
private const val SEEK_SETTLE_TIMEOUT_MS = 1_000L

/** One swipe or volume key on the seek bar with TalkBack (iOS: 10 s). */
private const val SEEK_STEP_MS = 10_000L

/** How far playback goes before the seek bar tells TalkBack. */
private const val SPOKEN_STEP_MS = 10_000L

/** Stops between the ends of the seek bar, for steps of [SEEK_STEP_MS]. */
private fun seekSteps(durationMs: Long) = (durationMs / SEEK_STEP_MS - 1).toInt().coerceAtLeast(0)

/** Whether TalkBack must be told a new position. [isMoving]: playing or being dragged. */
internal fun spokenPositionIsStale(spokenMs: Long, positionMs: Long, isMoving: Boolean): Boolean = when {
    !isMoving -> positionMs != spokenMs
    spokenMs < 1_000 -> positionMs >= 1_000 // at 0 Compose offers no way back
    else -> abs(positionMs - spokenMs) >= SPOKEN_STEP_MS
}

/**
 * Where to go when asked for [requestedMs]. TalkBack's swipes add one step to what it was told, [spokenMs],
 * but the player has gone on since, so a value one step away moves from [positionMs]. Any other is the place itself.
 */
internal fun spokenSeekTarget(requestedMs: Long, spokenMs: Long, positionMs: Long, durationMs: Long): Long {
    val stops = seekSteps(durationMs)
    val stepMs = durationMs / if (stops > 0) stops + 1 else 20 // as Compose does it
    val movedMs = requestedMs - spokenMs
    val isStep = abs(abs(movedMs) - stepMs) <= 100 // rounding
    return (if (isStep) positionMs + movedMs else requestedMs).coerceIn(0, durationMs)
}

private fun formatTrackTime(ms: Long): String = formatPlaybackTime(ms / 1000L)

/** Isolated Composable so bitrate changes only recompose this text, not the entire sheet. */
@Composable
private fun BitrateDisplay(viewModel: NowPlayingViewModel) {
    val bitrateKbps by viewModel.bitrateKbps.collectAsStateWithLifecycle()
    val bitrateText = BitrateFormatter.format(bitrateKbps)
    if (bitrateText.isNotEmpty()) {
        Text(
            text = bitrateText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
