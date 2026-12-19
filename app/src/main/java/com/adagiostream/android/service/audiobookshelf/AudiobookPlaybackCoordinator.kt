package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AudiobookFilePlayer
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Audiobookshelf playback engine (beads_adagio-59p.1.5) — the audiobook
 * counterpart of [com.adagiostream.android.service.player.MusicPlaybackCoordinator].
 *
 * Owns every non-trivial audiobook decision on top of the single-file
 * [AudiobookFilePlayer] port:
 *  - opens the server playback session (`POST /api/items/{id}/play`) and
 *    builds the [AudiobookTimeline] from its `audioTracks` + `chapters`;
 *  - loads ONE file at a time; on natural end-of-file chains the next file
 *    seamlessly; global position = `currentFile.startOffset + player position`;
 *  - seeks across file boundaries via [AudiobookTimeline.locate];
 *  - chapter skip with the ">3s into chapter restarts it" previous rule;
 *  - variable speed ([SPEED_STEPS], persisted in AppSettings, re-applied on
 *    every file load because libVLC resets rate per media);
 *  - resume precedence: explicit override > pending offline queue position >
 *    session `currentTime` > cached last-known;
 *  - live sync every ~[SYNC_INTERVAL_MS] of playback plus forced on
 *    pause/seek/background/file-boundary; `SessionNotFound` reopens the
 *    session at the current position; close is best-effort on stop;
 *  - offline fallback: failed syncs land in [ABSProgressSyncQueue], flushed
 *    on app background and before opening a new session;
 *  - podcast episodes (59p.2.2): single-file no-chapter sessions via
 *    [playPodcastEpisode], progress keyed `(itemId, episodeId)`, and
 *    end-of-episode auto-play-next per [PodcastEpisodeEndBehavior].
 *
 * Testability seams: [clock] (no wall-clock reads in logic), [onTick] (the
 * production ticker just calls it every second), [scope] (tests pass a
 * TestScope), [playerState] (tests drive pause/idle transitions directly).
 */
