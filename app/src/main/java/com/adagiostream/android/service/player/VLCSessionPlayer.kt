package com.adagiostream.android.service.player

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.PlaybackParameters
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import com.adagiostream.android.util.DebugLogger.Category.AUTO
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Bridges VLCPlayerWrapper to Media3's Player interface via SimpleBasePlayer.
 * This allows MediaLibrarySession to work with libVLC for Android Auto,
 * lock screen controls, and media notifications.
 */
@OptIn(UnstableApi::class)
class VLCSessionPlayer(
    private val vlcWrapper: VLCPlayerWrapper,
    private val coordinator: MusicPlaybackCoordinator? = null,
    private val accountManager: AccountManager? = null,
    private val espnScoreService: ESPNScoreService? = null,
    private val audiobookCoordinator: AudiobookPlaybackCoordinator? = null,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var currentMediaItem: MediaItem? = null
    private var currentPlaybackState: Int = STATE_IDLE
    private var currentPlayWhenReady: Boolean = false
    private var currentPlayerError: PlaybackException? = null
    private var playbackStartTimeMs: Long = 0L

    // Channel announcement: briefly show channel name on switch before showing track info
    private var announcingChannelId: String? = null
    private var announceJob: kotlinx.coroutines.Job? = null
    private companion object {
        const val CHANNEL_ANNOUNCE_MS = 2000L
    }

    /** Media3 plays after any answer to a play request: not after one that gave up (parity-t68.14). */
    var ignoresPlay = false

    /**
     * The items set last were an answer that gave up. A Media3 controller (AAOS, Wear) sends its play() after
     * setting them, not inside the answer, so that play is ignored too (beads_adagio-51j8). The next session
     * command, or the wrapper playing (the phone plays straight through it), ends it.
     */
    private var ignoresNextPlay = false

    private var builtChannels: List<Channel> = emptyList()
    private var builtItems: List<MediaItemData> = emptyList()

    /** [channels] as playlist items, none of them on. Kept until the channels change: state is built on every update. */
    private fun channelItems(channels: List<Channel>): List<MediaItemData> {
        if (channels !== builtChannels) {
            builtItems = channels.mapIndexed { index, ch ->
                val mediaItem = MediaItem.Builder()
                    .setMediaId(ch.id)
                    .setUri(ch.streamURL)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(ch.name)
                            .setStation(ch.name)
                            .setArtist(ch.group)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                            .setIsPlayable(true)
                            .build()
                    )
                    .build()
                liveItem(slotUid(index, ch.id), mediaItem, isPlaceholder = true)
            }
            builtChannels = channels
        }
        return builtItems
    }

    /** Per-source playback contract (baw.3.7) of live radio, which a null source stands for. */
    private fun liveItem(uid: Long, item: MediaItem, isPlaceholder: Boolean): MediaItemData =
        MediaItemData.Builder(uid)
            .setMediaItem(item)
            .setMediaMetadata(item.mediaMetadata)
            .setIsPlaceholder(isPlaceholder)
            .setDefaultPositionUs(0)
            .setDurationUs(PlaybackContract.durationUs(null))
            .setIsSeekable(PlaybackContract.isSeekable(null))
            .setIsDynamic(PlaybackContract.isDynamic(null))
            .build()

    init {
        DebugLogger.log("VLCSessionPlayer init", AUTO)
        // Library playback (baw.3.4): refresh session state whenever the active
        // source changes — a new queue track, or a radio↔library switch — so the
        // lock screen / notification track metadata follows auto-advance & next/prev.
        scope.launch {
            vlcWrapper.playbackSource.collect { invalidateState() }
        }
        // The station that is on can be chosen from another list, which changes nothing else.
        scope.launch {
            vlcWrapper.channelList.collect { invalidateState() }
        }
        scope.launch {
            vlcWrapper.pausedMessage.collect { invalidateState() }
        }
        // Observe VLC state changes + metadata updates and invalidate SimpleBasePlayer state
        scope.launch {
            combine(
                vlcWrapper.playbackState,
                vlcWrapper.currentChannel,
                accountManager?.trackMetadata ?: MutableStateFlow<Map<String, com.adagiostream.android.model.TrackMetadata>>(emptyMap()),
                espnScoreService?.gamesByChannel ?: MutableStateFlow<Map<String, com.adagiostream.android.model.ESPNGameInfo>>(emptyMap()),
                accountManager?.epgEntries ?: MutableStateFlow<Map<String, List<com.adagiostream.android.model.EPGEntry>>>(emptyMap()),
                // Recompose when the prefer-live-scores toggle flips (beads_adagio-59p.3.3)
                accountManager?.appSettings ?: MutableStateFlow(com.adagiostream.android.model.AppSettings()),
                // In 5 s steps, so a pause doesn't re-post the notification every second.
                vlcWrapper.timeShiftStatus.map { it?.coarse }.distinctUntilChanged(),
                vlcWrapper.streamTitle,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                Triple(values[0] as PlaybackState, values[1] as Channel?, values[6] as TimeShiftStatus?)
            }.collect { (state, channel, timeShift) ->
                val prevState = currentPlaybackState
                currentPlaybackState = when (state) {
                    is PlaybackState.Idle -> STATE_IDLE
                    is PlaybackState.Buffering -> STATE_BUFFERING
                    is PlaybackState.Playing -> STATE_READY
                    is PlaybackState.Paused -> STATE_READY
                    is PlaybackState.CatchingUp -> STATE_READY
                    // Must stay IDLE: SimpleBasePlayer throws if playerError is set in any non-IDLE state.
                    is PlaybackState.Error -> STATE_IDLE
                }
                // Media3 shows Pause in the notification while playWhenReady: the same button as the app's (sb7a).
                currentPlayWhenReady = PlaybackContract.buttonPauses(state)
                currentPlayerError = sessionPlayerError(currentPlayerError, state)
                if (state is PlaybackState.Playing) ignoresNextPlay = false

                // Track when playback started so we can report stable elapsed time
                if (currentPlaybackState == STATE_READY && prevState != STATE_READY) {
                    playbackStartTimeMs = System.currentTimeMillis()
                } else if (currentPlaybackState == STATE_IDLE) {
                    playbackStartTimeMs = 0L
                }

                if (prevState != currentPlaybackState) {
                    DebugLogger.log("VLCSessionPlayer state: ${state::class.simpleName} → media3State=$currentPlaybackState, playWhenReady=$currentPlayWhenReady", AUTO)
                }

                if (channel != null) {
                    // Detect channel switch → announce channel name briefly
                    val prevChannelId = currentMediaItem?.mediaId
                    if (prevChannelId != null && prevChannelId != channel.id) {
                        announcingChannelId = channel.id
                        announceJob?.cancel()
                        announceJob = scope.launch {
                            kotlinx.coroutines.delay(CHANNEL_ANNOUNCE_MS)
                            announcingChannelId = null
                            invalidateState()
                        }
                    }

                    // Resolve dynamic artist text: SXM track > ESPN game > stream title > EPG program > channel name (iOS, parity-6kw).
                    // Behind live it is still what's airing, not what's heard (time-shift spec E19).
                    val trackMeta = accountManager?.trackMetadata?.value?.get(channel.name)
                    val espnGame = espnScoreService?.gamesByChannel?.value?.get(channel.id)
                    val streamTitle = vlcWrapper.streamTitle.value
                    // beads_adagio-59p.3.3: an in-progress game outranks the SXM
                    // track when the user prefers live scores (default on).
                    val liveGameWins = espnGame?.state == com.adagiostream.android.model.ESPNGameInfo.GameState.LIVE &&
                        accountManager?.appSettings?.value?.preferLiveScoresOverMetadata != false

                    val displayTitle: String
                    val displayArtist: String
                    val artworkUri: android.net.Uri?

                    // During channel announcement, show channel name/group instead of track info
                    if (announcingChannelId == channel.id) {
                        displayTitle = channel.name
                        displayArtist = channel.group
                        artworkUri = channel.logoURL?.let(CoverProvider::uriFor)
                    } else {
                        val epgEntry = accountManager?.epgEntries?.value?.epgFor(channel)?.firstOrNull { it.isCurrentlyAiring }
                        when {
                            trackMeta != null && !liveGameWins -> {
                                displayTitle = trackMeta.title
                                displayArtist = trackMeta.artist
                                artworkUri = trackMeta.albumArtURL?.let(CoverProvider::uriFor)
                                    ?: channel.logoURL?.let(CoverProvider::uriFor)
                            }
                            espnGame != null -> {
                                displayTitle = espnGame.nowPlayingTitle
                                displayArtist = espnGame.nowPlayingSubtitle
                                artworkUri = channel.logoURL?.let(CoverProvider::uriFor)
                            }
                            streamTitle != null -> {
                                displayTitle = streamTitle.title
                                displayArtist = streamTitle.artist ?: channel.name
                                artworkUri = channel.logoURL?.let(CoverProvider::uriFor)
                            }
                            epgEntry != null -> {
                                displayTitle = epgEntry.title
                                displayArtist = channel.name
                                artworkUri = channel.logoURL?.let(CoverProvider::uriFor)
                            }
                            else -> {
                                displayTitle = channel.name
                                // iOS: "Loading..." while the station connects, then the group.
                                displayArtist = if (state is PlaybackState.Buffering) "Loading..." else channel.group
                                artworkUri = channel.logoURL?.let(CoverProvider::uriFor)
                            }
                        }
                    }

                    currentMediaItem = MediaItem.Builder()
                        .setMediaId(channel.id)
                        .setUri(channel.streamURL)
                        .setMediaMetadata(
                            MediaMetadata.Builder()
                                .setTitle(displayTitle)
                                .setStation(channel.name)
                                // The car / lock-screen subtitle: the time-shift status takes it over.
                                .setArtist(radioStatusText(state, timeShift, vlcWrapper.pausedMessage.value) ?: displayArtist)
                                .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                                .setIsPlayable(true)
                                .apply { artworkUri?.let { setArtworkUri(it) } }
                                .build()
                        )
                        .build()
                } else {
                    currentMediaItem = null
                }

                invalidateState()
            }
        }
    }

    /**
     * SimpleBasePlayer requires every MediaItemData UID in a playlist to be
     * unique, but Channel/Track ids can collide (GH#9: two channels sharing a
     * tvg-id crash with "Duplicate MediaItemData UID"). Mixing the slot index
     * into the high bits guarantees uniqueness; seeks are index-based, so UIDs
     * are only used internally by Media3 for item identity.
     */
    private fun slotUid(index: Int, id: String): Long =
        (index.toLong() shl 32) or (id.hashCode().toLong() and 0xFFFFFFFFL)

    override fun getState(): State {
        val source = vlcWrapper.playbackSource.value
        val builder = State.Builder()
            .setAvailableCommands(availableCommands(source))
            .setPlayWhenReady(currentPlayWhenReady, PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(currentPlaybackState)
            .setPlayerError(currentPlayerError)

        val hasPlaylist = when (source) {
            is PlaybackSource.Library -> buildLibraryState(builder, source)
            is PlaybackSource.Audiobook -> buildAudiobookState(builder, source)
            else -> buildRadioState(builder)
        }
        // SimpleBasePlayer forbids an empty playlist outside IDLE/ENDED. A
        // session command (e.g. media-button pause) can arrive while the
        // source has no content but VLC still reports READY/BUFFERING —
        // coerce to IDLE instead of crashing.
        if (!hasPlaylist && currentPlaybackState != STATE_IDLE && currentPlaybackState != STATE_ENDED) {
            builder.setPlaybackState(STATE_IDLE)
        }
        return builder.build()
    }

    /**
     * Command set per source. Radio keeps EXACTLY the live command set (no
     * positional seek, no shuffle/repeat) — that's the live regression guard.
     * Library adds positional seek + shuffle/repeat so the scrubber and mode
     * toggles work for music tracks (baw.3.5 / baw.3.6).
     */
    private fun availableCommands(source: PlaybackSource?): Player.Commands {
        val commands = Player.Commands.Builder()
            .addAll(
                COMMAND_PLAY_PAUSE,
                COMMAND_STOP,
                COMMAND_PREPARE,
                COMMAND_SET_MEDIA_ITEM,
                COMMAND_CHANGE_MEDIA_ITEMS,
                COMMAND_SEEK_TO_NEXT,
                COMMAND_SEEK_TO_PREVIOUS,
                COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                COMMAND_GET_CURRENT_MEDIA_ITEM,
                COMMAND_GET_METADATA,
            )
        if (source is PlaybackSource.Library) {
            commands.addAll(
                COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                COMMAND_SEEK_TO_MEDIA_ITEM,
                COMMAND_GET_TIMELINE,
                COMMAND_SET_SHUFFLE_MODE,
                COMMAND_SET_REPEAT_MODE,
            )
        }
        // Audiobooks (beads_adagio-59p.1.5): whole-book positional seek +
        // variable speed. Next/prev stay in the base set — they route to
        // chapter skip in handleSeek. No shuffle/repeat for books.
        if (source is PlaybackSource.Audiobook) {
            commands.addAll(
                COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                COMMAND_GET_TIMELINE,
                COMMAND_SET_SPEED_AND_PITCH,
            )
        }
        return commands.build()
    }

    /**
     * Session state for audiobook / podcast-episode playback (beads_adagio-59p.1.5): one media
     * item laid out as on iOS (parity-1yf) — title = current chapter (falling back to the book),
     * artist = author, album = book — with the WHOLE BOOK's duration and the global timeline
     * position from the coordinator, plus the active playback speed.
     */
    private fun buildAudiobookState(builder: State.Builder, source: PlaybackSource.Audiobook): Boolean {
        val artworkUri = source.coverUrl?.let(CoverProvider::uriFor)
        val line = vlcWrapper.pausedMessage.value ?: source.author
        val metadata = MediaMetadata.Builder()
            .setTitle(source.chapterTitle ?: source.bookTitle)
            // The car / lock-screen subtitle: why it is paused takes it over while it shows, then the author
            // returns (parity-gyw, parity-1yf).
            .setArtist(line)
            .setSubtitle(line) // Android Auto's now-playing line: the same as the lock screen's
            .setAlbumTitle(source.bookTitle)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply { artworkUri?.let { setArtworkUri(it) } }
            .build()
        val mediaItem = MediaItem.Builder()
            .setMediaId(source.libraryItemId)
            .setMediaMetadata(metadata)
            .build()
        builder.setPlaylist(
            listOf(
                SimpleBasePlayer.MediaItemData.Builder(source.libraryItemId.hashCode().toLong())
                    .setMediaItem(mediaItem)
                    .setMediaMetadata(metadata)
                    .setIsPlaceholder(false)
                    .setDefaultPositionUs(0)
                    .setDurationUs(PlaybackContract.durationUs(source))
                    .setIsSeekable(PlaybackContract.isSeekable(source))
                    .setIsDynamic(PlaybackContract.isDynamic(source))
                    .build()
            )
        )
        builder.setCurrentMediaItemIndex(0)
        builder.setContentPositionMs(audiobookCoordinator?.globalPositionMs() ?: 0L)
        builder.setPlaybackParameters(PlaybackParameters(audiobookCoordinator?.speed ?: 1.0f))
        builder.setIsLoading(currentPlaybackState == STATE_BUFFERING)
        return true
    }

    /**
     * Builds session state for an on-demand library queue (baw.3.4 / 3.5 / 3.6):
     * per-track title/artist(NAME)/album/artwork, a real seekable duration +
     * position, and shuffle/repeat state — all sourced from [PlaybackContract] and
     * the [coordinator] so the live contract stays untouched.
     */
    private fun buildLibraryState(builder: State.Builder, source: PlaybackSource.Library): Boolean {
        val tracks = source.queue
        if (tracks.isEmpty()) return false
        val currentIndex = source.index.coerceIn(0, tracks.lastIndex)
        val artworkUri = coordinator?.nowPlayingArtworkUrl?.value?.let(CoverProvider::uriFor)
        val albumTitle = coordinator?.nowPlayingAlbumTitle?.value

        val playlistItems = tracks.mapIndexed { index, track ->
            val isCurrent = index == currentIndex
            val metaBuilder = MediaMetadata.Builder()
                .setTitle(track.title)
                // Artist display NAME (Track.artist), never the opaque artistId. Why it is paused takes it over (461t).
                .setArtist(vlcWrapper.pausedMessage.value ?: track.artist)
                .setAlbumTitle(albumTitle)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .setIsPlayable(true)
                .setIsBrowsable(false)
            if (isCurrent && artworkUri != null) metaBuilder.setArtworkUri(artworkUri)
            val mediaItem = MediaItem.Builder()
                .setMediaId(track.id)
                .setMediaMetadata(metaBuilder.build())
                .build()
            // Only the active track carries the real source so duration resolves;
            // others are placeholders so Media3 exposes next/prev without prefetch.
            val itemSource = if (isCurrent) source else null
            SimpleBasePlayer.MediaItemData.Builder(slotUid(index, track.id))
                .setMediaItem(mediaItem)
                .setMediaMetadata(mediaItem.mediaMetadata)
                .setIsPlaceholder(!isCurrent)
                .setDefaultPositionUs(0)
                .setDurationUs(if (isCurrent) PlaybackContract.durationUs(source) else C.TIME_UNSET)
                .setIsSeekable(PlaybackContract.isSeekable(itemSource))
                .setIsDynamic(PlaybackContract.isDynamic(source))
                .build()
        }
        builder.setPlaylist(playlistItems)
        builder.setCurrentMediaItemIndex(currentIndex)
        // Real scrubber position/duration come from libVLC via the wrapper (baw.3.6).
        builder.setContentPositionMs(vlcWrapper.currentPositionMs())
        builder.setIsLoading(currentPlaybackState == STATE_BUFFERING)
        // Shuffle + repeat surfaced through the session (baw.3.5).
        builder.setShuffleModeEnabled(coordinator?.shuffleEnabled ?: false)
        builder.setRepeatMode(
            Media3RepeatMapping.toMedia3(coordinator?.repeatMode ?: RepeatMode.Off),
        )
        return true
    }

    /** Builds session state for the live radio path — unchanged live behaviour. */
    private fun buildRadioState(builder: State.Builder): Boolean {
        val item = currentMediaItem
        val currentChannel = vlcWrapper.currentChannel.value
        if (item != null && currentChannel != null) {
            // If currentMediaItem is stale (e.g. combine flow hasn't caught up), use the
            // actual current channel for the active slot so AA never shows wrong metadata.
            val activeItem = if (item.mediaId == currentChannel.id) item else {
                DebugLogger.log("getState() - STALE currentMediaItem: item.mediaId=${browseIdForLog(item.mediaId)} vs currentChannel.id=${currentChannel.id}, rebuilding", AUTO)
                MediaItem.Builder()
                    .setMediaId(currentChannel.id)
                    .setUri(currentChannel.streamURL)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(currentChannel.name)
                            .setStation(currentChannel.name)
                            .setArtist(currentChannel.group)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                            .setIsPlayable(true)
                            .apply { currentChannel.logoURL?.let { setArtworkUri(CoverProvider.uriFor(it)) } }
                            .build()
                    )
                    .build()
            }
            val meta = activeItem.mediaMetadata
            DebugLogger.log("getState() - mediaId=${browseIdForLog(activeItem.mediaId)}, artwork=${UrlSanitizer.address(meta.artworkUri?.toString())}", AUTO)

            // Build playlist from channel list so Media3 exposes skip next/previous actions
            val channels = vlcWrapper.channelList.value
            val currentIndex = channels.indexOfFirst { it.id == currentChannel.id }
            if (channels.size > 1 && currentIndex >= 0) {
                val playlistItems = channelItems(channels).toMutableList()
                playlistItems[currentIndex] = liveItem(slotUid(currentIndex, currentChannel.id), activeItem, isPlaceholder = false)
                builder.setPlaylist(playlistItems)
                builder.setCurrentMediaItemIndex(currentIndex)
            } else { // alone, or its account was deleted
                builder.setPlaylist(listOf(liveItem(activeItem.mediaId.hashCode().toLong(), activeItem, isPlaceholder = false)))
                builder.setCurrentMediaItemIndex(0)
            }

            // Report stable elapsed time so the clock doesn't reset on every invalidateState()
            val elapsedMs = if (playbackStartTimeMs > 0) System.currentTimeMillis() - playbackStartTimeMs else 0L
            builder.setContentPositionMs(elapsedMs)
            builder.setIsLoading(currentPlaybackState == STATE_BUFFERING)
            return true
        } else {
            DebugLogger.log("getState() - no current media item, state=$currentPlaybackState", AUTO)
            return false
        }
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        // Playback is handled by VLCPlayerWrapper.play() via the service callback
        ignoresNextPlay = ignoresPlay
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        DebugLogger.log("handleSetPlayWhenReady($playWhenReady), ignoresPlay=$ignoresPlay", AUTO)
        if (playWhenReady) {
            if (!ignoresPlay && !ignoresNextPlay) vlcWrapper.resume()
        } else {
            vlcWrapper.pause()
        }
        ignoresNextPlay = false
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        DebugLogger.log("handleStop()", AUTO)
        ignoresNextPlay = false
        vlcWrapper.stop()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        DebugLogger.log("handleSeek() - index=$mediaItemIndex, pos=$positionMs, command=$seekCommand, source=${vlcWrapper.playbackSource.value?.javaClass?.simpleName}", AUTO)
        ignoresNextPlay = false

        // Audiobook (beads_adagio-59p.1.5): next/prev = chapter skip (with the
        // >3s restart rule in the coordinator's timeline); positional seek is
        // BOOK-GLOBAL and crosses file boundaries via the coordinator.
        if (vlcWrapper.playbackSource.value is PlaybackSource.Audiobook) {
            when (seekCommand) {
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> audiobookCoordinator?.nextChapter()
                COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> audiobookCoordinator?.previousChapter()
                else -> {
                    DebugLogger.log("handleSeek() - audiobook global seek to ${positionMs}ms", AUTO)
                    audiobookCoordinator?.seekTo(positionMs / 1000.0)
                }
            }
            return Futures.immediateVoidFuture()
        }

        // Library: next/prev drive the queue; positional seek scrubs the track (baw.3.6).
        // Radio path is unchanged — channel next/prev only, never positional.
        if (vlcWrapper.playbackSource.value is PlaybackSource.Library) {
            when (seekCommand) {
                COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> coordinator?.next()
                COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> coordinator?.previous()
                COMMAND_SEEK_TO_MEDIA_ITEM -> {
                    DebugLogger.log("handleSeek() - library jump to queue index $mediaItemIndex", AUTO)
                    if (mediaItemIndex != C.INDEX_UNSET) coordinator?.playIndex(mediaItemIndex)
                }
                else -> {
                    DebugLogger.log("handleSeek() - library positional seek to ${positionMs}ms", AUTO)
                    vlcWrapper.seekToPositionMs(positionMs)
                }
            }
            return Futures.immediateVoidFuture()
        }

        when (seekCommand) {
            COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                DebugLogger.log("handleSeek() - skipping to next", AUTO)
                vlcWrapper.playNext()
            }
            COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                DebugLogger.log("handleSeek() - skipping to previous", AUTO)
                vlcWrapper.playPrevious()
            }
            else -> {
                // Media3 may send COMMAND_SEEK_TO_MEDIA_ITEM with a specific index
                val channels = vlcWrapper.channelList.value
                if (mediaItemIndex in channels.indices) {
                    DebugLogger.log("handleSeek() - seeking to channel index $mediaItemIndex: id=${channels[mediaItemIndex].id}", AUTO)
                    vlcWrapper.play(channels[mediaItemIndex])
                }
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        DebugLogger.log("handleSetPlaybackParameters(speed=${playbackParameters.speed})", AUTO)
        // Variable speed is an audiobook-only feature (beads_adagio-59p.1.5).
        if (vlcWrapper.playbackSource.value is PlaybackSource.Audiobook) {
            audiobookCoordinator?.setSpeed(playbackParameters.speed)
            invalidateState()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        DebugLogger.log("handleSetRepeatMode($repeatMode)", AUTO)
        coordinator?.setRepeatMode(Media3RepeatMapping.fromMedia3(repeatMode))
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        DebugLogger.log("handleSetShuffleModeEnabled($shuffleModeEnabled)", AUTO)
        coordinator?.setShuffle(shuffleModeEnabled)
        invalidateState()
        return Futures.immediateVoidFuture()
    }

    /**
     * Stops following the wrapper, which outlives this player (beads_adagio-abrl). Not in [handleRelease]:
     * without COMMAND_RELEASE, [release] never calls it.
     */
    fun stopWatching() = scope.cancel()

    /** Releases nothing: the wrapper is the app's one player and outlives the session (beads_adagio-abrl). */
    override fun handleRelease(): ListenableFuture<*> {
        DebugLogger.log("handleRelease()", AUTO)
        return Futures.immediateVoidFuture()
    }
}

/**
 * Session error for [state] (beads_adagio-ir7.3, iOS evf alert rule). Reuses
 * [previous] for the same message: SimpleBasePlayer signals onPlayerError on
 * identity change, so a re-signal would re-alert. Any non-Error state — every
 * play start sets Buffering — clears it.
 */
internal fun sessionPlayerError(previous: PlaybackException?, state: PlaybackState): PlaybackException? = when {
    state !is PlaybackState.Error -> null
    previous?.message == state.message -> previous
    else -> PlaybackException(state.message, null, PlaybackException.ERROR_CODE_UNSPECIFIED)
}
