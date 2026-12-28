package com.adagiostream.android.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Radio
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.adagiostream.android.model.ArtworkDisplayMode
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ESPNGameInfo
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.player.JUMP_TO_LIVE
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.STARTS_AFTER_CALL
import com.adagiostream.android.service.player.StreamTitle
import com.adagiostream.android.service.player.TimeShiftStatus
import com.adagiostream.android.service.player.radioStatusText
import com.adagiostream.android.ui.theme.glassBackground
import com.adagiostream.android.util.rememberListeningTime
import kotlinx.coroutines.delay

@Composable
fun MiniPlayerBar(
    source: PlaybackSource,
    playbackState: PlaybackState,
    pausedMessage: String? = null,
    libraryArtworkUrl: String? = null,
    libraryDurationMs: Long? = null,
    positionMs: () -> Long = { 0L },
    listeningTimeMs: Long = 0L,
    listeningSegmentStartMs: Long = 0L,
    trackMetadata: TrackMetadata? = null,
    espnGame: ESPNGameInfo? = null,
    streamTitle: StreamTitle? = null,
    artworkDisplayMode: ArtworkDisplayMode = ArtworkDisplayMode.COVER_ART,
    timeShift: TimeShiftStatus? = null,
    isCasting: Boolean = false,
    castDeviceName: String? = null,
    isSleepTimerOn: Boolean = false,
    onPlayPause: () -> Unit,
    onStop: () -> Unit,
    onSeekToLive: () -> Unit = {},
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .glassBackground(),
    ) {
            if (playbackState is PlaybackState.Buffering) {
                // Radio says so in its status line.
                BufferingBar(if (source is PlaybackSource.Radio) Modifier.clearAndSetSemantics {} else Modifier)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = "open Now Playing", onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val lines = onDemandMiniPlayerLines(source, playbackState, pausedMessage)
                if (lines != null) {
                    OnDemandInfo(
                        lines = lines,
                        artworkUrl = (source as? PlaybackSource.Audiobook)?.coverUrl ?: libraryArtworkUrl,
                        isAudiobook = source is PlaybackSource.Audiobook,
                    )
                } else {
                    val channel = (source as PlaybackSource.Radio).channel
                    val imageUrl = if (artworkDisplayMode == ArtworkDisplayMode.COVER_ART) {
                        trackMetadata?.albumArtURL ?: channel.logoURL
                    } else {
                        channel.logoURL
                    }
                    if (imageUrl != null) {
                        RetryableAsyncImage(
                            model = imageUrl,
                            contentDescription = null, // the name is beside it
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(6.dp)),
                            contentScale = if (trackMetadata?.albumArtURL != null) ContentScale.Crop else ContentScale.Fit,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Radio,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = channel.name,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val listeningTime = rememberListeningTime(accumulatedMs = listeningTimeMs, segmentStartMs = listeningSegmentStartMs)
                        // Like an error, the time-shift status replaces the track line. While casting
                        // "Casting to ..." keeps its own Paused text.
                        val radioStatus = if (isCasting) null else radioStatusText(playbackState, timeShift, pausedMessage)
                        if (playbackState is PlaybackState.Error) {
                            // beads_adagio-ir7.3 (iOS evf): the error replaces the subtitle.
                            Text(
                                text = playbackState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (radioStatus != null) {
                            Text(
                                text = radioStatus,
                                modifier = Modifier.timeShiftSemantics(timeShift),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (trackMetadata != null) {
                            Text(
                                text = "${trackMetadata.artist} \u2013 ${trackMetadata.title}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (espnGame != null) {
                            Text(
                                text = espnGame.displayText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (espnGame.state == ESPNGameInfo.GameState.LIVE) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else if (streamTitle != null) {
                            // As iOS: "Artist – Title", or the title alone.
                            Text(
                                text = streamTitle.artist?.let { "$it \u2013 ${streamTitle.title}" } ?: streamTitle.title,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            val castPrefix = if (isCasting && castDeviceName != null) "Casting to $castDeviceName" else null
                            val status = when {
                                castPrefix != null && playbackState is PlaybackState.Playing -> castPrefix
                                castPrefix != null -> "$castPrefix \u00B7 ${when (playbackState) {
                                    is PlaybackState.Buffering -> "Buffering..."
                                    is PlaybackState.Paused -> "Paused"
                                    else -> ""
                                }}"
                                playbackState is PlaybackState.Buffering -> "Buffering..."
                                playbackState is PlaybackState.Playing -> "Playing"
                                else -> ""
                            }
                            Text(
                                text = if (status == "Playing" && listeningTime != null) "$status \u00B7 $listeningTime" else status,
                                // Without the time, which TalkBack would speak every second.
                                modifier = Modifier.semantics { contentDescription = status.replace(" \u00B7 ", ", ") },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (isSleepTimerOn) {
                    Icon(
                        imageVector = Icons.Default.Bedtime,
                        contentDescription = "Sleep timer on",
                        modifier = Modifier.padding(start = 8.dp).size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (source is PlaybackSource.Radio) CastButton(modifier = Modifier.size(48.dp))

                if (showLiveButton(source, timeShift != null)) {
                    LiveButton(onClick = onSeekToLive, style = MaterialTheme.typography.labelSmall)
                }

                IconButton(onClick = onPlayPause) {
                    PlayPauseIcon(playbackState)
                }

                IconButton(onClick = onStop) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop",
                    )
                }
            }
            // iOS d6q.6: 2dp determinate progress hairline, library tracks only.
            if (source is PlaybackSource.Library) {
                LibraryProgressHairline(durationMs = libraryDurationMs, positionMs = positionMs)
            }
        }
    }

/** Artwork + title/subtitle for library tracks and audiobooks (beads_adagio-ir7.15.1). */
@Composable
private fun RowScope.OnDemandInfo(lines: MiniPlayerLines, artworkUrl: String?, isAudiobook: Boolean) {
    if (artworkUrl != null) {
        RetryableAsyncImage(
            model = artworkUrl,
            contentDescription = null, // the title is beside it
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(6.dp)),
            contentScale = ContentScale.Crop,
        )
    } else {
        Icon(
            imageVector = if (isAudiobook) Icons.AutoMirrored.Filled.MenuBook else Icons.Default.MusicNote,
            contentDescription = null,
            modifier = Modifier.size(40.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Spacer(modifier = Modifier.width(12.dp))

    Column(modifier = Modifier.weight(1f)) {
        Text(
            text = lines.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (lines.subtitle != null) {
            Text(
                text = lines.subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (lines.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Polls [positionMs] every 500ms while STARTED (it is a JNI call on Main, so
 * not while backgrounded) and draws the elapsed fraction. The 2dp is always
 * reserved so the bar height doesn't jump when the duration is unknown.
 */
@Composable
private fun LibraryProgressHairline(durationMs: Long?, positionMs: () -> Long) {
    var fraction by remember { mutableStateOf<Float?>(null) }
    val currentPositionMs by rememberUpdatedState(positionMs)
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(durationMs, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                fraction = progressFraction(currentPositionMs(), durationMs)
                delay(500L)
            }
        }
    }
    Box(modifier = Modifier.fillMaxWidth().height(2.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth(fraction ?: 0f)
                .height(2.dp)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
        )
    }
}

/** The LIVE pill (time-shift spec §7/§9). Material gives it the 48 dp touch target. */
@Composable
internal fun LiveButton(onClick: () -> Unit, style: TextStyle) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics {
            contentDescription = JUMP_TO_LIVE
            onClick(label = "Skips ahead to the live broadcast", action = null)
        },
    ) {
        Text("LIVE", style = style, color = MaterialTheme.colorScheme.error, modifier = Modifier.clearAndSetSemantics {})
    }
}

/**
 * Reads the status line as words, in 5 s steps while it counts up ([TimeShiftStatus.spokenCoarse]). Set as the
 * node's text, not its description: TalkBack re-reads a focused node when its description changes but not its
 * text, so each step updates silently, as on iOS (spec §9: don't announce buffer growth; beads_adagio-9ml9).
 * Resuming is announced once (MainScreen).
 */
internal fun Modifier.timeShiftSemantics(status: TimeShiftStatus?): Modifier =
    if (status == null) this else semantics { text = AnnotatedString(status.spokenCoarse) }

/** LIVE (seek-to-live-edge) only makes sense for radio; on-demand has no live edge. */
internal fun showLiveButton(source: PlaybackSource, isTimeShifted: Boolean): Boolean =
    isTimeShifted && source is PlaybackSource.Radio

/**
 * Whether the now-playing sheet is on screen (beads_adagio-b2m). Every source
 * has one since ir7.15.2 (audiobook full player), so it's shown while a
 * mini-player source exists. When this is false while [requested], MainScreen
 * clears the flag so the sheet can't pop back up unprompted on the next play.
 */
internal fun nowPlayingSheetShown(requested: Boolean, source: PlaybackSource?): Boolean =
    requested && source != null

/**
 * What the mini player shows, or null to hide it (beads_adagio-ir7.15.1, iOS
 * `hasActivePlayback`). A set [channel] wins over [source]: a debounced
 * play(channel) sets the channel before doPlay() swaps the source.
 */
internal fun miniPlayerSource(channel: Channel?, source: PlaybackSource?, state: PlaybackState): PlaybackSource? {
    if (state is PlaybackState.Idle) return null
    return channel?.let { PlaybackSource.Radio(it) } ?: source
}

internal data class MiniPlayerLines(val title: String, val subtitle: String?, val isError: Boolean)

/**
 * Title/subtitle for on-demand sources; null for radio, which keeps its own
 * branch. An error replaces the subtitle, as it does for radio (iOS j41/evf); so does [pausedMessage] (parity-gyw).
 */
internal fun onDemandMiniPlayerLines(source: PlaybackSource, state: PlaybackState, pausedMessage: String? = null): MiniPlayerLines? {
    val (title, subtitle) = when (source) {
        is PlaybackSource.Radio -> return null
        is PlaybackSource.Library -> source.currentTrack.title to source.currentTrack.artist
        // iOS yu8.4: chapter primary, book secondary.
        is PlaybackSource.Audiobook -> (source.chapterTitle ?: source.bookTitle) to source.bookTitle
    }
    val error = (state as? PlaybackState.Error)?.message ?: pausedMessage
    return if (error != null) MiniPlayerLines(title, error, isError = error != STARTS_AFTER_CALL) // a held choice is no failure (461t)
    else MiniPlayerLines(title, subtitle, isError = false)
}

/** Library progress hairline fill, or null when the duration is unknown. */
internal fun progressFraction(positionMs: Long, durationMs: Long?): Float? {
    if (durationMs == null || durationMs <= 0) return null
    return (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
}