@Singleton
class AudiobookPlaybackCoordinator(
    private val player: AudiobookFilePlayer,
    private val queue: ABSProgressSyncQueue,
    private val apiFactory: AudiobookshelfApiFactory,
    /** Null in plain-JVM tests; production persists speed + device id here. */
    private val persistenceService: PersistenceService? = null,
    /** The wrapper's playback state — drives forced-sync-on-pause and finalize-on-stop. */
    private val playerState: StateFlow<PlaybackState>? = null,
    /** The wrapper's active source — finalizes the book when music/radio takes the player over. */
    private val playbackSource: StateFlow<PlaybackSource?>? = null,
    /** Persists rotated JWTs back to the encrypted account store (production). */
    private val onTokensRotated: (Account, AudiobookshelfAuth.Tokens?) -> Unit = { _, _ -> },
    /** Downloaded-book manifests for the offline path (beads_adagio-59p.1.6); null = streaming only. */
    private val offlineBooks: OfflineAudiobookSource? = null,
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Where [player] lives; [scope] and callers may be on any thread. */
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    internal val clock: () -> Long = System::currentTimeMillis,
) {

    companion object {
        /** Speed menu steps (Apple Podcasts style, iOS parity). */
        val SPEED_STEPS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 3.0f)

        /** Hard clamp for any requested rate (iOS parity). */
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 3.0f

        /** Throttle between periodic session syncs while playing. */
        const val SYNC_INTERVAL_MS = 20_000L

        /** Progress fraction at/above which a book counts as finished (iOS: 1% epsilon). */
        const val FINISHED_EPSILON = 0.01

        private const val TICK_MS = 1_000L

        /**
         * Resume precedence (bead .1.5 contract): explicit override >
         * unflushed offline queue position > session `/play` currentTime >
         * cached last-known. First non-null wins; callers clamp to the
         * timeline afterwards.
         *
         * Divergence from iOS noted: iOS takes `max(pendingQueue, sessionTime)`;
         * the bead pins strict precedence, which is equivalent in the
         * only-reachable case (a pending entry exists exactly when the server
         * hasn't seen a newer position).
         */
        internal fun resumePosition(
            override: Double?,
            pendingQueue: Double?,
            sessionTime: Double?,
            cached: Double?,
        ): Double = override ?: pendingQueue ?: sessionTime ?: cached ?: 0.0

        /**
         * Auto-delete gate (bead .2.3, iOS parity `shouldAutoDeleteEpisode`):
         * true only when the episode finished NATURALLY and the setting is on —
         * a user stop never reaches the file-ended path that calls this.
         */
        internal fun shouldAutoDeleteEpisode(finished: Boolean, settingOn: Boolean): Boolean =
            finished && settingOn
    }

    // ---- Active-session state ------------------------------------------------

    private var api: AudiobookshelfApi? = null
    private var sessionId: String? = null
    private var timeline: AudiobookTimeline? = null
    private var currentFile: AbsAudioTrack? = null
    private var libraryItemId: String? = null
    private var bookTitle: String = ""
    private var author: String? = null
    private var coverUrl: String? = null
    private var totalDuration: Double = 0.0
    private var lastChapterTitle: String? = null

    /** Non-null exactly when the active session is a podcast episode (59p.2.2). */
    private var episodeId: String? = null

    /** The show's episode list + order — lets end-of-episode pick the next
     *  episode without refetching the show (iOS `PodcastPlaybackContext`). */
    private var podcastContext: PodcastPlaybackContext? = null

    /** The account the active session plays through — auto-play-next replays it. */
    private var activeAccount: Account? = null

    /** Also for a download, which has no [activeAccount]. */
    private var accountId: String? = null

    /** Whether an audiobook session is active (drives every guard below). */
    @Volatile
    private var active = false

    private val requests = AtomicInteger()

    /** The play whose session is being opened. Until then the previous item stays active. */
    @Volatile
    private var opening: Request? = null

    /** A book or episode was chosen and isn't loaded yet, so the player can't show it. */
    val isOpening: Boolean get() = opening != null

    /**
     * A play still looking for its episode or session. Any later play or [stop] takes its place, and so do
     * a pause, the player's stop and music or radio: those are read off the player itself, since its flows
     * arrive here late.
     */
    private inner class Request {
        private val id = requests.incrementAndGet()
        private val state = playerState?.value
        private val source = playbackSource?.value

        /** Call on [mainDispatcher], right before acting on it. */
        fun isWanted(): Boolean {
            val stateNow = playerState?.value
            val sourceNow = playbackSource?.value
            return id == requests.get() &&
                (stateNow == state || stateNow !is PlaybackState.Paused && stateNow !is PlaybackState.Idle) &&
                (sourceNow === source || sourceNow == null || sourceNow is PlaybackSource.Audiobook)
        }
    }

    /** Global position at the last successful/attempted sync — timeListened accounting. */
    private var lastSyncedGlobal = 0.0

    /** [clock] time of the last sync — the ~20s throttle. */
    private var lastSyncAtMs = 0L

    /**
     * Last global position observed on a tick/seek/pause. Used by finalize
     * paths that run AFTER the player stopped (position no longer readable).
     */
    private var lastObservedGlobal = 0.0

    /** In-memory last-known positions — resume precedence level 4. */
    private val lastKnownPositions = mutableMapOf<String, Double>()

    private var tickerJob: Job? = null

    /** Lazy fallback device id when no [persistenceService] is wired (tests). */
    private val fallbackDeviceId: String by lazy { UUID.randomUUID().toString() }

    private val _speed = MutableStateFlow(
        persistenceService?.loadSettingsSync()?.audiobookSpeed ?: 1.0f,
    )

    /** Current playback speed — persisted, surfaced through the media session. */
    val speedFlow: StateFlow<Float> = _speed.asStateFlow()
    val speed: Float get() = _speed.value

    private val _nowPlaying = MutableStateFlow<PlaybackSource.Audiobook?>(null)

    /** The active book snapshot (null when no audiobook is playing) — for UI surfaces. */
    val nowPlaying: StateFlow<PlaybackSource.Audiobook?> = _nowPlaying.asStateFlow()

    init {
        // Forced sync on pause + finalize on stop, regardless of which surface
        // (UI, notification, Auto, audio-focus loss) drove the transition —
        // they all funnel through the wrapper's playback state.
        playerState?.let { flow ->
            scope.launch {
                var prev: PlaybackState? = null
                flow.collect { state ->
                    if (active) {
                        if (state is PlaybackState.Paused && prev is PlaybackState.Playing) {
                            scope.launch { syncNow() }
                        }
                        if (state is PlaybackState.Idle && prev != null && prev !is PlaybackState.Idle) {
                            finalizeSession()
                        }
                    }
                    prev = state
                }
            }
        }
        // Cross-source takeover (review B1): starting music/IPTV goes straight
        // to Buffering — the player never emits Idle on a direct source swap —
        // so without this the book session would stay active and sync the
        // MUSIC track's position onto the book every ~20s. Finalize (one last
        // sync at the last observed audiobook position + best-effort close)
        // the moment a non-audiobook source takes the player. A stale
        // Library/Radio emission racing a brand-new playAudiobook would need
        // the user to start a book within the flow's collect latency of
        // starting music — accepted.
        playbackSource?.let { flow ->
            scope.launch {
                flow.collect { source ->
                    if (active && (source is PlaybackSource.Radio || source is PlaybackSource.Library)) {
                        finalizeSession()
                    }
                }
            }
        }
    }

    // ---- Public entry --------------------------------------------------------

    /**
     * Opens (or reopens) playback of a book: flushes any queued offline
     * progress, opens the server session, builds the timeline, and starts the
     * file containing the resolved resume position. [resumeOverride] (global
     * seconds) wins over every other resume source — pass it for "start from
     * the beginning"/"play from here" UI actions.
     *
     * This is the integration point the library-UI branch's
     * AudiobookPlaybackLauncher calls.
     */
    suspend fun playAudiobook(account: Account, libraryItemId: String, resumeOverride: Double? = null) =
        startPlayback(account, libraryItemId, episodeId = null, context = null, resumeOverride = resumeOverride)

    /**
     * Plays one episode of a show as a single-file, no-chapter "book"
     * (beads_adagio-59p.2.2, iOS parity: `playPodcastEpisode`): opens
     * `POST /api/items/{show}/play/{episode}`, reuses the exact timeline/
     * sync/queue machinery, and keys progress strictly by
     * `(libraryItemId, episodeId)`. [context] carries the show's episode list
     * + order so end-of-episode can auto-play the next one without refetching
     * the show; pass null (shelf/recent-episode taps) and the coordinator
     * fetches the show detail itself.
     */
    suspend fun playPodcastEpisode(
        account: Account,
        showLibraryItemId: String,
        episodeId: String,
        context: PodcastPlaybackContext? = null,
        resumeOverride: Double? = null,
    ) = startPlayback(account, showLibraryItemId, episodeId, context, resumeOverride)

    /**
     * Shared book/episode session bootstrap. [episodeId] null = book (chapters
     * from the session); non-null = podcast episode (chapters forced empty,
     * metadata = episode title / show title, progress keyed per-episode).
     */
    private suspend fun startPlayback(
        account: Account,
        libraryItemId: String,
        episodeId: String?,
        context: PodcastPlaybackContext?,
        resumeOverride: Double?,
        request: Request = Request(),
    ) {
        val abs = account.type as? AccountType.Audiobookshelf ?: return
        opening = request
        try {
            open(abs, account, libraryItemId, episodeId, context, resumeOverride, request)
        } finally {
            if (opening === request) opening = null
        }
    }

    private suspend fun open(
        abs: AccountType.Audiobookshelf,
        account: Account,
        libraryItemId: String,
        episodeId: String?,
        context: PodcastPlaybackContext?,
        resumeOverride: Double?,
        request: Request,
    ) {
        syncPrevious() // switching books/episodes: sync + close the previous session first

        val tokens = abs.accessToken?.let { at ->
            abs.refreshToken?.let { rt -> AudiobookshelfAuth.Tokens(at, rt) }
        }
        val api = apiFactory.create(abs.host, abs.username, null, tokens) { newTokens ->
            onTokensRotated(account, newTokens)
        }

        // Offline-first (iOS ymf.6): push queued progress BEFORE asking the
        // server for a resume position, so reconnecting never rewinds.
        if (!offlineMode()) runCatching { queue.flush(api) }
        val pendingPosition = queue.pendingPosition(libraryItemId, episodeId)

        // Shelf/recent taps have no episode list in hand — fetch the show once
        // here so auto-play-next works from every entry point. Best-effort: a
        // failed fetch still plays the episode, it just can't auto-advance.
        val ctx = if (episodeId != null && context == null) {
            fetchPodcastContext(api, libraryItemId)
        } else {
            context
        }

        // Offline gate (mirrors the LocalFirstResolver/offlineMode pattern):
        // the local copy is used when the app's offline mode is on, or when the
        // session open fails AND a complete download exists. Books look up by
        // libraryItemId; episodes by the composite (show, episode) download key
        // (bead .2.3).
        val session = if (offlineMode()) {
            null
        } else {
            try {
                api.openPlaybackSession(libraryItemId, episodeId = episodeId, deviceId = deviceId())
            } catch (e: Exception) {
                DebugLogger.log("ABS startPlayback: open session failed — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
                null
            }
        }
        if (session == null) {
            val offline = if (episodeId != null) {
                offlineBooks?.completeEpisode(libraryItemId, episodeId)
            } else {
                offlineBooks?.completeBook(libraryItemId)
            }
            if (offline == null || offline.timeline.files.isEmpty()) {
                DebugLogger.log("ABS startPlayback: no session and no complete download", DebugLogger.Category.PLAYER)
                return
            }
            withContext(mainDispatcher) {
                if (request.isWanted()) startOffline(api, account, offline, resumeOverride, pendingPosition, ctx, episodeId)
            }
            return
        }
        // A podcast episode is a single-file, no-chapter session by contract.
        val timeline = AudiobookTimeline(
            session.audioTracks.orEmpty(),
            if (episodeId == null) session.chapters.orEmpty() else emptyList(),
        )
        if (timeline.files.isEmpty()) {
            DebugLogger.log("ABS startPlayback: session has no audio tracks", DebugLogger.Category.PLAYER)
            return
        }
        val started = withContext(mainDispatcher) {
            request.isWanted().also {
                if (it) startOnline(api, account, session, timeline, libraryItemId, episodeId, ctx, resumeOverride, pendingPosition)
            }
        }
        if (!started) api.closeSession(session.id) // best-effort by contract
    }

    private fun startOnline(
        api: AudiobookshelfApi,
        account: Account,
        session: AbsPlaybackSession,
        timeline: AudiobookTimeline,
        libraryItemId: String,
        episodeId: String?,
        ctx: PodcastPlaybackContext?,
        resumeOverride: Double?,
        pendingPosition: Double?,
    ) {
        this.api = api
        this.timeline = timeline
        this.libraryItemId = libraryItemId
        this.episodeId = episodeId
        this.podcastContext = if (episodeId != null) ctx else null
        this.activeAccount = account
        this.accountId = account.id
        this.sessionId = session.id.takeIf { it.isNotEmpty() }
        if (episodeId != null) {
            // Media3 metadata: title = episode title, artist = show title,
            // artwork = show cover (all via the published PlaybackSource).
            this.bookTitle = ctx?.episodes?.firstOrNull { it.id == episodeId }?.title
                ?: session.displayTitle ?: "Episode"
            this.author = ctx?.showTitle ?: session.mediaMetadata?.title
        } else {
            this.bookTitle = session.displayTitle ?: session.mediaMetadata?.title ?: "Audiobook"
            this.author = session.mediaMetadata?.displayAuthor
        }
        this.coverUrl = api.coverUrl(libraryItemId)?.toString()
        this.totalDuration = timeline.totalDuration

        val resume = resumePosition(
            override = resumeOverride,
            pendingQueue = pendingPosition,
            sessionTime = session.currentTime,
            cached = lastKnownPositions[progressKey(libraryItemId, episodeId)],
        ).coerceIn(0.0, timeline.totalDuration)

        lastSyncedGlobal = resume
        lastObservedGlobal = resume
        lastSyncAtMs = clock()
        lastChapterTitle = timeline.chapterAt(resume)?.title
        active = true
        loadFileAt(resume)
        player.retargetSleepTimer(chapterEndAhead(resume)) // the same book, opened somewhere else
        startTicker()
    }

    /**
     * Starts offline playback from a downloaded book's manifest — no server
     * session (beads_adagio-59p.1.6). The [api] stays set with sessionId null,
     * so every sync routes to the offline queue (batch-flushed on the next
     * session open / app background). Resume: pending queue position, then the
     * in-memory last-known, then the manifest-cached currentTime.
     */
    private fun startOffline(
        api: AudiobookshelfApi,
        account: Account,
        offline: OfflineAudiobook,
        resumeOverride: Double?,
        pendingPosition: Double?,
        ctx: PodcastPlaybackContext?,
        episodeId: String?,
    ) {
        this.api = api
        this.timeline = offline.timeline
        this.libraryItemId = offline.libraryItemId
        this.episodeId = episodeId
        this.podcastContext = if (episodeId != null) ctx else null
        this.accountId = account.id
        this.sessionId = null // syncs go to the queue only
        this.bookTitle = offline.title
        this.author = offline.author
        this.coverUrl = offline.coverPath?.let { java.io.File(it).toURI().toString() }
        this.totalDuration = offline.timeline.totalDuration

        val resume = resumePosition(
            override = resumeOverride,
            pendingQueue = pendingPosition,
            sessionTime = null,
            cached = lastKnownPositions[progressKey(offline.libraryItemId, episodeId)]
                ?: offline.currentTime.takeIf { it > 0.0 },
        ).coerceIn(0.0, offline.timeline.totalDuration)

        lastSyncedGlobal = resume
        lastObservedGlobal = resume
        lastSyncAtMs = clock()
        lastChapterTitle = offline.timeline.chapterAt(resume)?.title
        active = true
        loadFileAt(resume)
        player.retargetSleepTimer(chapterEndAhead(resume)) // the same book, opened somewhere else
        startTicker()
    }

    /** Global position in seconds: active file's startOffset + player position. */
    fun globalPositionSeconds(): Double {
        val file = currentFile ?: return lastObservedGlobal
        return (file.startOffset + player.currentPositionMs() / 1000.0)
            .coerceIn(0.0, totalDuration)
    }

    /** Global position in milliseconds — for Media3 session state. */
    fun globalPositionMs(): Long = (globalPositionSeconds() * 1000).toLong()

    /** Whole-book duration in seconds (0 when idle). */
    val totalDurationSeconds: Double get() = totalDuration

    /** The chapter at the current global position, or null. */
    fun currentChapter(): AbsChapter? = timeline?.chapterAt(globalPositionSeconds())

    /** The active book's chapters, sorted by start (empty when idle or unchaptered). */
    val chapters: List<AbsChapter> get() = timeline?.chapters.orEmpty()

    /**
     * Seeks to a book-global position, crossing file boundaries when needed,
     * then force-syncs (resetting the 20s throttle).
     */
    fun seekTo(globalSeconds: Double) {
        if (!active) return
        val tl = timeline ?: return
        // Review B2: timeListened accrues only up to the PRE-seek position —
        // the jumped span must never count as listening (a 10s→3600s scrub is
        // 10s listened, not 3590s). Deliberate divergence from iOS, which
        // syncs at the target and counts a forward scrub as listened.
        val preSeek = globalPositionSeconds()
        val listened = (preSeek - lastSyncedGlobal).coerceAtLeast(0.0)
        val target = globalSeconds.coerceIn(0.0, tl.totalDuration)
        val location = tl.locate(target) ?: return
        lastObservedGlobal = target
        lastChapterTitle = tl.chapterAt(target)?.title
        player.retargetSleepTimer(chapterEndAhead(target))
        if (location.file == currentFile) {
            player.seekToPositionMs((location.fileOffset * 1000).toLong())
            publishSource(target)
        } else {
            loadFileAt(target)
        }
        scope.launch { syncAt(target, listened) }
    }

    /** Skips to the next chapter start; no-op in/past the last chapter. */
    fun nextChapter() {
        val tl = timeline ?: return
        tl.nextChapterStart(globalPositionSeconds())?.let { seekTo(it) }
    }

    /**
     * Previous-chapter press: >3s into the current chapter restarts it,
     * otherwise jumps to the preceding chapter (iOS rule).
     */
    fun previousChapter() {
        val tl = timeline ?: return
        tl.previousChapterStart(globalPositionSeconds())?.let { seekTo(it) }
    }

    /** Sets playback speed (clamped to [MIN_SPEED]..[MAX_SPEED]), applies + persists it. */
    fun setSpeed(value: Float) {
        val clamped = value.coerceIn(MIN_SPEED, MAX_SPEED)
        _speed.value = clamped
        player.setRate(clamped)
        persistSpeed(clamped)
    }

    /**
     * End of the chapter actually CONTAINING [global], or null: what the sleep timer's
     * "End of chapter" means there. [AudiobookTimeline.chapterAt] falls back to the previous
     * chapter in an inter-chapter gap — its end is already behind us and would fire at once.
     */
    fun chapterEndAhead(global: Double = globalPositionSeconds()): Double? =
        timeline?.chapterAt(global)?.end?.takeIf { it > global }

    /** Advances to the next entry in [SPEED_STEPS] (wrapping) — the one-button UX. */
    fun cycleSpeed() {
        val index = SPEED_STEPS.indexOfFirst { abs(it - speed) < 0.01f }
        setSpeed(SPEED_STEPS[(index + 1).mod(SPEED_STEPS.size)])
    }

    /**
     * Natural end of the active file (libVLC EndReached routed here by the
     * wrapper): force-sync at the boundary, then chain the next file or finish
     * the book. A podcast episode is always a single file, so its end routes
     * to the auto-play-next selector instead (59p.2.2) — books keep their
     * exact chain-next-file-or-stop behavior (iOS `audiobookFileEnded`).
     */
    fun onFileEnded() {
        if (!active) return
        val tl = timeline ?: return
        val file = currentFile ?: return
        val endGlobal = (file.startOffset + file.duration).coerceAtMost(tl.totalDuration)
        lastObservedGlobal = endGlobal
        // Boundary sync here + finalizeNow's own sync (when this ends the
        // book/episode) is an intentional, harmless double: syncAt is
        // idempotent on position (last-write-wins) and the second carries
        // zero additional timeListened.
        scope.launch { syncNow(endGlobal) }
        // What comes next is being opened already.
        if (opening != null && timeline?.fileAfter(file) == null) return
        val ctx = podcastContext
        val epId = episodeId
        if (epId != null) {
            onEpisodeEnded(ctx, epId)
            return
        }
        val next = tl.fileAfter(file)
        if (next != null) {
            loadFileAt(next.startOffset)
        } else {
            stop() // book finished — finalize syncs at totalDuration
        }
    }

    /**
     * End-of-episode: apply the persisted [PodcastEpisodeEndBehavior] — select
     * the next episode (hydrating candidate progress lazily via
     * [selectNextEpisode]) and chain into it, or stop when nothing qualifies.
     */
    private fun onEpisodeEnded(ctx: PodcastPlaybackContext?, epId: String) {
        val api = this.api
        val account = activeAccount
        if (ctx == null || api == null || account == null) {
            stop()
            return
        }
        val request = Request()
        scope.launch {
            val settings = persistenceService?.loadSettings()
            // Auto-delete (bead .2.3): episode finished NATURALLY (this is the
            // file-ended path — user stop never reaches here). Delete before
            // auto-advance, matching iOS `audiobookFileEnded` ordering.
            if (shouldAutoDeleteEpisode(finished = true, settingOn = settings?.autoDeleteEpisodeAfterPlayed == true)) {
                runCatching { offlineBooks?.deleteEpisode(ctx.libraryItemId, epId) }
            }
            val behavior = settings?.podcastEpisodeEndBehavior
                ?: PodcastEpisodeEndBehavior.NEXT_UNPLAYED
            // ponytail: capture-at-start of ctx.order is deliberate iOS parity —
            // CONTINUE_IN_SORT_ORDER freezes the display order for the show
            // session even though end-behavior is re-read live above (matches
            // iOS PodcastPlaybackContext, which carries its own frozen order).
            val next = selectNextEpisode(ctx, epId, behavior) { candidateId ->
                // A failed lookup reads as unplayed — same as the list badges.
                runCatching { api.getEpisodeProgress(ctx.libraryItemId, candidateId) }.getOrNull()
            }
            // The selector suspended on network — the user may have paused,
            // stopped or chosen something else in that window.
            if (!withContext(mainDispatcher) { request.isWanted() }) return@launch
            if (next != null) {
                DebugLogger.log("ABS podcast: episode $epId ended — auto-playing ${next.id}", DebugLogger.Category.PLAYER)
                startPlayback(account, ctx.libraryItemId, next.id, ctx, resumeOverride = null, request)
            } else {
                DebugLogger.log("ABS podcast: reached end of show ${ctx.libraryItemId}", DebugLogger.Category.PLAYER)
                withContext(mainDispatcher) { if (request.isWanted()) stop() }
            }
        }
    }

    /** Stops audiobook playback: final sync + best-effort session close. */
    fun stop() {
        requests.incrementAndGet()
        if (!active) return
        finalizeSession()
        player.stop()
    }

    /**
     * App moved to background: force a sync of the live session and flush the
     * offline queue (bead .1.5 flush triggers). Safe to call when idle.
     */
    fun onAppBackground() {
        val api = this.api
        if (active) scope.launch { syncNow() }
        if (api != null) scope.launch { runCatching { queue.flush(api) } }
    }

    // ---- Tick + sync ---------------------------------------------------------

    /**
     * One playback tick (production: every second). Publishes chapter-change
     * metadata and fires the throttled session sync after [SYNC_INTERVAL_MS]
     * of playback. Internal so tests drive it directly with a fake [clock].
     */
    internal fun onTick() {
        if (!active) return
        val global = globalPositionSeconds()
        lastObservedGlobal = global
        val chapterTitle = timeline?.chapterAt(global)?.title
        if (chapterTitle != lastChapterTitle) {
            lastChapterTitle = chapterTitle
            publishSource(global)
        }
        val playing = playerState?.value is PlaybackState.Playing || playerState == null
        if (playing && clock() - lastSyncAtMs >= SYNC_INTERVAL_MS) {
            scope.launch { syncNow(global) }
        }
    }

    /**
     * Syncs [global] to the live session with `timeListened` = the (never
     * negative) MEDIA-position delta since the last sync — exact iOS parity
     * with `AudioPlayerService.timeListened(sinceLastSynced:currentGlobal:)`:
     * iOS reports media seconds, not wall clock, so at 2x speed 20s of real
     * time reports 40s listened. Seeks bypass this via [syncAt] with the
     * pre-seek delta (review B2).
     */
    internal suspend fun syncNow(global: Double = globalPositionSeconds()) {
        syncAt(global, (global - lastSyncedGlobal).coerceAtLeast(0.0))
    }

    /**
     * Reports position [global] + [timeListened] to the live session. On
     * `SessionNotFound` (expired/foreign session) reopens via `/play` at the
     * current position and retries once; on any other failure the update goes
     * to the offline queue instead of being dropped. Always resets the
     * throttle timer, so a forced sync (pause/seek/boundary) delays the next
     * periodic one.
     */
    // ponytail: no lock — a tick sync racing a forced sync can interleave
    // lastSyncedGlobal and double-count/drop a few seconds of timeListened;
    // position is last-write and self-corrects on the next sync. Add a Mutex
    // only if server-side listening stats start mattering.
    private suspend fun syncAt(global: Double, timeListened: Double) {
        if (!active) return
        val api = api ?: return
        val itemId = libraryItemId ?: return
        val epId = episodeId
        val playing = timeline
        lastSyncedGlobal = global
        lastSyncAtMs = clock()
        lastKnownPositions[progressKey(itemId, epId)] = global
        // Review B1: cache UNCONDITIONALLY — online listening must keep the
        // download manifest's resume position fresh, or reboot + airplane mode
        // resumes at the stale download-time position. A WHERE-id no-op for
        // books that aren't downloaded (and for episodes not downloaded).
        cachePositionToManifest(itemId, epId, global)
        val sid = sessionId
        if (sid == null) {
            enqueueProgress(itemId, epId, global)
            return
        }
        try {
            api.syncSession(sid, currentTime = global, timeListened = timeListened, duration = totalDuration)
        } catch (e: AudiobookshelfApiException.SessionNotFound) {
            reopenSession(api, itemId, epId, playing, global, timeListened)
        } catch (e: Exception) {
            enqueueProgress(itemId, epId, global)
        }
    }

    /** [playing]: the timeline [global] was read on. Every play has its own, so it says whether that play still goes on. */
    private suspend fun reopenSession(api: AudiobookshelfApi, itemId: String, epId: String?, playing: AudiobookTimeline?, global: Double, timeListened: Double) {
        try {
            val session = api.openPlaybackSession(itemId, episodeId = epId, deviceId = deviceId())
            val reopened = session.id.takeIf { it.isNotEmpty() }
            val isCurrent = withContext(mainDispatcher) {
                (active && timeline === playing).also { if (it) sessionId = reopened }
            }
            if (!isCurrent) { // its last place was sent or queued when it ended
                reopened?.let { api.closeSession(it) }
                return
            }
            reopened?.let {
                api.syncSession(it, currentTime = global, timeListened = timeListened, duration = totalDuration)
            }
            DebugLogger.log("ABS sync: session reopened at ${global}s", DebugLogger.Category.PLAYER)
        } catch (_: Exception) {
            if (active && timeline === playing) enqueueProgress(itemId, epId, global)
        }
    }

    private fun enqueueProgress(itemId: String, epId: String?, global: Double) {
        queue.enqueue(
            AbsProgressUpdate.of(
                libraryItemId = itemId,
                episodeId = epId,
                currentTime = global,
                duration = totalDuration,
                isFinished = totalDuration > 0 && global / totalDuration >= 1.0 - FINISHED_EPSILON,
                lastUpdate = clock(),
            ),
        )
    }

    /**
     * Mirrors the synced position into the download manifest so offline resume
     * survives process death after the queue drains (bead .1.6, review B1).
     */
    private fun cachePositionToManifest(itemId: String, epId: String?, global: Double) {
        val offline = offlineBooks ?: return
        scope.launch { runCatching { offline.savePosition(itemId, epId, global) } }
    }

    // ---- Internals -----------------------------------------------------------

    private fun loadFileAt(globalSeconds: Double) {
        val tl = timeline ?: return
        val location = tl.locate(globalSeconds) ?: return
        // Offline manifests carry ready-to-play file:// URIs; server sessions
        // carry server-relative paths that need host + token resolution.
        val url = if (location.file.contentUrl.startsWith("file:")) {
            location.file.contentUrl
        } else {
            api?.resolveContentUrl(location.file.contentUrl)?.toString()
        }
        if (url == null) {
            DebugLogger.log("ABS loadFileAt: unresolvable content URL (no token?)", DebugLogger.Category.PLAYER)
            stop()
            return
        }
        currentFile = location.file
        lastObservedGlobal = globalSeconds.coerceIn(0.0, tl.totalDuration)
        val source = buildSource(lastObservedGlobal)
        _nowPlaying.value = source
        // Rate is passed per load — libVLC resets it on every media change.
        player.playAudiobookFile(url, source, (location.fileOffset * 1000).toLong(), speed)
    }

    private fun buildSource(globalSeconds: Double): PlaybackSource.Audiobook =
        PlaybackSource.Audiobook(
            libraryItemId = libraryItemId.orEmpty(),
            bookTitle = bookTitle,
            author = author,
            chapterTitle = timeline?.chapterAt(globalSeconds)?.title?.takeIf { it.isNotEmpty() },
            totalDurationSeconds = totalDuration,
            coverUrl = coverUrl,
            episodeId = episodeId,
            fileStartSeconds = currentFile?.startOffset ?: 0.0,
            fileEndSeconds = currentFile?.let { it.startOffset + it.duration } ?: totalDuration,
            accountId = accountId,
        )

    private fun publishSource(globalSeconds: Double) {
        val source = buildSource(globalSeconds)
        _nowPlaying.value = source
        player.updateAudiobookSource(source)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (true) {
                delay(TICK_MS)
                withContext(mainDispatcher) { onTick() }
            }
        }
    }

    private fun deviceId(): String = persistenceService?.deviceId() ?: fallbackDeviceId

    /** The app-wide offline toggle — same gate MusicPlaybackCoordinator uses. */
    private fun offlineMode(): Boolean =
        persistenceService?.settings?.value?.offlineMode == true

    /** In-memory last-known-position key — per-episode for podcasts, never
     *  collapsed onto the show's book key (bead 59p.2.2 contract). */
    private fun progressKey(itemId: String, episodeId: String?): String =
        if (episodeId != null) "$itemId/$episodeId" else itemId

    /**
     * Builds the auto-play context for a context-less episode tap (shelf /
     * recent list): one expanded show fetch + the persisted display order.
     * Best-effort — on failure the episode still plays, with an empty list the
     * selector can never advance from.
     */
    private suspend fun fetchPodcastContext(api: AudiobookshelfApi, showId: String): PodcastPlaybackContext {
        val order = persistenceService?.loadSettings()?.podcastEpisodeSortOrder
            ?: PodcastEpisodeOrder.NEWEST_FIRST
        return runCatching {
            val item = api.getItem(showId)
            PodcastPlaybackContext(
                libraryItemId = showId,
                showTitle = item.media?.metadata?.title,
                episodes = item.media?.episodes.orEmpty(),
                order = order,
            )
        }.getOrElse {
            PodcastPlaybackContext(showId, showTitle = null, episodes = emptyList(), order = order)
        }
    }

    private fun persistSpeed(value: Float) {
        val ps = persistenceService ?: return
        scope.launch {
            try {
                ps.updateSettings { it.copy(audiobookSpeed = value) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DebugLogger.log("Could not persist audiobook speed", DebugLogger.Category.PLAYER)
            }
        }
    }

    /** Captured end-of-session facts so finalize can run after state is cleared. */
    private data class FinalState(
        val api: AudiobookshelfApi,
        val sessionId: String?,
        val libraryItemId: String,
        val episodeId: String?,
        val global: Double,
        val timeListened: Double,
        val duration: Double,
    )

    private fun finalState(): FinalState? {
        if (!active) return null
        return FinalState(
            api = api ?: return null,
            sessionId = sessionId,
            libraryItemId = libraryItemId ?: return null,
            episodeId = episodeId,
            global = lastObservedGlobal,
            timeListened = (lastObservedGlobal - lastSyncedGlobal).coerceAtLeast(0.0),
            duration = totalDuration,
        )
    }

    private fun captureFinalState(): FinalState? {
        if (!active) return null
        val final = finalState()
        active = false
        tickerJob?.cancel()
        val itemId = libraryItemId
        val epId = episodeId
        itemId?.let { lastKnownPositions[progressKey(it, epId)] = lastObservedGlobal }
        sessionId = null
        timeline = null
        currentFile = null
        libraryItemId = null
        episodeId = null
        podcastContext = null
        activeAccount = null
        _nowPlaying.value = null
        this.api = null
        return final
    }

    private suspend fun runFinalSync(f: FinalState) {
        lastKnownPositions[progressKey(f.libraryItemId, f.episodeId)] = f.global
        cachePositionToManifest(f.libraryItemId, f.episodeId, f.global) // B1: also on clean finalize
        try {
            val sid = f.sessionId
            if (sid != null) {
                f.api.syncSession(sid, currentTime = f.global, timeListened = f.timeListened, duration = f.duration)
            } else {
                enqueueFinal(f)
            }
        } catch (_: Exception) {
            enqueueFinal(f) // incl. SessionNotFound — no point reopening a session we're closing
        }
        f.sessionId?.let { f.api.closeSession(it) } // best-effort by contract
    }

    private fun enqueueFinal(f: FinalState) {
        queue.enqueue(
            AbsProgressUpdate.of(
                libraryItemId = f.libraryItemId,
                episodeId = f.episodeId,
                currentTime = f.global,
                duration = f.duration,
                isFinished = f.duration > 0 && f.global / f.duration >= 1.0 - FINISHED_EPSILON,
                lastUpdate = clock(),
            ),
        )
    }

    /** Fire-and-forget finalize — the stop/Idle path. Idempotent via [active]. */
    private fun finalizeSession() {
        captureFinalState()?.let { scope.launch { runFinalSync(it) } }
    }

    /**
     * Inline final sync — awaited when switching books inside [playAudiobook]. The item stays active until
     * the next one starts: if that never happens, its next sync finds the session closed and reopens it.
     */
    private suspend fun syncPrevious() {
        val final = withContext(mainDispatcher) {
            finalState()?.also {
                lastSyncedGlobal = it.global
                lastSyncAtMs = clock()
            }
        }
        final?.let { runFinalSync(it) }
    }
}
