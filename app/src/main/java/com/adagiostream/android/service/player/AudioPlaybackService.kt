@file:kotlin.OptIn(kotlinx.coroutines.FlowPreview::class)

package com.adagiostream.android.service.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.media.AudioManager
import android.net.Uri
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.CommandButton
import com.adagiostream.android.R
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AutoSourceOrder
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CarResume
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.epgFor
import com.adagiostream.android.model.ESPNGameInfo
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.navidrome.Album
import com.adagiostream.android.service.navidrome.AlbumListType
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.navidrome.NavidromePlaylist
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.persistence.LastPlayed
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.download.AudiobookDownloadManager
import com.adagiostream.android.ui.screens.music.storageAccountLabels
import com.adagiostream.android.service.audiobookshelf.AbsEpisode
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.audiobookshelf.PodcastPlaybackContext
import com.adagiostream.android.service.audiobookshelf.PodcastShow
import com.adagiostream.android.service.audiobookshelf.sortedEpisodes
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import com.adagiostream.android.util.DebugLogger.Category.AUTO
import com.adagiostream.android.widget.loadWidgetArtwork
import com.adagiostream.android.widget.widgetArtworkUrl
import com.adagiostream.android.widget.widgetTitle
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import javax.inject.Inject

@AndroidEntryPoint
class AudioPlaybackService : MediaLibraryService() {

    @Inject lateinit var vlcPlayerWrapper: VLCPlayerWrapper
    @Inject lateinit var accountManager: AccountManager
    @Inject lateinit var persistenceService: PersistenceService
    @Inject lateinit var espnScoreService: ESPNScoreService
    @Inject lateinit var customPlaylistManager: CustomPlaylistManager
    @Inject lateinit var musicPlaybackCoordinator: MusicPlaybackCoordinator
    @Inject lateinit var musicLibraryRepository: MusicLibraryRepository
    @Inject lateinit var navidromeApiFactory: NavidromeApiFactory
    @Inject lateinit var audiobookPlaybackCoordinator: AudiobookPlaybackCoordinator
    @Inject lateinit var audiobookshelfApiProvider: AudiobookshelfApiProvider
    @Inject lateinit var audiobookPlaybackLauncher: AudiobookPlaybackLauncher
    @Inject lateinit var podcastPlaybackLauncher: PodcastPlaybackLauncher
    @Inject lateinit var carConnection: CarConnection
    @Inject lateinit var audiobookDownloadManager: AudiobookDownloadManager

    @VisibleForTesting internal var mediaLibrarySession: MediaLibrarySession? = null
    @VisibleForTesting internal var sessionPlayer: VLCSessionPlayer? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var customButtonJob: Job? = null

    // ---- Navidrome / music browse state (baw.7.1) -------------------------

    /**
     * Resolved [NavidromeApi] for the currently-configured Subsonic account, or
     * null when no Subsonic account exists. Updated reactively in [onCreate].
     *
     * Reads from [AccountManager.accounts] (never blocks the Auto callback).
     */
    private var subsonicApi: NavidromeApi? = null

    /**
     * In-memory playlist cache (baw.7.1). Populated by a background coroutine
     * whenever the Subsonic API changes; served immediately from memory in
     * [onGetChildren] so the Auto callback never blocks on the network.
     */
    private val cachedMusicPlaylists = mutableListOf<NavidromePlaylist>()

    /**
     * Per-playlist track cache keyed by playlist ID (baw.7.1). Populated on
     * demand when the user first opens a playlist; empty list is returned until
     * the background fetch completes, then [notifyChildrenChanged] is fired.
     */
    private val cachedMusicPlaylistTracks = mutableMapOf<String, List<Track>>()

    /**
     * In-memory "newest 50 albums" cache for the [MusicAutoMediaMapper.MUSIC_ALBUMS_ID]
     * root node (baw.7.1, iOS parity). Refreshed alongside the playlist cache.
     */
    private val cachedMusicAlbums = mutableListOf<Album>()

    /**
     * In-memory "random 100 songs" cache for the [MusicAutoMediaMapper.MUSIC_SONGS_ID]
     * root node (baw.7.1, iOS parity: random 100).
     */
    private val cachedRandomSongs = mutableListOf<Track>()

    /** The account [cachedRandomSongs] belongs to. */
    private var randomSongsAccount: AccountType.Subsonic? = null

    // ---- Audiobookshelf browse state (beads_adagio-59p.1.7) ----------------

    /**
     * Resolved [AudiobookshelfApi] for the first enabled Audiobookshelf
     * account, or null when none exists. Updated reactively in [onCreate];
     * a cold browse before the first accounts emission resolves through
     * [resolveAbsApiNow] (mirrors [resolveSubsonicApiNow]).
     */
    private var absApi: AudiobookshelfApi? = null

    /** The account [absApi] signs in to: set with it, so rows from its caches carry its account (beads_adagio-9m6w). */
    private var absApiAccountId: String? = null

    /** [absApi] for [accounts], picked as the provider picks it. */
    private fun takeAbsApi(accounts: List<Account>): AudiobookshelfApi? {
        absApi = audiobookshelfApiProvider.apiFrom(accounts)
        absApiAccountId = accounts.firstOrNull { it.isEnabled && it.type is AccountType.Audiobookshelf }?.id
        return absApi
    }

    /**
     * Book-type libraries for the "Audiobooks" root, or null when not fetched
     * yet. Populated on-demand from the first browse (never at service init),
     * following the baw.7.1 cache + notifyChildrenChanged pattern.
     */
    private var cachedAbsLibraries: List<AbsLibrary>? = null

    /** Per-library book cache keyed by ABS library ID (on-demand, baw.7.1 pattern). */
    private val cachedAbsBooks = mutableMapOf<String, List<AbsLibraryItem>>()

    // ---- Podcast browse state (beads_adagio-59p.2.4) -----------------------

    /**
     * Podcast-type libraries, or null when not fetched yet. Also GATES the root
     * "Podcasts" node: it's shown only when this resolves to >=1 library
     * ([hasPodcastLibrary]). Prefetched on account change (so the node can
     * appear) and populated on-demand from the first browse, following the same
     * baw.7.1 cache + notifyChildrenChanged pattern as [cachedAbsLibraries].
     */
    private var cachedPodcastLibraries: List<AbsLibrary>? = null

    /** Per-library show cache keyed by ABS library ID (on-demand). */
    private val cachedPodcastShows = mutableMapOf<String, List<PodcastShow>>()

    /** Per-show episode cache keyed by show library-item ID (on-demand). */
    private val cachedPodcastEpisodes = mutableMapOf<String, List<AbsEpisode>>()

