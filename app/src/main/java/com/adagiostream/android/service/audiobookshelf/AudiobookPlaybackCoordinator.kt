package com.adagiostream.android.service.audiobookshelf

import android.os.SystemClock
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AudiobookFilePlayer
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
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
    internal val clock: () -> Long = System::currentTimeMillis,
    /** Monotonic ms for the sleep-timer countdown — immune to wall-clock changes. */
    private val elapsedClock: () -> Long = SystemClock::elapsedRealtime,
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
    @Volatile // read by the IO sleep tick (ir7.15.6)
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

    /** Whether an audiobook session is active (drives every guard below). */
    @Volatile
    private var active = false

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

    private val _sleepTimer = MutableStateFlow<SleepTimer>(SleepTimer.Off)

    /**
     * Sleep timer (ir7.15.4). Lives here, not in the UI, so it keeps running
     * with the sheet closed / app backgrounded. Advanced by [onTick]; reset to
     * Off by every finalize path (stop, Idle, radio/library takeover, a new
     * book). A manual pause does NOT cancel it — a countdown just freezes.
     */
    val sleepTimer: StateFlow<SleepTimer> = _sleepTimer.asStateFlow()

    /** [elapsedClock] at the previous sleep-timer tick — the countdown's elapsed basis. */
    @Volatile
    private var sleepLastTickMs = 0L

    /**
     * The timer fired but the pause hasn't taken effect yet: the posted pause
     * can land while a file boundary has the player opening the next file
     * (pause is a no-op then). Re-issued on every PLAYING tick until a real
     * Paused (or Error) arrives (see init) — never resumes anything.
     *
     * Any Paused clears it, including one from a focus loss; the wrapper's sleep
     * hold, not this flag, is what stops a focus regain resuming (review L-a).
     * Known, accepted gaps: a USER pause landing in the microseconds before the
     * fire is indistinguishable and is simply honoured; and [playerState] is a
     * conflated StateFlow, so a Paused→Playing pair collected as just Playing
     * leaves the flag set and the next Playing tick re-pauses once.
     */
    @Volatile
    private var sleepPausePending = false

    init {
        // Forced sync on pause + finalize on stop, regardless of which surface
        // (UI, notification, Auto, audio-focus loss) drove the transition —
        // they all funnel through the wrapper's playback state.
        playerState?.let { flow ->
            scope.launch {
                var prev: PlaybackState? = null
                flow.collect { state ->
                    // Error too (review L-b): a deliberate play from Error must not be re-paused.
                    if (state is PlaybackState.Paused || state is PlaybackState.Error) sleepPausePending = false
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
    ) {
        val abs = account.type as? AccountType.Audiobookshelf ?: return
        finalizeNow() // switching books/episodes: sync + close the previous session first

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
            startOffline(api, offline, resumeOverride, pendingPosition, ctx, episodeId)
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

        this.api = api
        this.timeline = timeline
        this.libraryItemId = libraryItemId
        this.episodeId = episodeId
        this.podcastContext = if (episodeId != null) ctx else null
        this.activeAccount = account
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
        // "End of chapter" means the chapter you're now in — a scrub or chapter
        // skip re-targets it instead of firing at once / far too late.
        // Atomic: a tick firing in between must not be revived (review L1). In
        // a gap between chapters there is no "this chapter" — cancel rather
        // than keep the old end, which would fire at once.
        _sleepTimer.update {
            if (it is SleepTimer.EndOfChapter) chapterEndAhead(tl, target)?.let(SleepTimer::EndOfChapter) ?: SleepTimer.Off else it
        }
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

    /** Pause after [minutes] of playback. Ignored with no active book. */
    fun startSleepTimer(minutes: Int) {
        if (!active) return
        sleepPausePending = false
        sleepLastTickMs = elapsedClock()
        _sleepTimer.value = SleepTimer.Countdown(minutes * 60_000L, minutes)
    }

    /** Pause at the end of the current chapter. Ignored with no book, no chapters, or in a gap between chapters. */
    fun startSleepTimerEndOfChapter() {
        if (!active) return
        val end = timeline?.let { chapterEndAhead(it, globalPositionSeconds()) } ?: return
        sleepPausePending = false
        _sleepTimer.value = SleepTimer.EndOfChapter(end)
    }

    /**
     * End of the chapter actually CONTAINING [global], or null. [AudiobookTimeline.chapterAt]
     * falls back to the previous chapter in an inter-chapter gap — its end is
     * already behind us and would fire at once.
     */
    private fun chapterEndAhead(tl: AudiobookTimeline, global: Double): Double? =
        tl.chapterAt(global)?.end?.takeIf { it > global }

    /** The "Off" option. */
    fun cancelSleepTimer() {
        sleepPausePending = false
        _sleepTimer.value = SleepTimer.Off
    }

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
        // Read before playPodcastEpisode's finalize clears it: the fire's pause
        // landed on an ended player (no-op), so auto-play would outrun the timer.
        val sleepFired = sleepPausePending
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
            // The selector suspended on network — the user may have hit Stop
            // (episodeId=null) or tapped a different episode (episodeId=other)
            // in that window. Both mutate episodeId, so this one guard covers
            // "don't resurrect playback" AND "don't override the user's tap".
            if (episodeId != epId) return@launch
            if (next != null && !sleepFired) {
                DebugLogger.log("ABS podcast: episode $epId ended — auto-playing ${next.id}", DebugLogger.Category.PLAYER)
                playPodcastEpisode(account, ctx.libraryItemId, next.id, ctx)
            } else {
                DebugLogger.log("ABS podcast: reached end of show ${ctx.libraryItemId}", DebugLogger.Category.PLAYER)
                stop()
            }
        }
    }

    /** Stops audiobook playback: final sync + best-effort session close. */
    fun stop() {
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
        tickSleepTimer(playing, global)
    }

    /**
     * Fires by PAUSING through the wrapper's normal pause path — the
     * Playing→Paused transition then forces the progress sync (see init).
     * Granularity is the 1s tick: end-of-chapter may overshoot by ≤1s × speed.
     */
    private fun tickSleepTimer(playing: Boolean, global: Double) {
        // Read BEFORE the timer (ir7.15.6 L): a book switch on Main resets the timer
        // before setting the new id, so seeing B here means the CAS below sees B's timer.
        val itemId = libraryItemId.orEmpty() // as buildSource stamps it
        if (sleepPausePending && playing) player.pauseAudiobook(itemId) // the last one lost a race
        val now = elapsedClock()
        val elapsed = (now - sleepLastTickMs).coerceAtLeast(0)
        sleepLastTickMs = now
        val before = _sleepTimer.value
        val after = SleepTimer.advance(before, elapsed, playing, global)
        // CAS: the tick runs on IO while the sheet sets/cancels on Main — a user
        // change in between wins rather than being overwritten by a stale step.
        if (!_sleepTimer.compareAndSet(before, after)) return
        if (before != SleepTimer.Off && after == SleepTimer.Off) {
            DebugLogger.log("ABS sleep timer fired — pausing", DebugLogger.Category.PLAYER)
            sleepPausePending = true
            player.pauseAudiobook(itemId)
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
            reopenSession(api, itemId, epId, global, timeListened)
        } catch (e: Exception) {
            enqueueProgress(itemId, epId, global)
        }
    }

    private suspend fun reopenSession(api: AudiobookshelfApi, itemId: String, epId: String?, global: Double, timeListened: Double) {
        try {
            val session = api.openPlaybackSession(itemId, episodeId = epId, deviceId = deviceId())
            sessionId = session.id.takeIf { it.isNotEmpty() }
            sessionId?.let {
                api.syncSession(it, currentTime = global, timeListened = timeListened, duration = totalDuration)
            }
            DebugLogger.log("ABS sync: session reopened at ${global}s", DebugLogger.Category.PLAYER)
        } catch (_: Exception) {
            enqueueProgress(itemId, epId, global)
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
        // An auto-advance racing a sleep fire: the load released the wrapper's
        // sleep hold (review L-a), so re-arm it before the new file can play.
        if (sleepPausePending) player.pauseAudiobook(source.libraryItemId)
    }

    private fun buildSource(globalSeconds: Double): PlaybackSource.Audiobook =
        PlaybackSource.Audiobook(
            libraryItemId = libraryItemId.orEmpty(),
            bookTitle = bookTitle,
            author = author,
            chapterTitle = timeline?.chapterAt(globalSeconds)?.title?.takeIf { it.isNotEmpty() },
            totalDurationSeconds = totalDuration,
            coverUrl = coverUrl,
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
                onTick()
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

    private fun captureFinalState(): FinalState? {
        if (!active) return null
        active = false
        tickerJob?.cancel()
        _sleepTimer.value = SleepTimer.Off // stop / source switch / new book cancel it
        sleepPausePending = false
        val api = this.api
        val itemId = libraryItemId
        val epId = episodeId
        val final = if (api != null && itemId != null) {
            FinalState(
                api = api,
                sessionId = sessionId,
                libraryItemId = itemId,
                episodeId = epId,
                global = lastObservedGlobal,
                timeListened = (lastObservedGlobal - lastSyncedGlobal).coerceAtLeast(0.0),
                duration = totalDuration,
            )
        } else {
            null
        }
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

    /** Inline finalize — awaited when switching books inside [playAudiobook]. */
    private suspend fun finalizeNow() {
        captureFinalState()?.let { runFinalSync(it) }
    }
}
