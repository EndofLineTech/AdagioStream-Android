package com.adagiostream.android.ui.screens.nowplaying

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.model.ESPNGameInfo
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.player.CastManager
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.RepeatMode
import com.adagiostream.android.service.player.SleepTimer
import com.adagiostream.android.service.player.StreamTitle
import com.adagiostream.android.service.player.TimeShiftEvent
import com.adagiostream.android.service.player.TimeShiftStatus
import com.adagiostream.android.service.player.VLCPlayerWrapper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NowPlayingViewModel @Inject constructor(
    private val vlcPlayer: VLCPlayerWrapper,
    private val accountManager: AccountManager,
    private val castManager: CastManager,
    private val musicPlaybackCoordinator: MusicPlaybackCoordinator,
    private val audiobookCoordinator: AudiobookPlaybackCoordinator,
) : ViewModel() {

    // ---- Audiobook full player (beads_adagio-ir7.15.2) ----
    // Position/chapter are plain reads polled by the sheet, like currentPositionMs.

    val audiobookSpeed: StateFlow<Float> = audiobookCoordinator.speedFlow
    fun setAudiobookSpeed(rate: Float) = audiobookCoordinator.setSpeed(rate)
    fun audiobookPositionSeconds(): Double = audiobookCoordinator.globalPositionSeconds()
    fun audiobookCurrentChapter(): AbsChapter? = audiobookCoordinator.currentChapter()
    fun audiobookChapters(): List<AbsChapter> = audiobookCoordinator.chapters
    fun audiobookSeekTo(globalSeconds: Double) = audiobookCoordinator.seekTo(globalSeconds)
    fun audiobookNextChapter() = audiobookCoordinator.nextChapter()
    fun audiobookPreviousChapter() = audiobookCoordinator.previousChapter()

    /** Why a chosen book or episode didn't open, shown wherever the listener is (beads_adagio-hd3). */
    val audiobookOpenFailures: Flow<String> = audiobookCoordinator.openFailures

    // Sleep timer (beads_adagio-g9y): one for every source, owned by the player.
    val sleepTimer: StateFlow<SleepTimer> = vlcPlayer.sleepTimer
    val sleepTimerEvents: SharedFlow<String> = vlcPlayer.sleepTimerEvents
    val isSleepTimerOn: StateFlow<Boolean> = sleepTimer
        .map { it != SleepTimer.Off }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    fun setSleepTimer(option: SleepTimer) = vlcPlayer.setSleepTimer(option)
    internal fun endOfItemOption(): EndOfItemOption? =
        endOfItemOption(vlcPlayer.playbackSource.value, audiobookChapters().isNotEmpty(), audiobookCoordinator.chapterEndAhead())

    /** What the player is currently rendering — radio [Channel] or on-demand [PlaybackSource.Library]. */
    val playbackSource: StateFlow<PlaybackSource?> = vlcPlayer.playbackSource

    /**
     * True while a library (on-demand) track is playing (baw.9.3 / baw.9.5).
     * Drives whether "Up Next" and the positional seek bar are shown — both are
     * library-only surfaces; radio keeps its existing live-only controls.
     */
    val isLibrarySource: StateFlow<Boolean> = playbackSource
        .map { it is PlaybackSource.Library }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** The current library queue, or empty when radio is playing / nothing queued (baw.9.3). */
    val libraryQueue: StateFlow<List<Track>> = playbackSource
        .map { (it as? PlaybackSource.Library)?.queue ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Index of the active track within [libraryQueue], or -1 when not applicable (baw.9.3). */
    val libraryQueueIndex: StateFlow<Int> = playbackSource
        .map { (it as? PlaybackSource.Library)?.index ?: -1 }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), -1)

    /** Jumps directly to [index] in the library queue (Up Next tap-to-jump; baw.9.3). */
    fun playQueueIndex(index: Int) = musicPlaybackCoordinator.playIndex(index)

    /** Reorders the library queue — see [MusicPlaybackCoordinator.moveQueueItem] (baw.9.3). */
    fun moveQueueItem(from: Int, to: Int) = musicPlaybackCoordinator.moveQueueItem(from, to)

    /**
     * Whether shuffle is on (baw.16). The Up Next sheet shows the CANONICAL
     * queue, so drag-to-reorder is hidden while shuffling — canonical positions
     * don't map onto the shuffle play order (see [MusicPlaybackCoordinator.moveQueueItem]).
     * Tap-to-jump stays canonical in both modes.
     */
    val isShuffleEnabled: StateFlow<Boolean> = musicPlaybackCoordinator.shuffleEnabledFlow

    /** Library repeat mode — same coordinator state the notification / Android Auto buttons use (beads_adagio-now). */
    val repeatMode: StateFlow<RepeatMode> = musicPlaybackCoordinator.repeatModeFlow

    /** Same semantics as the session's TOGGLE_SHUFFLE / CYCLE_REPEAT commands, so every surface stays in sync (beads_adagio-now). */
    fun toggleShuffle() = musicPlaybackCoordinator.setShuffle(!musicPlaybackCoordinator.shuffleEnabled)
    fun cycleRepeatMode() = musicPlaybackCoordinator.setRepeatMode(musicPlaybackCoordinator.repeatMode.next)

    /** The active library track, or null when not playing library content (baw.9.3). */
    val currentLibraryTrack: StateFlow<Track?> = playbackSource
        .map { (it as? PlaybackSource.Library)?.currentTrack }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Authenticated cover-art URL for the current library track (baw.9.3). */
    val libraryArtworkUrl: StateFlow<String?> = musicPlaybackCoordinator.nowPlayingArtworkUrl

    /** Album title for the current library session, if known (baw.9.3). */
    val libraryAlbumTitle: StateFlow<String?> = musicPlaybackCoordinator.nowPlayingAlbumTitle

    /**
     * Skips to the next / previous library track (baw.9.3).
     *
     * Distinct from [playNext] / [playPrevious], which drive RADIO channel
     * navigation via [VLCPlayerWrapper] — library navigation is owned by
     * [MusicPlaybackCoordinator] instead, so these route there directly rather
     * than risk the radio-only methods silently no-oping.
     */
    fun libraryNext() = musicPlaybackCoordinator.next()
    fun libraryPrevious() = musicPlaybackCoordinator.previous()

    /**
     * Duration of the current library track in milliseconds, or null when not
     * playing library content / duration is unknown (baw.9.5). Radio is never
     * seekable and has no duration — see [PlaybackContract].
     */
    val libraryDurationMs: StateFlow<Long?> = playbackSource
        .map { source ->
            (source as? PlaybackSource.Library)?.currentTrack?.duration
                ?.takeIf { it > 0 }
                ?.let { it * 1000L }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Current playback position in milliseconds — a plain (non-Flow) read of
     * the live libVLC position, polled by the UI (baw.9.5). Only meaningful
     * while [isLibrarySource] is true; radio has no seekable position.
     */
    fun currentPositionMs(): Long = vlcPlayer.currentPositionMs()

    /** Seeks the current library track to [positionMs] (baw.9.5). No-op for radio. */
    fun seekTo(positionMs: Long) = vlcPlayer.seekToPositionMs(positionMs)

    val isCasting: StateFlow<Boolean> = castManager.isCasting
    val castDeviceName: StateFlow<String?> = castManager.castDeviceName

    val playbackState: StateFlow<PlaybackState> = vlcPlayer.playbackState
    val pausedMessage: StateFlow<String?> = vlcPlayer.pausedMessage
    val currentChannel: StateFlow<Channel?> = vlcPlayer.currentChannel
    val bitrateKbps: StateFlow<Float> = vlcPlayer.bitrateKbps
    val streamStartedAt: StateFlow<Long?> = vlcPlayer.streamStartedAt
    /** The song the station sends in its stream (parity-6kw): after SiriusXM and scores, before the guide. */
    val streamTitle: StateFlow<StreamTitle?> = vlcPlayer.streamTitle

    val currentESPNGame: StateFlow<ESPNGameInfo?> = combine(
        vlcPlayer.currentChannel,
        accountManager.espnGames,
    ) { channel, games ->
        if (channel == null) null else games[channel.id]
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val currentEPGEntries: StateFlow<List<EPGEntry>> = combine(
        vlcPlayer.currentChannel,
        accountManager.epgEntries,
    ) { channel, epgMap ->
        if (channel == null) return@combine emptyList()
        epgMap.epgFor(channel) ?: emptyList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isFavorite: StateFlow<Boolean> = combine(
        vlcPlayer.currentChannel,
        accountManager.favoriteKeys,
    ) { current, keys ->
        // By favourite, not address: a copy in the user's playlist is its channel's (beads_adagio-bxtw).
        current != null && accountManager.favoriteKey(current) in keys
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val currentTrackMetadata: StateFlow<TrackMetadata?> = combine(
        vlcPlayer.currentChannel,
        accountManager.trackMetadata,
        accountManager.espnGames,
        accountManager.appSettings,
    ) { channel, metadata, games, settings ->
        if (channel == null) return@combine null
        val track = metadata[channel.name] ?: return@combine null
        // beads_adagio-59p.3.3: with "prefer live scores" on, an in-progress
        // ESPN game on this channel outranks the SXM track. Suppressing the
        // track here lets every consumer (sheet, mini player) fall through to
        // its existing ESPN branch.
        val game = games[channel.id]
        if (settings.preferLiveScoresOverMetadata && game?.state == ESPNGameInfo.GameState.LIVE) {
            null
        } else {
            track
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val isTrackLoved: StateFlow<Boolean> = combine(
        vlcPlayer.currentChannel,
        accountManager.trackMetadata,
        accountManager.lovedTracks,
    ) { channel, metadata, lovedTracks ->
        if (channel == null) return@combine false
        val track = metadata[channel.name] ?: return@combine false
        lovedTracks.any { it.artist == track.artist && it.title == track.title }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        // Latest only, as iOS ShortEPGLoader: a new channel cancels the old guide request, and
        // track info starts first, so neither waits on a slow guide (beads_adagio-b4ud).
        viewModelScope.launch {
            vlcPlayer.currentChannel.collectLatest { channel ->
                if (channel != null) {
                    accountManager.startTrackMetadataPolling(channel)
                    if (channel.xtreamStreamId != null) {
                        accountManager.loadXtreamEPGForChannel(channel)
                    }
                } else {
                    accountManager.stopTrackMetadataPolling()
                }
            }
        }
    }

    /** Non-null = behind live, or paused with a buffer: drives the status line and LIVE (beads_adagio-6ir). */
    val timeShift: StateFlow<TimeShiftStatus?> = vlcPlayer.timeShiftStatus
    val timeShiftEvents: SharedFlow<TimeShiftEvent> = vlcPlayer.timeShiftEvents
    val listeningTimeMs: StateFlow<Long> = vlcPlayer.listeningTimeMs
    val listeningSegmentStartMs: StateFlow<Long> = vlcPlayer.listeningSegmentStartMs

    fun togglePlayPause() = vlcPlayer.togglePlayPause(fromApp = true)
    fun stop() = vlcPlayer.stop()
    fun playNext() = vlcPlayer.playNext()
    fun playPrevious() = vlcPlayer.playPrevious()
    fun seekToLive() = vlcPlayer.seekToLive()

    fun toggleFavorite() {
        val channel = vlcPlayer.currentChannel.value ?: return
        viewModelScope.launch {
            accountManager.toggleFavorite(channel)
        }
    }

    fun toggleLovedTrack() {
        val channel = vlcPlayer.currentChannel.value ?: return
        val track = accountManager.trackMetadata.value[channel.name] ?: return
        viewModelScope.launch {
            accountManager.toggleLovedTrack(track, channel.name)
        }
    }
}