    companion object {
        private const val NOTIFICATION_CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1001
        private const val LOVED_SONGS_ID = "loved_songs"
        /** Long enough for a channel list on a slow connection, short enough that the listener still expects it. */
        private const val PLAY_REQUEST_LIMIT_MS = 20_000L
        private val TOGGLE_FAVORITE_COMMAND = SessionCommand("TOGGLE_FAVORITE", Bundle.EMPTY)
        private val SEEK_TO_LIVE_COMMAND = SessionCommand("SEEK_TO_LIVE", Bundle.EMPTY)
        private val TOGGLE_LOVED_TRACK_COMMAND = SessionCommand("TOGGLE_LOVED_TRACK", Bundle.EMPTY)
        private val TOGGLE_SHUFFLE_COMMAND = SessionCommand("TOGGLE_SHUFFLE", Bundle.EMPTY)
        private val CYCLE_REPEAT_COMMAND = SessionCommand("CYCLE_REPEAT", Bundle.EMPTY)
        private val CYCLE_SPEED_COMMAND = SessionCommand("CYCLE_SPEED", Bundle.EMPTY)

        /**
         * The car's buttons for a stream. parity-8ce, as CarPlay updateNowPlayingButtons: the Love Track heart only
         * while a song is known ([isLoved] not null), as it saves that song.
         */
        @OptIn(UnstableApi::class)
        internal fun radioButtons(isFavorite: Boolean, isLoved: Boolean?, isTimeShifted: Boolean): List<CommandButton> = listOfNotNull(
            // First: the notification only has room for two custom buttons.
            CommandButton.Builder(CommandButton.ICON_FAST_FORWARD)
                .setDisplayName(JUMP_TO_LIVE)
                .setSessionCommand(SEEK_TO_LIVE_COMMAND)
                .build()
                .takeIf { isTimeShifted },
            CommandButton.Builder(if (isFavorite) CommandButton.ICON_STAR_FILLED else CommandButton.ICON_STAR_UNFILLED)
                .setDisplayName("Favorite")
                .setSessionCommand(TOGGLE_FAVORITE_COMMAND)
                .build(),
            isLoved?.let {
                CommandButton.Builder(if (it) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
                    .setDisplayName("Love Track")
                    .setSessionCommand(TOGGLE_LOVED_TRACK_COMMAND)
                    .build()
            },
        )
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        DebugLogger.log("AudioPlaybackService.onCreate()", AUTO)
        createNotificationChannel()
        // Auto-advance seam (baw.3.3): when a library track ends naturally, the
        // wrapper fires this; the coordinator advances the queue (honouring
        // RepeatMode.One restart) and starts the next track.
        vlcPlayerWrapper.onLibraryTrackEnded = { musicPlaybackCoordinator.onTrackEnded() }
        // Audiobook file chaining (beads_adagio-59p.1.5): when the active FILE of a
        // multi-file book ends, the coordinator loads the next file on the timeline.
        vlcPlayerWrapper.onAudiobookFileEnded = { audiobookPlaybackCoordinator.onFileEnded() }
        buildSession()
        DebugLogger.log("MediaLibrarySession built: ${mediaLibrarySession != null}", AUTO)

        // Refresh the lists in the car whose content changed (debounced to batch rapid changes during init).
        // Media3 only passes it on to a controller that has that list open.
        serviceScope.launch {
            var shown = emptyMap<String, List<Any>>()
            combine(
                accountManager.carGroups,
                accountManager.favorites,
                customPlaylistManager.playlists,
                ::Triple,
            )
                .debounce(500L)
                .map { (groups, favorites, playlists) ->
                    val lists = carLists(groups, favorites, playlists)
                    changedLists(shown, lists).also { shown = lists }
                }
                .flowOn(Dispatchers.Default)
                .collect { changed ->
                    if (changed.isEmpty()) return@collect
                    DebugLogger.log("Browse tree data changed: ${changed.size} list(s)", AUTO)
                    changed.forEach { (id, size) ->
                        notifyChildrenChangedAll(id, if (id == ROOT_ID) currentRootChildCount() else size)
                    }
                }
        }

        refreshRootWhenAccountsProblemChanges()
        watchDownloadCovers()
        watchCarDownloads()

        // Reactive browse tree updates for dynamic subtitle data (ESPN scores, SXM tracks, EPG)
        serviceScope.launch {
            combine(
                accountManager.feedMetadata,
                espnScoreService.gamesByChannel,
                accountManager.epgEntries,
            ) { feed, espn, epg -> Triple(feed.size, espn.size, epg.size) }
                .debounce(1000L)
                .distinctUntilChanged()
                .collect { (feedCount, espnCount, epgCount) ->
                    val controllers = mediaLibrarySession?.connectedControllers ?: emptyList()
                    if (controllers.isNotEmpty() && (feedCount > 0 || espnCount > 0 || epgCount > 0)) {
                        DebugLogger.log("Dynamic subtitle data changed: feed=$feedCount, espn=$espnCount, epg=$epgCount — refreshing browse tree", AUTO)
                        val groups = accountManager.carGroups.value
                        val favorites = accountManager.favoriteChannels()
                        controllers.forEach { controller ->
                            groups.forEach { group ->
                                mediaLibrarySession?.notifyChildrenChanged(controller, group.name, group.channels.size, null)
                            }
                            if (favorites.isNotEmpty()) {
                                mediaLibrarySession?.notifyChildrenChanged(controller, FAVORITES_ID, favorites.size, null)
                            }
                        }
                    }
                }
        }

        // Persist last played channel + start XM metadata polling for now-playing display
        serviceScope.launch {
            vlcPlayerWrapper.currentChannel.collect { channel ->
                if (channel != null) {
                    persistenceService.saveLastPlayed(LastPlayed.Channel(channel.id))
                    accountManager.startTrackMetadataPolling(channel)
                } else {
                    accountManager.stopTrackMetadataPolling()
                }
            }
        }

        // Persist last played library track + position (baw.10): mirrors the
        // channel save above so onPlaybackResumption can rebuild library
        // playback (queue + track + position), not just channels.
        //
        // Write strategy (baw.14 review): the full queue is serialized ONCE per
        // queue (identity change — MusicQueueManager keeps the same List across
        // track advances); every other trigger (track advance, pause, the 10s
        // tick) only rewrites the tiny position sidecar. Emissions are deduped
        // on source identity + state class — never full Track-list equality —
        // and the writes themselves run on Dispatchers.IO inside
        // PersistenceService, off this Main-dispatcher scope.
        serviceScope.launch { recordOnDemand() }
        serviceScope.launch {
            while (true) {
                delay(10_000L)
                val source = vlcPlayerWrapper.playbackSource.value
                if (source is PlaybackSource.Library && vlcPlayerWrapper.playbackState.value is PlaybackState.Playing) {
                    persistenceService.saveLastPlayedPosition(source.index, vlcPlayerWrapper.currentPositionMs())
                }
            }
        }

        // Watch for Subsonic account changes → resolve API, pre-fetch playlists (baw.7.1)
        serviceScope.launch {
            accountManager.accounts.collect { accounts ->
                val subsonic = accounts
                    .filter { it.isEnabled }
                    .firstNotNullOfOrNull { it.type as? AccountType.Subsonic }
                val newApi = subsonic?.let { s ->
                    navidromeApiFactory.create(s.host, s.username, s.password)
                }
                val apiChanged = newApi?.let { true } ?: (subsonicApi != null)
                subsonicApi = newApi
                // Audiobookshelf account changes (beads_adagio-59p.1.7): the
                // provider caches per account id+host, so a token rotation
                // returns the SAME instance (no cache reset); an account
                // add/edit/delete returns a different one → drop the browse
                // caches so stale libraries/books never survive an account swap.
                val oldAbsApi = absApi
                val newAbsApi = takeAbsApi(accounts)
                val absChanged = newAbsApi !== oldAbsApi
                if (absChanged) {
                    cachedAbsLibraries = null
                    cachedAbsBooks.clear()
                    cachedPodcastLibraries = null
                    cachedPodcastShows.clear()
                    cachedPodcastEpisodes.clear()
                }
                // Prefetch podcast libraries so the "Podcasts" root node can
                // appear/disappear reactively (it's GATED on >=1 podcast
                // library, unlike Audiobooks which shows on any ABS account).
                // On success this fires notifyChildrenChanged(ROOT_ID) itself.
                if (newAbsApi != null) {
                    prefetchPodcastLibraries()
                }
                if (apiChanged || absChanged) {
                    // Notify Root children so the Music/Audiobooks nodes appear/disappear
                    val controllers = mediaLibrarySession?.connectedControllers ?: emptyList()
                    val rootChildCount = currentRootChildCount()
                    controllers.forEach { controller ->
                        mediaLibrarySession?.notifyChildrenChanged(controller, ROOT_ID, rootChildCount, null)
                    }
                }
                // Background-fetch playlists/albums/songs for the in-memory caches
                // (non-blocking for Auto — see prefetchMusicList()).
                if (newApi != null) {
                    prefetchMusicList(MusicAutoMediaMapper.MUSIC_PLAYLISTS_ID, cachedMusicPlaylists, "playlist") {
                        newApi.getPlaylists()
                    }
                    prefetchMusicList(MusicAutoMediaMapper.MUSIC_ALBUMS_ID, cachedMusicAlbums, "album") {
                        newApi.getAlbumList2(type = AlbumListType.NEWEST, size = 50)
                    }
                    loadRandomSongs(subsonic, newApi)
                }
            }
        }

        // Stop foreground when playback goes idle + update widget
        serviceScope.launch {
            var hadTimeShift = false
            combine(
                vlcPlayerWrapper.playbackState,
                vlcPlayerWrapper.currentChannel,
                vlcPlayerWrapper.timeShiftStatus.map { it?.coarse }.distinctUntilChanged(),
                vlcPlayerWrapper.playbackSource,
                vlcPlayerWrapper.pausedMessage,
            ) { state, channel, timeShift, source, pausedMessage ->
                Triple(state, widgetTitle(channel, source, state), timeShift) to pausedMessage
            }.collect { (triple, pausedMessage) ->
                val (state, title, timeShift) = triple
                // Buffer gone while paused (idle limit): let Media3 decide about the foreground again.
                if (hadTimeShift && timeShift == null && state is PlaybackState.Paused) triggerNotificationUpdate()
                hadTimeShift = timeShift != null
                if (state is PlaybackState.Idle) {
                    DebugLogger.log("Playback idle — removing foreground", AUTO)
                    ServiceCompat.stopForeground(this@AudioPlaybackService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
                // Update home screen widget
                val statusText = radioStatusText(state, timeShift, pausedMessage) ?: when (state) {
                    is PlaybackState.Playing -> "Playing"
                    is PlaybackState.Buffering -> "Buffering..."
                    is PlaybackState.Error -> state.message
                    else -> pausedMessage ?: ""
                }
                com.adagiostream.android.widget.NowPlayingWidgetProvider.updateWidget(
                    this@AudioPlaybackService,
                    title,
                    statusText,
                    state,
                )
            }
        }

        // The widget's picture (parity-t68.26): the app icon until the new one has loaded, as on iOS.
        serviceScope.launch {
            combine(
                vlcPlayerWrapper.currentChannel,
                vlcPlayerWrapper.playbackSource,
                vlcPlayerWrapper.playbackState,
                musicPlaybackCoordinator.nowPlayingArtworkUrl,
            ) { channel, source, state, songCover -> widgetArtworkUrl(channel, source, state, songCover) }
                .distinctUntilChanged()
                .collectLatest { url ->
                    // ponytail: a failed load shows the app icon until the picture changes; retry if that shows up.
                    com.adagiostream.android.widget.NowPlayingWidgetProvider.updateArtwork(this@AudioPlaybackService, null)
                    val bitmap = url?.let { loadWidgetArtwork(this@AudioPlaybackService, it) } ?: return@collectLatest
                    com.adagiostream.android.widget.NowPlayingWidgetProvider.updateArtwork(this@AudioPlaybackService, bitmap)
                }
        }

        vlcPlayerWrapper.onHalt = ::onPlayerHalted
        carConnection.attach(::onCarChecked)
    }

    /**
     * Media3 drops the foreground 10 min after a pause; a radio buffer may need 15 (beads_adagio-6ir).
     * Android 16 does the same by itself, whatever we ask for: the buffer then stops growing (spec E9).
     */
    @OptIn(UnstableApi::class)
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) =
        super.onUpdateNotification(session, startInForegroundRequired || vlcPlayerWrapper.needsForegroundWhilePaused)

    /** The last-played record for everything but radio. A book or episode is in it once it is heard (parity-t68.14). */
    internal suspend fun recordOnDemand() {
        var recorded: Any? = null // the queue, or the book's record: whatever else played since replaced it
        combine(
            vlcPlayerWrapper.playbackSource,
            vlcPlayerWrapper.playbackState,
        ) { source, state -> source to state }
            .distinctUntilChanged { (oldSource, oldState), (newSource, newState) ->
                oldSource === newSource && oldState::class == newState::class
            }
            .collect { (source, _) ->
                when (source) {
                    is PlaybackSource.Library -> if (source.queue !== recorded) {
                        recorded = source.queue
                        saveLibraryLastPlayed(source)
                    } else {
                        persistenceService.saveLastPlayedPosition(source.index, vlcPlayerWrapper.currentPositionMs())
                    }
                    is PlaybackSource.Audiobook -> {
                        val entry = source.episodeId?.let { LastPlayed.PodcastEpisode(source.libraryItemId, it, source.accountId) }
                            ?: LastPlayed.Audiobook(source.libraryItemId, source.accountId)
                        if (entry != recorded && vlcPlayerWrapper.playbackState.value is PlaybackState.Playing) {
                            recorded = entry
                            persistenceService.saveLastPlayed(entry)
                        }
                    }
                    else -> recorded = null
                }
            }
    }

    /** Android Auto has opened this app since it connected. Being in a car isn't enough: another app may play there. */
    private var isOpenInCar = false
    private var carResumeJob: Job? = null

    /** Play requests that haven't started anything yet, with who asked. Cancelling one answers it with nothing. */
    private val playRequests = mutableMapOf<Job, MediaSession.ControllerInfo>()

    private fun giveUpPlayRequests(isFrom: (MediaSession.ControllerInfo) -> Boolean = { true }) =
        playRequests.filterValues(isFrom).keys.forEach { it.cancel() }

    private val isInCar get() = carConnection.isConnected || isOpenInCar

    /**
     * Plays what the On Reconnect setting says, once per connection (parity-t68.14). Off by default: not
     * resuming by itself is a driver-safety decision (iOS ADR 0003).
     */
    private fun resumeInCar() {
        if (!isOpenInCar || !carConnection.tryResume()) return
        val askedAtMs = SystemClock.elapsedRealtime()
        carResumeJob = serviceScope.launch {
            try {
                // Soon or not at all: not minutes into the drive, with a provider that doesn't answer (wkco).
                withTimeout(PLAY_REQUEST_LIMIT_MS) { resumeInCarNow(askedAtMs) }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e // a pause, or the car left
                DebugLogger.log("Car resume failed: ${e::class.simpleName}", AUTO)
            }
        }
    }

    /** Waits only for what the target needs: a book or music doesn't wait for the channels. */
    private suspend fun resumeInCarNow(askedAtMs: Long) {
        val settings = persistenceService.loadSettings()
        if (settings.carResume == CarResume.OFF && settings.startupStreamID == null) return
        val target = carTarget(settings)
        // The timeout's clock stops in deep sleep.
        if (SystemClock.elapsedRealtime() - askedAtMs >= PLAY_REQUEST_LIMIT_MS) return
        val isInCall = getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL
        val plays = shouldResumeInCar(
            settings.carResume,
            isStartup = target.isStartup,
            targetExists = target.plan != ResumptionPolicy.Plan.NothingToResume,
            somethingLoaded = isSomethingLoaded(),
            isInCall = isInCall,
        )
        DebugLogger.log("Car resume (${settings.carResume}): plays=$plays, ${target.plan::class.simpleName}, inCall=$isInCall", AUTO)
        if (plays) start(target)
    }

    /** What to start, and how: see [start]. */
    private class Target(val plan: ResumptionPolicy.Plan, val isStartup: Boolean = false, val keepsList: Boolean = true)

    /**
     * What plays in the car, by itself or when the driver presses Play: the startup station, then what the setting
     * says. A missing or hidden station is no target (parity-t68.14).
     */
    private suspend fun carTarget(settings: AppSettings): Target {
        settings.startupStreamID?.let { id ->
            awaitChannels { savedChannel(id, accountManager.visibleChannels, accountManager::channelId) != null }
            savedChannel(id, accountManager.visibleChannels, accountManager::channelId)?.let {
                return Target(ResumptionPolicy.Plan.ResumeChannel(it), isStartup = true)
            }
        }
        return when (settings.carResume) {
            CarResume.OFF -> Target(ResumptionPolicy.Plan.NothingToResume)
            CarResume.LAST_PLAYED -> lastPlayedTarget(hiddenToo = false)
            CarResume.SPECIFIC_STATION -> {
                val station = settings.carResumeStation?.let { LastPlayed.Channel(it.id) }
                fun plan() = resumptionPlan(station, accountManager.visibleChannels)
                awaitChannels { plan() != ResumptionPolicy.Plan.NothingToResume }
                Target(plan(), keepsList = false)
            }
        }
    }

    /** The process may have started just now (beads_adagio-qz9), so this waits for what the record needs. */
    private suspend fun lastPlayedTarget(hiddenToo: Boolean): Target {
        val lastPlayed = persistenceService.loadLastPlayed()
        fun find() = resumptionPlan(lastPlayed, if (hiddenToo) accountManager.allChannels else accountManager.visibleChannels)
        if (lastPlayed is LastPlayed.Channel) {
            customPlaylistManager.isLoaded.first { it }
            awaitChannels { find() != ResumptionPolicy.Plan.NothingToResume }
        } else if (lastPlayed != null) {
            accountManager.accounts.awaitLoaded()
        }
        return Target(find())
    }

    /**
     * Starts what nobody tapped, so maybe with the app in the background, where Android can refuse the foreground
     * service. Without it there is no notification, so only the car has controls; and Android 15 refuses audio
     * focus too. Either way nothing may be left loaded: it would be silent, and in the way of the next play.
     */
    private suspend fun start(target: Target): List<MediaItem> {
        if (target.plan == ResumptionPolicy.Plan.NothingToResume) return emptyList()
        // Nobody chose it: not now, and not after the call either (u3ey, beads_adagio-461t).
        if (getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL) return emptyList()
        try {
            val hasNotification = startInForeground()
            if (!hasNotification && !isInCar || !vlcPlayerWrapper.requestFocus()) {
                DebugLogger.log("Not starting: notification=$hasNotification, car=$isInCar", AUTO)
                return emptyList()
            }
            val startup = (target.plan as? ResumptionPolicy.Plan.ResumeChannel)?.channel?.takeIf { target.isStartup }
                ?: return resume(target.plan, target.keepsList)
            vlcPlayerWrapper.playStartupStation(startup, accountManager.listWithoutTap(startup))
            return listOf(buildPlayableItem(startup))
        } finally {
            if (vlcPlayerWrapper.playbackSource.value == null) {
                vlcPlayerWrapper.abandonFocus()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
        }
    }

    /** Or still to come: a book takes a while to open, and can wait for the listener's play. */
    private fun isSomethingLoaded() = vlcPlayerWrapper.playbackSource.value != null ||
        vlcPlayerWrapper.currentChannel.value != null || audiobookPlaybackCoordinator.isOpening

    /** Waits until there is something in it, or the first load, which goes on to the guide, is over without. */
    private suspend fun StateFlow<List<*>>.awaitLoaded() {
        merge(filter { it.isNotEmpty() }.map { }, flow { emit(accountManager.awaitInitialLoad()) }).first()
    }

    /**
     * Until [found], or every account's channels are in: the first load is done, or some are and none is waiting on
     * its retry (beads_adagio-6xcy: a down account holds up only what may be its own).
     */
    private suspend fun awaitChannels(found: () -> Boolean) {
        if (found()) return
        val loaded = combine(accountManager.channels, accountManager.accountsRetrying) { channels, retrying ->
            channels.isNotEmpty() && (!retrying || found())
        }
        merge(loaded.filter { it }.map { }, flow { emit(accountManager.awaitInitialLoad()) }).first()
    }

    private fun audiobookshelfAccounts() =
        accountManager.accounts.value.filter { it.isEnabled && it.type is AccountType.Audiobookshelf }

    private fun resumptionPlan(lastPlayed: LastPlayed?, channels: List<Channel>) = ResumptionPolicy.resolve(
        lastPlayed = lastPlayed,
        channels = channels,
        hasSubsonicApi = resolveSubsonicApiNow() != null,
        audiobookshelfIds = audiobookshelfAccounts().map { it.id },
        channelId = accountManager::channelId, // fgnl: read before the migration, maybe
    )

    /**
     * Starts [plan]. Returns the item for the session, or nothing if it didn't start. [keepsList]: the station
     * is the last one, so next and previous keep the list it was tapped in, if this process still has it.
     */
    private suspend fun resume(plan: ResumptionPolicy.Plan, keepsList: Boolean = true): List<MediaItem> = when (plan) {
        is ResumptionPolicy.Plan.ResumeChannel -> {
            DebugLogger.log("Resuming channel: id=${plan.channel.id}", AUTO)
            if (!keepsList || vlcPlayerWrapper.channelList.value.none { it.id == plan.channel.id }) {
                vlcPlayerWrapper.setChannelList(accountManager.listWithoutTap(plan.channel))
            }
            vlcPlayerWrapper.notChosen { vlcPlayerWrapper.play(plan.channel) }
            listOf(buildPlayableItem(plan.channel))
        }
        is ResumptionPolicy.Plan.ResumeLibraryTrack -> {
            val track = plan.queue[plan.index]
            DebugLogger.log("Resuming library track: ${track.title} at ${plan.positionMs}ms", AUTO)
            vlcPlayerWrapper.notChosen {
                musicPlaybackCoordinator.playAlbum(
                    tracks = plan.queue,
                    startIndex = plan.index,
                    api = resolveSubsonicApiNow()!!, // the policy makes this plan only with one
                    albumTitle = plan.albumTitle,
                    startPositionMs = plan.positionMs,
                )
            }
            listOf(buildLibraryPlayableItem(track, plan.albumTitle))
        }
        is ResumptionPolicy.Plan.ResumeAudiobook -> {
            val account = audiobookshelfAccounts().first { it.id == plan.accountId }
            DebugLogger.log("Resuming ${if (plan.episodeId == null) "book" else "episode"} ${plan.itemId}", AUTO)
            // Not the launchers: those are for what the listener taps.
            if (audiobookPlaybackCoordinator.resumeUnasked(account, plan.itemId, plan.episodeId)) {
                listOf(MediaItem.Builder().setMediaId(plan.itemId).build())
            } else {
                emptyList()
            }
        }
        ResumptionPolicy.Plan.NothingToResume -> {
            DebugLogger.log("Nothing to resume", AUTO)
            emptyList()
        }
    }

    /**
     * Leaving the car stops everything, paused or not, as on iOS (parity-t68.25). A book or episode keeps its place:
     * its coordinator saves it before it stops, and a song's is saved here. Radio then plays live when the car is back (spec E14).
     */
    internal fun onCarChecked(left: Boolean) {
        if (left) {
            isOpenInCar = false // until Android Auto opens it again: another app may play there next time
            carResumeJob?.cancel()
            giveUpPlayRequests()
            DebugLogger.log("Android Auto disconnected, stopping", AUTO)
            (vlcPlayerWrapper.playbackSource.value as? PlaybackSource.Library)?.let { song ->
                val positionMs = vlcPlayerWrapper.currentPositionMs() // before the stop; the ticker's may be 10 s old
                serviceScope.launch { persistenceService.saveLastPlayedPosition(song.index, positionMs) }
            }
            audiobookPlaybackCoordinator.stop() // the place first; nothing if no book is open
            vlcPlayerWrapper.stop() // the coordinator stops only a book it has open; this stops the rest, a no-op after it
        }
        resumeInCar()
    }

    /** Paused or stopped: the listener doesn't want what still waits to start. */
    internal fun onPlayerHalted(outputGone: Boolean) {
        if (outputGone && isInCar) return // Bluetooth giving way to Android Auto
        carResumeJob?.cancel()
        giveUpPlayRequests()
    }

    @OptIn(UnstableApi::class)
    private fun buildSession() {
        DebugLogger.log("buildSession() - creating VLCSessionPlayer and MediaLibrarySession", AUTO)
        val sessionPlayer = VLCSessionPlayer(
            vlcPlayerWrapper,
            musicPlaybackCoordinator,
            accountManager,
            espnScoreService,
            audiobookPlaybackCoordinator,
        )

        this.sessionPlayer = sessionPlayer
        mediaLibrarySession?.release()
        mediaLibrarySession = MediaLibrarySession.Builder(this, sessionPlayer, LibraryCallback())
            .build()
        DebugLogger.log("buildSession() - session created", AUTO)

        // Use our pre-created "playback" channel + ID so Media3's MediaStyle notification
        // replaces the placeholder posted in onStartCommand (instead of racing on a different channel).
        setMediaNotificationProvider(
            PausedForegroundNotificationProvider(
                DefaultMediaNotificationProvider.Builder(this)
                    .setChannelId(NOTIFICATION_CHANNEL_ID)
                    .setChannelName(R.string.playback_channel_name)
                    .setNotificationId(NOTIFICATION_ID)
                    .build(),
                needsForeground = { vlcPlayerWrapper.needsForegroundWhilePaused },
                refresh = ::triggerNotificationUpdate,
            )
        )

        // Reactively update custom button icons: favorite/loved for radio, or
        // shuffle/repeat for library playback (baw.7.2 — buttons branch by source).
        customButtonJob?.cancel()
        customButtonJob = serviceScope.launch {
            combine(
                vlcPlayerWrapper.currentChannel,
                accountManager.channels,
                accountManager.trackMetadata,
                accountManager.lovedTracks,
                vlcPlayerWrapper.playbackSource,
            ) { current, channels, trackMeta, lovedTracks, source ->
                val isFav = current != null && channels.find { it.id == current.id }?.isFavorite == true
                val track = current?.let { trackMeta[it.name] }
                val isLoved = track?.let { t -> lovedTracks.any { it.artist == t.artist && it.title == t.title } }
                Triple(source, isFav, isLoved)
            }
                // Fold in shuffle/repeat/speed so the layout also refreshes when
                // any changes on its own — e.g. toggled from a controller other
                // than the one the layout is being drawn for (baw.13 MINOR-3: the
                // layout previously only updated on channel/track/source changes,
                // so non-tapping controllers could show a stale shuffle/repeat icon).
                .combine(
                    combine(
                        musicPlaybackCoordinator.shuffleEnabledFlow,
                        musicPlaybackCoordinator.repeatModeFlow,
                        audiobookPlaybackCoordinator.speedFlow,
                    ) { shuffle, repeat, speed -> Triple(shuffle, repeat, speed) }
                ) { sourceState, modeState -> sourceState to modeState }
                .combine(vlcPlayerWrapper.timeShiftStatus.map { it != null }) { (source, mode), shifted -> Triple(source, mode, shifted) }
                .distinctUntilChanged()
                .collect { (sourceState, modeState, isTimeShifted) ->
                    val (source, isFav, isLoved) = sourceState
                    val (shuffleEnabled, repeatMode, speed) = modeState
                    val buttons = when (source) {
                        is PlaybackSource.Audiobook -> buildAudiobookCustomButtons(speed)
                        is PlaybackSource.Library -> buildLibraryCustomButtons(shuffleEnabled, repeatMode)
                        else -> radioButtons(isFav, isLoved, isTimeShifted)
                    }
                    mediaLibrarySession?.connectedControllers?.forEach { controller ->
                        mediaLibrarySession?.setCustomLayout(controller, buttons)
                    }
                }
        }
    }

    /**
     * Custom button row for library (Navidrome) playback (baw.7.2) — shuffle
     * toggle + repeat-mode cycle, replacing the radio-only favorite/love row
     * (those act on [vlcPlayerWrapper.currentChannel], which is null for
     * on-demand tracks). Auto also natively exposes shuffle/repeat toggles via
     * the standard `COMMAND_SET_SHUFFLE_MODE`/`COMMAND_SET_REPEAT_MODE` player
     * commands (see [VLCSessionPlayer.availableCommands]); this row is a visible
     * shortcut to the same state, refreshed by [onCustomCommand] on tap.
     */
    @OptIn(UnstableApi::class)
    private fun buildLibraryCustomButtons(shuffleEnabled: Boolean, repeatMode: RepeatMode): List<CommandButton> {
        val repeatIcon = when (repeatMode) {
            RepeatMode.Off -> CommandButton.ICON_REPEAT_OFF
            RepeatMode.All -> CommandButton.ICON_REPEAT_ALL
            RepeatMode.One -> CommandButton.ICON_REPEAT_ONE
        }
        return listOf(
            CommandButton.Builder(if (shuffleEnabled) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
                .setDisplayName("Shuffle")
                .setSessionCommand(TOGGLE_SHUFFLE_COMMAND)
                .build(),
            CommandButton.Builder(repeatIcon)
                .setDisplayName("Repeat")
                .setSessionCommand(CYCLE_REPEAT_COMMAND)
                .build(),
        )
    }

    /**
     * Custom button row for audiobook playback (beads_adagio-59p.1.5): a
     * single speed-cycle button showing the active rate. Next/prev transport
     * buttons already exist natively and route to chapter skip via
     * [VLCSessionPlayer.handleSeek].
     */
    @OptIn(UnstableApi::class)
    private fun buildAudiobookCustomButtons(speed: Float): List<CommandButton> {
        val label = if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x"
        return listOf(
            CommandButton.Builder(CommandButton.ICON_PLAYBACK_SPEED)
                .setDisplayName("Speed $label")
                .setSessionCommand(CYCLE_SPEED_COMMAND)
                .build(),
        )
    }

    /**
     * Rebuilds and re-pushes the library custom layout for [controller] right
     * after a shuffle/repeat tap (baw.7.2) so the icon reflects the new state
     * immediately, without waiting for the next reactive [customButtonJob] tick.
     */
    @OptIn(UnstableApi::class)
    private fun refreshLibraryCustomLayout(controller: MediaSession.ControllerInfo) {
        val buttons = buildLibraryCustomButtons(musicPlaybackCoordinator.shuffleEnabled, musicPlaybackCoordinator.repeatMode)
        mediaLibrarySession?.setCustomLayout(controller, buttons)
    }

    @OptIn(UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DebugLogger.log("onStartCommand() - intent=${intent?.action}, flags=$flags, startId=$startId", AUTO)
        super.onStartCommand(intent, flags, startId)
        startInForeground() // refused if Android started it again by itself, from the background
        return START_STICKY
    }

    /** The notification [onStartCommand] put up for a play that found nothing: it would stay, idle (wkco). */
    private fun dropIdleNotification() {
        if (!isSomethingLoaded()) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    /** Puts up the notification. Returns false if Android refuses, from the background. */
    private fun startInForeground(): Boolean {
        val notificationBuilder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("AdagioStream")
            .setSmallIcon(R.mipmap.ic_launcher_foreground)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        // Attach the MediaSession token so the system Media Controls tile + lock-screen
        // surface can bind to us immediately, before Media3 posts its full notification.
        mediaLibrarySession?.let { session ->
            notificationBuilder.setStyle(MediaStyleNotificationHelper.MediaStyle(session))
        }
        return try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notificationBuilder.build(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
            DebugLogger.log("Foreground service started", AUTO)
            true
        } catch (e: IllegalStateException) {
            DebugLogger.log("Foreground refused: ${e.javaClass.simpleName}", AUTO)
            false
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        DebugLogger.log("onGetSession() - controller: pkg=${controllerInfo.packageName}, uid=${controllerInfo.uid}, hasSession=${mediaLibrarySession != null}", AUTO)
        return mediaLibrarySession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DebugLogger.log("onTaskRemoved()", AUTO)
        vlcPlayerWrapper.stop()
        stopSelf()
    }

    override fun onDestroy() {
        DebugLogger.log("onDestroy() - releasing session and cancelling scope", AUTO)
        carConnection.detach()
        vlcPlayerWrapper.onHalt = {} // the player outlives this service
        serviceScope.cancel()
        sessionPlayer?.stopWatching()
        mediaLibrarySession?.run {
            player.release()
            release()
        }
        mediaLibrarySession = null
        super.onDestroy()
    }

    /**
     * Root browse child count, computed the same way [onGetChildren]'s ROOT_ID
     * branch builds the list: Favorites (when there are any) + IPTV groups + custom
     * playlists + the Music node when a Subsonic account is
     * configured (baw.13 MINOR-5). Shared by every `notifyChildrenChanged(ROOT_ID, ...)`
     * call site so the reported count is never a stale/placeholder guess.
     */
    private fun currentRootChildCount(): Int {
        val hasSubsonic = accountManager.accounts.value.any { it.isEnabled && it.type is AccountType.Subsonic }
        val hasAudiobookshelf = accountManager.accounts.value.any { it.isEnabled && it.type is AccountType.Audiobookshelf }
        val favoritesRow = if (accountManager.favoriteChannels().isNotEmpty()) 1 else 0
        val playlistCount = customPlaylistManager.playlists.value.size
        val groupCount = accountManager.carGroups.value.size
        val count = favoritesRow + playlistCount + groupCount + (if (hasSubsonic) 1 else 0) +
            (if (hasAudiobookshelf) 1 else 0) + (if (hasPodcastLibrary()) 1 else 0) + (if (hasCarDownloads) 1 else 0)
        return count.coerceAtLeast(1) // an empty root shows its placeholder row
    }

    /**
     * Whether the "Podcasts" root node should appear: an enabled Audiobookshelf
     * account AND at least one KNOWN podcast library (beads_adagio-59p.2.4).
     * Library membership is only known after [prefetchPodcastLibraries] lands,
     * so the node materializes via the notifyChildrenChanged(ROOT_ID) that
     * prefetch fires — the same reactive appearance as the audiobook node.
     */
    private fun hasPodcastLibrary(): Boolean = (cachedPodcastLibraries?.isNotEmpty() == true)

    private fun channelListForContext(channel: Channel, fromFavorites: Boolean = false): List<Channel> {
        val result = channelListFor(
            channel,
            fromFavorites,
            accountManager.carGroups.value,
            accountManager.channels.value,
            customPlaylistManager.playlists.value,
            accountManager.favoriteChannels(),
        )
        DebugLogger.log("channelListForContext() - fromFavorites=$fromFavorites, channelId=${channel.id}, resultSize=${result.size}", AUTO)
        return result
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Playback",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Audio playback controls"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    @OptIn(UnstableApi::class)
    internal inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            DebugLogger.log("onConnect() - controller: pkg=${controller.packageName}, uid=${controller.uid}, pid=${controller.controllerVersion}", AUTO)
            // First, before anything is read or played: see mayConnect for who is let in.
            if (!mayConnect(controller, packageName)) {
                DebugLogger.log("onConnect() - refused ${controller.packageName}: not a car, system, navigation or Google media caller", AUTO)
                return MediaSession.ConnectionResult.reject()
            }

            if (session.isAutoCompanionController(controller)) {
                isOpenInCar = true
                resumeInCar() // the startup station too: only the car's, once per connection (beads_adagio-4he5)
            }
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                .buildUpon()
                .add(TOGGLE_FAVORITE_COMMAND)
                .add(SEEK_TO_LIVE_COMMAND)
                .add(TOGGLE_LOVED_TRACK_COMMAND)
                .add(TOGGLE_SHUFFLE_COMMAND)
                .add(CYCLE_REPEAT_COMMAND)
                .add(CYCLE_SPEED_COMMAND)
                .build()
            // Custom layout branches by playback source (baw.7.2): library
            // playback gets shuffle/repeat, audiobooks get speed, radio keeps
            // favorite/love.
            val customButtons = if (vlcPlayerWrapper.playbackSource.value is PlaybackSource.Audiobook) {
                buildAudiobookCustomButtons(audiobookPlaybackCoordinator.speed)
            } else if (vlcPlayerWrapper.playbackSource.value is PlaybackSource.Library) {
                buildLibraryCustomButtons(musicPlaybackCoordinator.shuffleEnabled, musicPlaybackCoordinator.repeatMode)
            } else {
                val channel = vlcPlayerWrapper.currentChannel.value
                val isFav = channel != null && accountManager.channels.value.find { it.id == channel.id }?.isFavorite == true
                val track = channel?.let { accountManager.trackMetadata.value[it.name] }
                val isLoved = track?.let { t -> accountManager.lovedTracks.value.any { it.artist == t.artist && it.title == t.title } }
                radioButtons(isFav, isLoved, isTimeShifted = vlcPlayerWrapper.timeShiftStatus.value != null)
            }
            DebugLogger.log("onConnect() - accepting connection with custom commands: TOGGLE_FAVORITE, SEEK_TO_LIVE, TOGGLE_LOVED_TRACK, TOGGLE_SHUFFLE, CYCLE_REPEAT", AUTO)
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setCustomLayout(customButtons)
                .build()
        }

        override fun onDisconnected(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ) {
            DebugLogger.log("onDisconnected() - controller: pkg=${controller.packageName}, uid=${controller.uid}", AUTO)
            giveUpPlayRequests { it == controller }
            super.onDisconnected(session, controller)
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            DebugLogger.log("onCustomCommand() - command=${customCommand.customAction}, from=${controller.packageName}", AUTO)
            if (customCommand.customAction == TOGGLE_FAVORITE_COMMAND.customAction) {
                val channel = vlcPlayerWrapper.currentChannel.value
                if (channel != null) {
                    serviceScope.launch {
                        accountManager.toggleFavorite(channel)
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == SEEK_TO_LIVE_COMMAND.customAction) {
                vlcPlayerWrapper.seekToLive()
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == TOGGLE_LOVED_TRACK_COMMAND.customAction) {
                val channel = vlcPlayerWrapper.currentChannel.value
                if (channel != null) {
                    val track = accountManager.trackMetadata.value[channel.name]
                    if (track != null) {
                        serviceScope.launch {
                            accountManager.toggleLovedTrack(track, channel.name)
                        }
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            // Library-mode custom buttons (baw.7.2) — no-op outside library playback,
            // mirroring the currentChannel == null guards above for the radio buttons.
            if (customCommand.customAction == TOGGLE_SHUFFLE_COMMAND.customAction) {
                if (vlcPlayerWrapper.playbackSource.value is PlaybackSource.Library) {
                    musicPlaybackCoordinator.setShuffle(!musicPlaybackCoordinator.shuffleEnabled)
                    refreshLibraryCustomLayout(controller)
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == CYCLE_REPEAT_COMMAND.customAction) {
                if (vlcPlayerWrapper.playbackSource.value is PlaybackSource.Library) {
                    musicPlaybackCoordinator.setRepeatMode(musicPlaybackCoordinator.repeatMode.next)
                    refreshLibraryCustomLayout(controller)
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            // Audiobook speed cycle (beads_adagio-59p.1.5) — no-op outside
            // audiobook playback, mirroring the library-button guards above.
            if (customCommand.customAction == CYCLE_SPEED_COMMAND.customAction) {
                if (vlcPlayerWrapper.playbackSource.value is PlaybackSource.Audiobook) {
                    audiobookPlaybackCoordinator.cycleSpeed()
                    mediaLibrarySession?.setCustomLayout(
                        controller,
                        buildAudiobookCustomButtons(audiobookPlaybackCoordinator.speed),
                    )
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> {
            DebugLogger.log("onAddMediaItems() - ${mediaItems.size} item(s) from ${controller.packageName}", AUTO)
            mediaItems.forEach { DebugLogger.log("  mediaId=${browseIdForLog(it.mediaId)}, uri=${UrlSanitizer.address(it.localConfiguration?.uri?.toString())}", AUTO) }

            val future = SettableFuture.create<List<MediaItem>>()
            var answer = mediaItems // until something is found
            val job = serviceScope.launch {
                try {
                    answer = playTaps(mediaItems)
                } catch (e: CancellationException) {
                    DebugLogger.log("onAddMediaItems() - given up", AUTO)
                    throw e
                } catch (e: Exception) {
                    DebugLogger.log("onAddMediaItems() - nothing played: ${e::class.simpleName}", AUTO)
                }
            }
            // baw.14: answered however this ends. An item answered as asked started nothing here: nothing was found,
            // or a launcher opens it. Media3 plays inside this call, and a play must not resume what was paused.
            job.invokeOnCompletion {
                sessionPlayer?.ignoresPlay = answer.zip(mediaItems).all { (out, asked) -> out === asked }
                try {
                    future.set(answer)
                } finally { // only for an Error: Guava catches a listener's exceptions
                    sessionPlayer?.ignoresPlay = false
                }
            }
            return future
        }

        override fun onPlaybackResumption(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            DebugLogger.log("onPlaybackResumption() - from ${controller.packageName}, forPlayback=$isForPlayback", AUTO)
            // Only what to show, such as after a reboot: the phone never starts by itself (wkco).
            // ponytail: shows no item; build the last played's item without starting it if System UI should show one.
            if (!isForPlayback) {
                dropIdleNotification()
                return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
            }
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val askedAtMs = SystemClock.elapsedRealtime()
            var answer = MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L)
            val job = serviceScope.launch {
                try {
                    withTimeout(PLAY_REQUEST_LIMIT_MS) {
                        if (audiobookPlaybackCoordinator.isHolding) return@withTimeout vlcPlayerWrapper.resume() // opens the held book
                        // baw.10: route on WHAT was last playing, not channels only — a
                        // paused library track must resume itself, not the last radio station.
                        val target = if (session.isAutoCompanionController(controller)) {
                            carTarget(persistenceService.loadSettings()).takeIf { it.plan != ResumptionPolicy.Plan.NothingToResume }
                        } else {
                            null
                        } ?: lastPlayedTarget(hiddenToo = true)
                        // By the car resume, or by the user while this waited. The timeout's clock stops in deep sleep.
                        if (isSomethingLoaded() || SystemClock.elapsedRealtime() - askedAtMs >= PLAY_REQUEST_LIMIT_MS) return@withTimeout
                        val items = start(target)
                        val startPositionMs = (target.plan as? ResumptionPolicy.Plan.ResumeLibraryTrack)?.positionMs ?: 0L
                        answer = MediaSession.MediaItemsWithStartPosition(items, 0, startPositionMs)
                    }
                } catch (e: Exception) {
                    DebugLogger.log("onPlaybackResumption() - nothing started: ${e::class.simpleName}", AUTO)
                }
            }
            playRequests[job] = controller
            // baw.14: an unset SettableFuture hangs the requesting controller
            // (lock screen / BT / Auto) forever — however this ends, it is answered.
            job.invokeOnCompletion {
                playRequests -= job
                if (answer.mediaItems.isEmpty()) dropIdleNotification()
                sessionPlayer?.ignoresPlay = answer.mediaItems.isEmpty()
                try {
                    future.set(answer) // Media3 plays inside this call
                } finally { // only for an Error: Guava catches a listener's exceptions
                    sessionPlayer?.ignoresPlay = false
                }
            }
            return future
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            DebugLogger.log("onGetLibraryRoot() - browser: pkg=${browser.packageName}, uid=${browser.uid}, recent=${params?.isRecent}, offline=${params?.isOffline}, suggested=${params?.isSuggested}", AUTO)
            val root = MediaItem.Builder()
                .setMediaId(ROOT_ID)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                        .setTitle("AdagioStream")
                        .build()
                )
                .build()
            DebugLogger.log("onGetLibraryRoot() - returning root=$ROOT_ID", AUTO)
            return Futures.immediateFuture(LibraryResult.ofItem(root, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            DebugLogger.log("onGetChildren() - parentId=${browseIdForLog(parentId)}, page=$page, pageSize=$pageSize, browser=${browser.packageName}", AUTO)

            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            serviceScope.launch {
                // Wait for initial channel load so browse tree isn't empty
                accountManager.awaitInitialLoad()

                val groups = accountManager.carGroups.value
                val channels = accountManager.channels.value
                val favorites = accountManager.favoriteChannels()
                DebugLogger.log("onGetChildren() - ${groups.size} groups, ${channels.size} channels, ${favorites.size} favorites", AUTO)

                val lovedTracks = accountManager.lovedTracks.value

                val items: List<MediaItem> = when (parentId) {
                    ROOT_ID -> {
                        // Root sectioning (baw.7.1, iOS parity): "Channels" (streaming)
                        // and "Music" are built as separate sections, then ordered by
                        // the user's AutoSourceOrder setting. Re-check the Subsonic
                        // account snapshot here (not the subsonicApi field) so the root
                        // list is correct even if the reactive watcher hasn't fired yet.
                        val hasSubsonic = accountManager.accounts.value.any { acct ->
                            acct.isEnabled && acct.type is AccountType.Subsonic
                        }
                        val hasAudiobookshelf = accountManager.accounts.value.any { acct ->
                            acct.isEnabled && acct.type is AccountType.Audiobookshelf
                        }
                        val musicItems = if (hasSubsonic) {
                            listOf(MusicAutoMediaMapper.musicRootItem())
                        } else {
                            emptyList()
                        }
                        // "Audiobooks" rides in the media section next to Music
                        // (beads_adagio-59p.1.7). "Podcasts" follows it, but only
                        // once a podcast library is known (beads_adagio-59p.2.4).
                        val mediaItems = musicItems +
                            (if (hasAudiobookshelf) listOf(AudiobookAutoMediaMapper.audiobooksRootItem()) else emptyList()) +
                            (if (hasPodcastLibrary()) listOf(PodcastAutoMediaMapper.podcastsRootItem()) else emptyList())

                        // parity-c9i, as CarPlay buildRootSections: Favorites only when there are any, then the
                        // groups (real groups, same-name playlist channels in), then every playlist, empty ones too.
                        val channelItems = mutableListOf<MediaItem>()
                        if (favorites.isNotEmpty()) {
                            channelItems.add(buildBrowsableItem(FAVORITES_ID, "Favorites", "${favorites.size} channels"))
                        }
                        // Loved Songs intentionally excluded from AA browse tree —
                        // it's a reference list, not playable channels.
                        channelItems.addAll(groups.map {
                            buildBrowsableItem(
                                it.name,
                                it.name,
                                "${it.channels.size} channels",
                            )
                        })
                        customPlaylistManager.playlists.value.forEach { playlist ->
                            channelItems.add(
                                buildBrowsableItem(
                                    "$CUSTOM_PLAYLIST_PREFIX${playlist.id}",
                                    playlist.name,
                                    "${playlist.groups.sumOf { it.entries.size }} channels",
                                )
                            )
                        }

                        val order = if (hasSubsonic) {
                            persistenceService.loadSettings().autoSourceOrder
                        } else {
                            AutoSourceOrder.STREAMING_FIRST
                        }
                        val accountsProblem = accountManager.storedAccountsProblem()
                        // Last, from the phone's database: there offline from a cold start too (beads_adagio-97s8).
                        val downloads = if (carDownloads().isNotEmpty()) listOf(AudiobookAutoMediaMapper.downloadsRootItem()) else emptyList()
                        if (channelItems.isEmpty() && mediaItems.isEmpty() && downloads.isEmpty()) {
                            // CarPlay's rootPlaceholderState, not an ordinary empty list (beads_adagio-4gk, parity-c9i).
                            val noAccounts = accountManager.accounts.value.isEmpty()
                            listOf(
                                when {
                                    noAccounts && accountsProblem != null -> messageItem("Can't read your accounts", "Open Adagio Stream on your phone")
                                    noAccounts -> messageItem("No Channels", "Add an account on your phone")
                                    accountManager.isLoading.value -> messageItem("Loading channels\u2026")
                                    accountManager.loadError.value != null -> messageItem("Couldn't load channels", "Check your connection")
                                    else -> messageItem("No Channels Available")
                                }
                            )
                        } else if (order == AutoSourceOrder.MUSIC_FIRST) {
                            mediaItems + downloads + channelItems
                        } else {
                            channelItems + mediaItems + downloads
                        }
                    }
                    DOWNLOADS_ID -> {
                        val covers = audiobookDownloadManager.observeCovers().first()
                        AudiobookAutoMediaMapper.downloadItems(
                            carDownloads(),
                            storageAccountLabels(accountManager.knownAccounts.value),
                        ) { accountId, itemId -> covers[accountId to itemId]?.let(CoverProvider::uriFor) }
                    }
                    FAVORITES_ID -> {
                        favorites.forEach { DebugLogger.log("  Favorite: id=${it.id}", AUTO) }
                        favorites.map { buildPlayableItem(it, mediaId = "$FAVORITE_ITEM_PREFIX${it.id}") }
                    }
                    LOVED_SONGS_ID -> lovedTracks.map { track ->
                        MediaItem.Builder()
                            .setMediaId("loved_${track.artist}_${track.title}")
                            .setMediaMetadata(
                                MediaMetadata.Builder()
                                    .setTitle(track.title)
                                    .setArtist(track.artist)
                                    .setSubtitle("${track.artist} \u2013 ${track.channelName}")
                                    .setIsPlayable(false)
                                    .setIsBrowsable(false)
                                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                                    .apply { track.albumArtURL?.let { setArtworkUri(CoverProvider.uriFor(it)) } }
                                    .build()
                            )
                            .build()
                    }
                    else -> when {
                        // ---- Music browse tree (baw.7.1) — all music_* IDs are handled
                        // here so they never fall through to the IPTV group-name lookup.
                        MusicAutoMediaMapper.isMusicId(parentId) ->
                            handleMusicChildren(parentId)

                        // ---- Audiobook browse tree (beads_adagio-59p.1.7) — all
                        // audiobooks* IDs are handled here so they never fall
                        // through to the IPTV group-name lookup.
                        AudiobookAutoMediaMapper.isAudiobookId(parentId) ->
                            handleAudiobookChildren(parentId)

                        // ---- Podcast browse tree (beads_adagio-59p.2.4) — all
                        // podcasts* IDs handled here, never falling through to
                        // the IPTV group-name lookup.
                        PodcastAutoMediaMapper.isPodcastId(parentId) ->
                            handlePodcastChildren(parentId)

                        parentId.startsWith(CUSTOM_PLAYLIST_PREFIX) -> {
                            val playlistId = parentId.removePrefix(CUSTOM_PLAYLIST_PREFIX)
                            val playlist = customPlaylistManager.playlists.value.find { it.id == playlistId }
                            if (playlist != null && playlist.groups.size == 1) {
                                // Single group: show entries directly
                                val group = playlist.groups.first()
                                group.entries.map { buildPlayableItem(it.asChannel(group.name)) }
                            } else {
                                playlist?.groups?.filter { it.entries.isNotEmpty() }?.map { group ->
                                    buildBrowsableItem(
                                        "$CUSTOM_GROUP_PREFIX${group.id}",
                                        group.name,
                                        "${group.entries.size} channels",
                                    )
                                } ?: emptyList()
                            }
                        }
                        parentId.startsWith(CUSTOM_GROUP_PREFIX) -> {
                            val groupId = parentId.removePrefix(CUSTOM_GROUP_PREFIX)
                            customPlaylistManager.playlists.value
                                .flatMap { it.groups }
                                .find { it.id == groupId }
                                ?.let { group ->
                                    group.entries.map { buildPlayableItem(it.asChannel(group.name)) }
                                }
                                ?: emptyList()
                        }
                        else -> {
                            groups.find { it.name == parentId }
                                ?.channels
                                ?.map { buildPlayableItem(it) }
                                ?: emptyList()
                        }
                    }
                }

                DebugLogger.log("onGetChildren() - returning ${items.size} items for parentId=${browseIdForLog(parentId)}", AUTO)
                future.set(LibraryResult.ofItemList(ImmutableList.copyOf(items), params))
            }
            return future
        }

        /**
         * Media3's default looks the list up with onGetItem, which this service doesn't have, so it refused
         * every subscription and no notifyChildrenChanged reached the car (beads_adagio-aoq).
         */
        override fun onSubscribe(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = Futures.immediateFuture(LibraryResult.ofVoid())

        /** beads_adagio-mo8z: what the phone's search finds: provider channels of groups that aren't hidden, and the user's own playlists. */
        private fun searchableChannels(): List<Channel> {
            val customChannels = customPlaylistManager.playlists.value
                .flatMap { playlist ->
                    playlist.groups.flatMap { group -> group.entries.map { it.asChannel(group.name) } }
                }
            return accountManager.channels.value.filter { accountManager.isGroupEnabled(it.group) } + customChannels
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            DebugLogger.log("onSearch() - query length=${query.length} from ${browser.packageName}", AUTO)
            val results = searchableChannels()
                .filter { it.name.contains(query, ignoreCase = true) }
                .map { buildPlayableItem(it) }

            DebugLogger.log("onSearch() - ${results.size} results", AUTO)
            mediaLibrarySession?.notifySearchResultChanged(
                browser, query, results.size, params
            )
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            DebugLogger.log("onGetSearchResult() - query length=${query.length}, page=$page, pageSize=$pageSize from ${browser.packageName}", AUTO)
            val results = searchableChannels()
                .filter { it.name.contains(query, ignoreCase = true) }
                .map { buildPlayableItem(it) }

            DebugLogger.log("onGetSearchResult() - returning ${results.size} results", AUTO)
            return Futures.immediateFuture(
                LibraryResult.ofItemList(ImmutableList.copyOf(results), params)
            )
        }
    }

    // =========================================================================
    // Music browse helpers (baw.7.1)
    // =========================================================================

    /**
     * Routes a music_* [parentId] to the appropriate cache-backed children list.
     *
     * **No blocking network calls here.** All data comes from the Room cache
     * ([musicLibraryRepository]) or the in-memory playlist cache ([cachedMusicPlaylists]).
     * If the cache is empty, a valid empty list is returned — Auto will show an
     * empty section rather than an ANR or crash. When background fetches complete
     * they call [MediaLibrarySession.notifyChildrenChanged] to trigger a refresh.
     */
    private suspend fun handleMusicChildren(parentId: String): List<MediaItem> {
        DebugLogger.log("handleMusicChildren() parentId=${browseIdForLog(parentId)}", AUTO)
        return when {
            parentId == MusicAutoMediaMapper.MUSIC_ROOT_ID ->
                MusicAutoMediaMapper.musicRootChildren()

            parentId == MusicAutoMediaMapper.MUSIC_ARTISTS_ID -> {
                val artists = musicLibraryRepository.cachedArtists()
                DebugLogger.log("handleMusicChildren() ARTISTS: ${artists.size} cached", AUTO)
                MusicAutoMediaMapper.artistsItems(artists, ::coverArtUri)
            }

            parentId == MusicAutoMediaMapper.MUSIC_ALBUMS_ID -> {
                DebugLogger.log("handleMusicChildren() ALBUMS: ${cachedMusicAlbums.size} cached", AUTO)
                MusicAutoMediaMapper.albumsItems(cachedMusicAlbums.toList(), ::coverArtUri)
            }

            parentId == MusicAutoMediaMapper.MUSIC_SONGS_ID -> {
                DebugLogger.log("handleMusicChildren() SONGS: ${cachedRandomSongs.size} cached", AUTO)
                MusicAutoMediaMapper.tracksItems(cachedRandomSongs.toList(), parentId, ::coverArtUri)
            }

            parentId == MusicAutoMediaMapper.MUSIC_PLAYLISTS_ID -> {
                DebugLogger.log("handleMusicChildren() PLAYLISTS: ${cachedMusicPlaylists.size} cached", AUTO)
                MusicAutoMediaMapper.playlistsItems(cachedMusicPlaylists.toList(), ::coverArtUri)
            }

            parentId.startsWith(MusicAutoMediaMapper.MUSIC_ARTIST_PREFIX) -> {
                val artistId = MusicAutoMediaMapper.artistIdFrom(parentId)
                val albums = musicLibraryRepository.cachedAlbumsForArtist(artistId)
                DebugLogger.log("handleMusicChildren() ARTIST=$artistId: ${albums.size} albums cached", AUTO)
                MusicAutoMediaMapper.albumsItems(albums, ::coverArtUri)
            }

            parentId.startsWith(MusicAutoMediaMapper.MUSIC_ALBUM_PREFIX) -> {
                val albumId = MusicAutoMediaMapper.albumIdFrom(parentId)
                val tracks = musicLibraryRepository.cachedTracksForAlbum(albumId)
                DebugLogger.log("handleMusicChildren() ALBUM=$albumId: ${tracks.size} tracks cached", AUTO)
                MusicAutoMediaMapper.tracksItems(tracks, parentId, ::coverArtUri)
            }

            parentId.startsWith(MusicAutoMediaMapper.MUSIC_PLAYLIST_PREFIX) -> {
                val playlistId = MusicAutoMediaMapper.playlistIdFrom(parentId)
                val cached = cachedMusicPlaylistTracks[playlistId]
                DebugLogger.log("handleMusicChildren() PLAYLIST=$playlistId: ${cached?.size ?: "uncached"}", AUTO)
                if (cached != null) {
                    MusicAutoMediaMapper.tracksItems(cached, parentId, ::coverArtUri)
                } else {
                    // Cache miss: fire background fetch and return empty now
                    val api = subsonicApi
                    if (api != null) {
                        serviceScope.launch {
                            try {
                                val (_, tracks) = api.getPlaylist(playlistId)
                                cachedMusicPlaylistTracks[playlistId] = tracks
                                val controllers = mediaLibrarySession?.connectedControllers ?: emptyList()
                                controllers.forEach { controller ->
                                    mediaLibrarySession?.notifyChildrenChanged(
                                        controller, parentId, tracks.size, null,
                                    )
                                }
                            } catch (e: Exception) {
                                DebugLogger.log("Music playlist track fetch failed [$playlistId]: ${e.javaClass.simpleName}", AUTO)
                            }
                        }
                    }
                    emptyList()
                }
            }

            else -> emptyList()
        }
    }

    /**
     * Plays the tapped [mediaItems] and answers each with what it found, or itself when nothing was found.
     * A book or episode is answered as asked too: its launcher opens it, not the play Media3 sends after.
     */
    private suspend fun playTaps(mediaItems: List<MediaItem>): List<MediaItem> {
        // Music library track tap (baw.7.1) — always a single tapped item;
        // routed separately from the IPTV channel-resolution path below since
        // the queue comes from musicPlaybackCoordinator, not vlcPlayerWrapper directly.
        val tappedItem = mediaItems.singleOrNull()

        // Audiobook tap (beads_adagio-59p.1.7): resume via the shared
        // AudiobookPlaybackLauncher path — same as the detail screen's
        // Resume button (resumeOverride null so the server position wins).
        // The launch is fire-and-forget: VLCSessionPlayer rebuilds the
        // session state from PlaybackSource.Audiobook once the coordinator
        // opens the session, so the returned item is only the tap echo.
        if (tappedItem != null && tappedItem.mediaId.startsWith(AudiobookAutoMediaMapper.AUDIOBOOK_BOOK_PREFIX)) {
            val bookId = AudiobookAutoMediaMapper.bookIdFrom(tappedItem.mediaId)
            // The account the row was browsed from (beads_adagio-wrmk, CarPlay parity).
            val account = AudiobookAutoMediaMapper.accountFor(AudiobookAutoMediaMapper.accountIdFrom(tappedItem.mediaId), accountManager.accounts.value)
            if (account != null) {
                audiobookPlaybackLauncher.play(account, bookId, null, null) // the coordinator handles its errors
            } else {
                tellCarAccountGone("book")
            }
            return mediaItems
        }

        // Podcast episode tap (beads_adagio-59p.2.4): play via the shared
        // PodcastPlaybackLauncher, building the show's playback context from
        // the episode list we already fetched to render this node — so the
        // car gets the exact whole-show auto-play-next the phone gets. The
        // media id carries BOTH show and episode id.
        if (tappedItem != null && tappedItem.mediaId.startsWith(PodcastAutoMediaMapper.PODCAST_EPISODE_PREFIX)) {
            val (showId, episodeId) = PodcastAutoMediaMapper.episodeIdsFrom(tappedItem.mediaId)
            val account = AudiobookAutoMediaMapper.accountFor(PodcastAutoMediaMapper.accountIdFrom(tappedItem.mediaId), accountManager.accounts.value)
            if (account != null) {
                // Cached episodes were populated when the episode-list
                // node was browsed; a null context lets the coordinator
                // fetch the show itself (its own fetchPodcastContext) so
                // a cold tap still auto-plays-next.
                val context = cachedPodcastEpisodes[showId]?.let { episodes ->
                    PodcastPlaybackContext(
                        libraryItemId = showId,
                        showTitle = cachedPodcastShows.values.flatten().firstOrNull { it.id == showId }?.title,
                        episodes = episodes,
                        order = persistenceService.loadSettings().podcastEpisodeSortOrder,
                    )
                }
                podcastPlaybackLauncher.play(account, showId, episodeId, context, null) // the coordinator handles its errors
            } else {
                tellCarAccountGone("episode")
            }
            return mediaItems
        }

        if (tappedItem != null && tappedItem.mediaId.startsWith(MusicAutoMediaMapper.MUSIC_TRACK_PREFIX)) {
            return listOf(handleMusicTrackTap(tappedItem))
        }

        // Wait for channels to load before resolving media items
        accountManager.awaitInitialLoad()
        val allChannels = accountManager.channels.value
        DebugLogger.log("  Channel pool: ${allChannels.size} channels loaded", AUTO)
        val customChannels = customPlaylistManager.playlists.value
            .flatMap { playlist ->
                playlist.groups.flatMap { group -> group.entries.map { it.asChannel(group.name) } }
            }
        val allSearchable = allChannels + customChannels
        return mediaItems.map { item ->
            val channel = requestedChannel(item.mediaId, allSearchable, accountManager::channelId)
            if (channel != null) {
                DebugLogger.log("  Resolved channel: id=${channel.id}", AUTO)
                val fromFavorites = item.mediaId.startsWith(FAVORITE_ITEM_PREFIX)
                vlcPlayerWrapper.setChannelList(channelListForContext(channel, fromFavorites))
                vlcPlayerWrapper.play(channel)
                val subtitle = channelSubtitle(channel)
                item.buildUpon()
                    .setUri(channel.streamURL)
                    .setMediaMetadata(
                        MediaMetadata.Builder()
                            .setTitle(channel.name)
                            .setStation(channel.name)
                            .setArtist(subtitle)
                            .setSubtitle(subtitle)
                            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)
                            .setIsPlayable(true)
                            .apply { channel.logoURL?.let { setArtworkUri(CoverProvider.uriFor(it)) } }
                            .build()
                    )
                    .build()
            } else {
                DebugLogger.log("  WARN: No channel found for mediaId=${browseIdForLog(item.mediaId)}", AUTO)
                item
            }
        }
    }

    /**
     * Resolves and plays a tapped `music_track_*` [item] (baw.7.1 — "tapping a
     * track sets the queue from its context and plays", iOS parity). The queue
     * is the list the item's id says it was shown in (album / playlist / the
     * Songs root). Falls back to a single-track queue when that list is gone.
     */
    private suspend fun handleMusicTrackTap(item: MediaItem): MediaItem {
        val trackId = MusicAutoMediaMapper.trackIdFrom(item.mediaId)
        val listId = MusicAutoMediaMapper.trackListIdFrom(item.mediaId)
        DebugLogger.log("handleMusicTrackTap() trackId=$trackId, listId=$listId", AUTO)

        val (contextTracks, albumTitle) = when {
            listId?.startsWith(MusicAutoMediaMapper.MUSIC_ALBUM_PREFIX) == true -> {
                val albumId = MusicAutoMediaMapper.albumIdFrom(listId)
                musicLibraryRepository.cachedTracksForAlbum(albumId) to
                    musicLibraryRepository.cachedAlbum(albumId)?.title
            }
            listId?.startsWith(MusicAutoMediaMapper.MUSIC_PLAYLIST_PREFIX) == true -> {
                val playlistId = MusicAutoMediaMapper.playlistIdFrom(listId)
                (cachedMusicPlaylistTracks[playlistId] ?: emptyList()) to
                    cachedMusicPlaylists.find { it.id == playlistId }?.name
            }
            listId == MusicAutoMediaMapper.MUSIC_SONGS_ID ->
                cachedRandomSongs.toList() to "Songs"
            else -> emptyList<Track>() to null
        }

        // The list may have changed since it was shown. Index 0 would silently play
        // the wrong track, so fall through to a single-track queue (baw.13 MAJOR-1).
        val contextIndex = MusicAutoMediaMapper.trackIndexInContext(contextTracks, trackId)
        val (queueTracks, startIndex, resolvedAlbumTitle) = if (contextIndex != null) {
            Triple(contextTracks, contextIndex, albumTitle)
        } else {
            val fallback = musicLibraryRepository.cachedTrack(trackId)?.let { listOf(it) } ?: emptyList()
            Triple(fallback, 0, null as String?)
        }
        val api = resolveSubsonicApiNow()
        if (api == null || queueTracks.isEmpty()) {
            DebugLogger.log("handleMusicTrackTap() WARN: no Subsonic api or empty queue for trackId=$trackId", AUTO)
            return item
        }
        musicPlaybackCoordinator.playAlbum(queueTracks, startIndex, api, resolvedAlbumTitle)

        val track = queueTracks.getOrNull(startIndex)
        return item.buildUpon()
            .setUri(api.streamUrl(trackId)?.toString())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track?.title)
                    .setArtist(track?.artist)
                    .setAlbumTitle(resolvedAlbumTitle)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                    .setIsPlayable(true)
                    .apply { track?.coverArt?.let { covId -> coverArtUri(covId)?.let { setArtworkUri(it) } } }
                    .build()
            )
            .build()
    }

    /**
     * Fetches the random songs for a new account, or if there are none yet. They are random, so fetching
     * again reorders an open list: not on every account save (a token refresh is one).
     */
    internal fun loadRandomSongs(account: AccountType.Subsonic, api: NavidromeApi) {
        val isNew = account != randomSongsAccount
        randomSongsAccount = account
        if (isNew && cachedRandomSongs.isNotEmpty()) {
            cachedRandomSongs.clear()
            notifyChildrenChangedAll(MusicAutoMediaMapper.MUSIC_SONGS_ID, 0)
        }
        if (cachedRandomSongs.isNotEmpty()) return
        serviceScope.prefetchMusicList(MusicAutoMediaMapper.MUSIC_SONGS_ID, cachedRandomSongs, "song") {
            api.getRandomSongs(size = 100).also { check(account == randomSongsAccount) { "account changed" } }
        }
    }

    /**
     * Fires a one-shot background fetch into [cache], swaps it in on success, and
     * fires [MediaLibrarySession.notifyChildrenChanged] for [mediaId] so Auto
     * refreshes the browse node once real data is available. Failures are logged
     * and otherwise swallowed — the node just stays empty (baw.7.1).
     */
    private fun <T> CoroutineScope.prefetchMusicList(
        mediaId: String,
        cache: MutableList<T>,
        label: String,
        fetch: suspend () -> List<T>,
    ) {
        launch {
            try {
                val items = fetch()
                cache.clear()
                cache.addAll(items)
                DebugLogger.log("Music $label cache updated: ${items.size} items", AUTO)
                val controllers = mediaLibrarySession?.connectedControllers ?: emptyList()
                controllers.forEach { controller ->
                    mediaLibrarySession?.notifyChildrenChanged(controller, mediaId, items.size, null)
                }
            } catch (e: Exception) {
                DebugLogger.log("Music $label pre-fetch failed: ${e.javaClass.simpleName}", AUTO)
            }
        }
    }

    // =========================================================================
    // Audiobook browse helpers (beads_adagio-59p.1.7)
    // =========================================================================

    /**
     * Routes an audiobooks* [parentId] to cache-backed children — the exact
     * baw.7.1 pattern: never blocks on the network, a cache miss fires a
     * background fetch and returns an empty list now, and the fetch fires
     * [MediaLibrarySession.notifyChildrenChanged] when data lands. Fetch
     * failures are logged (never the tokened URLs) and leave the node empty.
     */
    private fun handleAudiobookChildren(parentId: String): List<MediaItem> {
        DebugLogger.log("handleAudiobookChildren() parentId=${browseIdForLog(parentId)}", AUTO)
        return when {
            parentId == AudiobookAutoMediaMapper.AUDIOBOOKS_ROOT_ID -> {
                val libraries = cachedAbsLibraries
                if (libraries == null) {
                    fetchAbsLibraries(parentId)
                    emptyList()
                } else {
                    AudiobookAutoMediaMapper.audiobooksRootChildren(
                        bookLibraries = libraries,
                        booksFor = { libraryId -> absBooksOrFetch(libraryId, parentId) },
                        coverArtUri = ::absCoverArtUri,
                        accountId = absAccountId(),
                    )
                }
            }
            parentId.startsWith(AudiobookAutoMediaMapper.AUDIOBOOK_LIBRARY_PREFIX) -> {
                val libraryId = AudiobookAutoMediaMapper.libraryIdFrom(parentId)
                AudiobookAutoMediaMapper.bookItems(
                    absBooksOrFetch(libraryId, parentId) ?: emptyList(),
                    absAccountId(),
                    ::absCoverArtUri,
                )
            }
            else -> emptyList()
        }
    }

    /**
     * The cached books for [libraryId], or null after firing a background
     * fetch that will refresh [notifyParentId] when it lands (baw.7.1 —
     * mirrors the playlist-track cache-miss branch in [handleMusicChildren]).
     */
    private fun absBooksOrFetch(libraryId: String, notifyParentId: String): List<AbsLibraryItem>? {
        cachedAbsBooks[libraryId]?.let { return it }
        val api = resolveAbsApiNow() ?: return null
        serviceScope.launch {
            try {
                val books = api.getLibraryItems(libraryId)
                if (api !== absApi) return@launch // another account's, which its rows would carry (beads_adagio-9m6w)
                cachedAbsBooks[libraryId] = books
                DebugLogger.log("ABS Auto: ${books.size} books cached for library", AUTO)
                notifyChildrenChangedAll(notifyParentId, books.size)
            } catch (e: Exception) {
                DebugLogger.log("ABS Auto book fetch failed: ${e::class.simpleName}", AUTO)
            }
        }
        return null
    }

    /** Background-fetches the book-type libraries, then refreshes [notifyParentId]. */
    private fun fetchAbsLibraries(notifyParentId: String) {
        val api = resolveAbsApiNow() ?: return
        serviceScope.launch {
            try {
                val bookLibraries = api.getLibraries().filter { it.isBook }
                cachedAbsLibraries = bookLibraries
                DebugLogger.log("ABS Auto: ${bookLibraries.size} book libraries cached", AUTO)
                notifyChildrenChangedAll(notifyParentId, bookLibraries.size)
            } catch (e: Exception) {
                DebugLogger.log("ABS Auto library fetch failed: ${e::class.simpleName}", AUTO)
            }
        }
    }

    // =========================================================================
    // Podcast browse helpers (beads_adagio-59p.2.4)
    // =========================================================================

    /**
     * Routes a podcasts* [parentId] to cache-backed children — the same
     * baw.7.1 pattern as [handleAudiobookChildren]: never blocks on the
     * network, a cache miss fires a background fetch and returns an empty list
     * now, and the fetch fires notifyChildrenChanged when data lands. Fetch
     * failures are logged (never the tokened URLs) and leave the node empty.
     */
    private fun handlePodcastChildren(parentId: String): List<MediaItem> {
        DebugLogger.log("handlePodcastChildren() parentId=${browseIdForLog(parentId)}", AUTO)
        return when {
            parentId == PodcastAutoMediaMapper.PODCASTS_ROOT_ID -> {
                val libraries = cachedPodcastLibraries
                if (libraries == null) {
                    fetchPodcastLibraries(parentId)
                    emptyList()
                } else {
                    PodcastAutoMediaMapper.podcastsRootChildren(
                        podcastLibraries = libraries,
                        showsFor = { libraryId -> podcastShowsOrFetch(libraryId, parentId) },
                        coverArtUri = ::absCoverArtUri,
                    )
                }
            }
            parentId.startsWith(PodcastAutoMediaMapper.PODCAST_LIBRARY_PREFIX) -> {
                val libraryId = PodcastAutoMediaMapper.libraryIdFrom(parentId)
                PodcastAutoMediaMapper.showItems(
                    podcastShowsOrFetch(libraryId, parentId) ?: emptyList(),
                    ::absCoverArtUri,
                )
            }
            parentId.startsWith(PodcastAutoMediaMapper.PODCAST_SHOW_PREFIX) -> {
                val showId = PodcastAutoMediaMapper.showIdFrom(parentId)
                val episodes = podcastEpisodesOrFetch(showId, parentId)
                PodcastAutoMediaMapper.episodeItems(
                    showId = showId,
                    showTitle = cachedPodcastShows.values.flatten().firstOrNull { it.id == showId }?.title,
                    episodes = episodes ?: emptyList(),
                    accountId = absAccountId(),
                    coverArtUri = ::absCoverArtUri,
                )
            }
            else -> emptyList()
        }
    }

    /** The cached shows for [libraryId], or null after firing a background fetch. */
    private fun podcastShowsOrFetch(libraryId: String, notifyParentId: String): List<PodcastShow>? {
        cachedPodcastShows[libraryId]?.let { return it }
        val api = resolveAbsApiNow() ?: return null
        serviceScope.launch {
            try {
                val shows = api.getLibraryItems(libraryId)
                    .mapNotNull { PodcastShow.from(it, libraryIdFallback = libraryId) }
                cachedPodcastShows[libraryId] = shows
                DebugLogger.log("Podcast Auto: ${shows.size} shows cached for library", AUTO)
                notifyChildrenChangedAll(notifyParentId, shows.size)
            } catch (e: Exception) {
                DebugLogger.log("Podcast Auto show fetch failed: ${e::class.simpleName}", AUTO)
            }
        }
        return null
    }

    /**
     * The cached episodes for [showId] (sorted per the persisted display
     * order), or null after firing a background fetch. The sorted list IS what
     * the tap handler's [PodcastPlaybackContext] carries, so display order and
     * auto-play direction stay in sync via the one [sortedEpisodes] seam.
     */
    private fun podcastEpisodesOrFetch(showId: String, notifyParentId: String): List<AbsEpisode>? {
        cachedPodcastEpisodes[showId]?.let { return it }
        val api = resolveAbsApiNow() ?: return null
        serviceScope.launch {
            try {
                val order = persistenceService.loadSettings().podcastEpisodeSortOrder
                val item = api.getItem(showId)
                val episodes = sortedEpisodes(item.media?.episodes ?: emptyList(), order)
                if (api !== absApi) return@launch // another account's, which its rows would carry (beads_adagio-9m6w)
                cachedPodcastEpisodes[showId] = episodes
                // Record the show title so the tap handler / episode metadata
                // resolve it even when the show list wasn't browsed first.
                DebugLogger.log("Podcast Auto: ${episodes.size} episodes cached for show", AUTO)
                notifyChildrenChangedAll(notifyParentId, episodes.size)
            } catch (e: Exception) {
                DebugLogger.log("Podcast Auto episode fetch failed: ${e::class.simpleName}", AUTO)
            }
        }
        return null
    }

    /**
     * Prefetches the podcast-type libraries to GATE the root "Podcasts" node
     * (beads_adagio-59p.2.4). Fired on account change: on success it refreshes
     * ROOT_ID so the node appears/disappears reactively, exactly like the
     * music-list prefetch refreshes its own nodes.
     */
    private fun prefetchPodcastLibraries() {
        val api = resolveAbsApiNow() ?: return
        serviceScope.launch {
            try {
                val libraries = api.getLibraries().filter { it.isPodcast }
                cachedPodcastLibraries = libraries
                DebugLogger.log("Podcast Auto: ${libraries.size} podcast libraries cached", AUTO)
                notifyChildrenChangedAll(ROOT_ID, currentRootChildCount())
            } catch (e: Exception) {
                DebugLogger.log("Podcast Auto library prefetch failed: ${e::class.simpleName}", AUTO)
            }
        }
    }

    /** Background-fetches the podcast-type libraries, then refreshes [notifyParentId]. */
    private fun fetchPodcastLibraries(notifyParentId: String) {
        val api = resolveAbsApiNow() ?: return
        serviceScope.launch {
            try {
                val libraries = api.getLibraries().filter { it.isPodcast }
                cachedPodcastLibraries = libraries
                DebugLogger.log("Podcast Auto: ${libraries.size} podcast libraries cached", AUTO)
                notifyChildrenChangedAll(notifyParentId, libraries.size)
            } catch (e: Exception) {
                DebugLogger.log("Podcast Auto library fetch failed: ${e::class.simpleName}", AUTO)
            }
        }
    }

    /** Fires [MediaLibrarySession.notifyChildrenChanged] for every connected controller. */
    /** The root says when the saved accounts can't be read, and stops saying it once they can (beads_adagio-4gk). */
    @VisibleForTesting internal fun refreshRootWhenAccountsProblemChanges() {
        serviceScope.launch {
            // Also loading and failing, for the root's placeholder (parity-c9i).
            combine(
                accountManager.unreadableAccountsError,
                accountManager.isLoading,
                accountManager.loadError,
                accountManager.accounts.map { it.isEmpty() },
            ) { problem, loading, error, none -> listOf(problem, loading, error, none) }
                .distinctUntilChanged()
                .drop(1)
                .collect { notifyChildrenChangedAll(ROOT_ID, currentRootChildCount()) }
        }
    }

    /** Downloads' saved covers, by account and book or show; see [absCoverArtUri] (beads_adagio-7jhi). */
    @Volatile private var downloadCovers = emptyMap<Pair<String, String>, String>()

    /**
     * Keeps [downloadCovers] up to date, and ends the cover addresses of downloads that are gone, also with their
     * account. ponytail: while this service runs; one started later ends them on its first list.
     */
    @VisibleForTesting internal fun watchDownloadCovers() {
        serviceScope.launch {
            audiobookDownloadManager.observeCovers().collect { covers ->
                downloadCovers = covers
                CoverProvider.keepDownloadCovers(covers.values)
            }
        }
    }

    /** Whether the root shows Downloads, as [watchCarDownloads] last saw it. */
    @Volatile private var hasCarDownloads = false

    /** What the car's Downloads list can show: the finished downloads with an account (beads_adagio-97s8). */
    private suspend fun carDownloads() = AudiobookAutoMediaMapper.carDownloads(audiobookDownloadManager.observeAll().first())

    /**
     * Refreshes the car's Downloads list when what it shows changes, and the root when it empties or fills. Only the
     * fields a row shows: a playing download's place is saved every 20 s, and each refresh reloads the car's list.
     */
    @VisibleForTesting internal fun watchCarDownloads() {
        serviceScope.launch {
            combine(
                audiobookDownloadManager.observeAll().map { rows ->
                    AudiobookAutoMediaMapper.carDownloads(rows).map { listOf(it.id, it.accountId, it.title, it.author, it.coverPath) }
                },
                accountManager.knownAccounts.map(::storageAccountLabels),
                ::Pair,
            ).distinctUntilChanged().collect { (rows, _) ->
                if (hasCarDownloads != rows.isNotEmpty()) {
                    hasCarDownloads = rows.isNotEmpty()
                    notifyChildrenChangedAll(ROOT_ID, currentRootChildCount())
                }
                notifyChildrenChangedAll(DOWNLOADS_ID, rows.size)
            }
        }
    }

    private fun notifyChildrenChangedAll(parentId: String, itemCount: Int) {
        val controllers = mediaLibrarySession?.connectedControllers ?: emptyList()
        controllers.forEach { controller ->
            mediaLibrarySession?.notifyChildrenChanged(controller, parentId, itemCount, null)
        }
    }

    /**
     * Resolves the [AudiobookshelfApi] for the first enabled Audiobookshelf
     * account synchronously (mirrors [resolveSubsonicApiNow]) — a cold browse
     * can arrive before the reactive accounts watcher's first emission.
     */
    private fun resolveAbsApiNow(): AudiobookshelfApi? =
        absApi ?: takeAbsApi(accountManager.accounts.value)

    /**
     * The account the browse lists come from: its rows carry it, so a tap plays through it (beads_adagio-wrmk). The
     * one [absApi] signs in to, not the first in the accounts, which change before [absApi] does (beads_adagio-9m6w).
     */
    private fun absAccountId(): String? = absApiAccountId

    /**
     * A tapped row's account is gone: the car says so (PO, beads_adagio-ll12). Not auth-expired: there is no sign-in
     * to renew. INVALID_STATE reaches the car as the generic ERROR_CODE_APP_ERROR, which shows the message as sent.
     */
    private fun tellCarAccountGone(what: String) {
        DebugLogger.log("ABS Auto $what tap: its Audiobookshelf account is gone", AUTO)
        mediaLibrarySession?.sendError(SessionError(SessionError.ERROR_INVALID_STATE, "This account was removed."))
    }

    /**
     * Cover [Uri] for an ABS book or show, without the access token; see [CoverProvider]. A download's saved cover
     * when the listing account has one, so it shows offline too; the server's otherwise (beads_adagio-7jhi).
     */
    private fun absCoverArtUri(itemId: String): Uri? =
        (absAccountId()?.let { downloadCovers[it to itemId] } ?: absApi?.coverUrl(itemId)?.toString())
            ?.let(CoverProvider::uriFor)

    /**
     * Persists [source]'s queue/index/current position as the last-played
     * library entry (baw.10), so [LibraryCallback.onPlaybackResumption] can
     * rebuild this exact track after process death.
     */
    private suspend fun saveLibraryLastPlayed(source: PlaybackSource.Library) {
        persistenceService.saveLastPlayed(
            LastPlayed.LibraryTrack(
                queue = source.queue,
                index = source.index,
                positionMs = vlcPlayerWrapper.currentPositionMs(),
                albumTitle = musicPlaybackCoordinator.nowPlayingAlbumTitle.value,
            )
        )
    }

    /**
     * Resolves a Subsonic cover-art ID to an artwork [Uri] for the
     * currently-configured account, or null when no Subsonic account is active
     * (baw.7.1 — cover art thumbnails on browse items). Without the Subsonic
     * login; see [CoverProvider].
     */
    private fun coverArtUri(coverArtId: String): Uri? =
        subsonicApi?.getCoverArtUrl(coverArtId)?.let { CoverProvider.uriFor(it.toString()) }

    /**
     * Resolves a [NavidromeApi] for the currently-configured Subsonic account
     * by reading [AccountManager.accounts] synchronously. Returns null when no
     * Subsonic account is configured.
     *
     * Used in [onAddMediaItems] to play a music track without relying on the
     * [subsonicApi] field which may lag behind the first accounts emission.
     */
    private fun resolveSubsonicApiNow(): NavidromeApi? {
        val subsonic = accountManager.accounts.value
            .filter { it.isEnabled }
            .firstNotNullOfOrNull { it.type as? AccountType.Subsonic }
        return subsonic?.let { s ->
            subsonicApi ?: navidromeApiFactory.create(s.host, s.username, s.password).also { subsonicApi = it }
        }
    }

    /** A row that only says something: neither opens nor plays. Its id is its title, so a tap finds nothing. */
    private fun messageItem(title: String, subtitle: String? = null): MediaItem = MediaItem.Builder()
        .setMediaId(title)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .build()
        )
        .build()

    private fun buildBrowsableItem(id: String, title: String, subtitle: String? = null): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .apply { if (subtitle != null) setSubtitle(subtitle) }
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                    .build()
            )
            .build()
    }

    /**
     * Resolves a dynamic subtitle for a channel: SXM track > ESPN game > EPG program > group name.
     */
    private fun channelSubtitle(channel: Channel): String {
        // SXM feed metadata takes priority
        accountManager.feedMetadata.value[channel.id]?.let { track ->
            return "${track.artist} \u2013 ${track.title}"
        }
        // ESPN game score
        espnScoreService.gamesByChannel.value[channel.id]?.let { game ->
            return game.displayText
        }
        // EPG current program
        accountManager.epgEntries.value.epgFor(channel)?.firstOrNull { it.isCurrentlyAiring }?.let { entry ->
            return entry.title
        }
        // Default: group name
        return channel.group
    }

    private fun buildPlayableItem(channel: Channel, mediaId: String = channel.id): MediaItem {
        val subtitle = channelSubtitle(channel)
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(channel.name)
            .setStation(channel.name)
            .setArtist(subtitle)
            .setSubtitle(subtitle)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_RADIO_STATION)

        channel.logoURL?.let { url ->
            metadataBuilder.setArtworkUri(CoverProvider.uriFor(url))
        }

        return MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(channel.streamURL)
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }

    /**
     * Builds the resumed [MediaItem] for a library track (baw.10), mirroring
     * [buildPlayableItem]'s channel shape and [handleMusicTrackTap]'s metadata
     * fields for a music item.
     */
    private fun buildLibraryPlayableItem(track: Track, albumTitle: String?): MediaItem {
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(albumTitle)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)

        track.coverArt?.let { coverArtId ->
            coverArtUri(coverArtId)?.let { metadataBuilder.setArtworkUri(it) }
        }

        return MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(subsonicApi?.streamUrl(track.id)?.toString())
            .setMediaMetadata(metadataBuilder.build())
            .build()
    }
}

/**
 * When artwork arrives late, Media3 posts the notification again without asking
 * [AudioPlaybackService.onUpdateNotification], which ends the foreground more than 10 min into a pause.
 * While [needsForeground], this does a normal update instead; the artwork is cached by then, so the
 * new notification has it and there is no loop (beads_adagio-6ir).
 */
@OptIn(UnstableApi::class)
internal class PausedForegroundNotificationProvider(
    private val provider: MediaNotification.Provider,
    private val needsForeground: () -> Boolean,
    private val refresh: () -> Unit,
) : MediaNotification.Provider by provider {
    override fun createNotification(
        mediaSession: MediaSession,
        mediaButtonPreferences: ImmutableList<CommandButton>,
        actionFactory: MediaNotification.ActionFactory,
        onNotificationChangedCallback: MediaNotification.Provider.Callback,
    ): MediaNotification = provider.createNotification(mediaSession, mediaButtonPreferences, actionFactory) {
        if (needsForeground()) refresh() else onNotificationChangedCallback.onNotificationChanged(it)
    }
}
