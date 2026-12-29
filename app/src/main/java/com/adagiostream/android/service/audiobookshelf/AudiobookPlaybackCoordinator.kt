package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AUTO_START_LIMIT_MS
import com.adagiostream.android.service.player.AudiobookFilePlayer
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.isItemEnd
import com.adagiostream.android.util.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
    /** How often the listener played something or stopped in the player: a play still being opened gives way to it. */
    private val listenerChoices: () -> Int = { 0 },
    /** The listener's pause that holds, 0 without one: what is being opened waits for the next play. */
    private val listenerPause: () -> Int = { 0 },
    /** The stored account: its tokens may have been refreshed since it was chosen. */
    private val currentAccount: (Account) -> Account = { it },
    /** The stored accounts: list loads and background moves send their queued places. */
    private val accounts: () -> List<Account> = { emptyList() },
    /** Persists rotated JWTs back to the encrypted account store (production). */
    private val onTokensRotated: (Account, AudiobookshelfAuth.Tokens) -> Unit = { _, _ -> },
    /** Downloaded-book manifests for the offline path (beads_adagio-59p.1.6); null = streaming only. */
    private val offlineBooks: OfflineAudiobookSource? = null,
    internal val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** Where [player] lives; [scope] and callers may be on any thread. */
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    internal val clock: () -> Long = System::currentTimeMillis,
    /** A phone or VoIP call is on: what nobody tapped must not start in it (beads_adagio-noqh). */
    private val isInCall: () -> Boolean = { false },
) {

    companion object {
        /** Speed menu steps (Apple Podcasts style, iOS parity). */
        val SPEED_STEPS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f, 3.0f)

        /** Hard clamp for any requested rate (iOS parity). */
        const val MIN_SPEED = 0.5f
        const val MAX_SPEED = 3.0f

        /** How long Delete All My Data waits for the queued places to be sent. */
        const val SEND_BEFORE_DELETE_MS = 5_000L

        /** How long a list waits for the queued places to be sent before it loads: a slow server doesn't hold it up. */
        const val SEND_BEFORE_LIST_MS = 2_000L

        /** Throttle between periodic session syncs while playing. */
        const val SYNC_INTERVAL_MS = 20_000L

        private const val TICK_MS = 1_000L

        /** Waits between tries to open the next item, the last one repeated until [AUTO_START_LIMIT_MS]. */
        private val NEXT_RETRY_MS = listOf(2_000L, 4_000L, 8_000L, 15_000L)

        private const val NEXT_FAILED = "Couldn't open the next item"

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
         *
         * An item left at its end ([duration]) starts over, unless the override says otherwise.
         */
        internal fun resumePosition(
            override: Double?,
            pendingQueue: Double?,
            sessionTime: Double?,
            cached: Double?,
            duration: Double,
        ): Double = override
            ?: (pendingQueue ?: sessionTime ?: cached)?.takeUnless { duration > 0 && isItemEnd(it, duration) }
            ?: 0.0

        /**
         * Where an offline open starts (parity-txt): [local] (the queued place, else the download's), read at [localAt],
         * or [list], the server's place the list showed, when that one is newer by time. Only timed places are
         * compared: a list place with no time, or a local place with no time, leaves [local]. A finished list place
         * changes nothing either. With no local place, a timed list place is used.
         */
        internal fun offlineStart(local: Double?, localAt: Long?, list: AbsMediaProgress?): Double? {
            val listTime = list?.currentTime ?: return local
            val listAt = list.lastUpdate ?: return local
            if (list.isFinished == true) return local
            if (local == null) return listTime
            return if (localAt != null && listAt > localAt) listTime else local
        }

        /**
         * Auto-delete gate (bead .2.3, iOS parity `shouldAutoDeleteEpisode`):
         * true only when the episode finished NATURALLY and the setting is on.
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

    /** The account the active session plays through, streamed or downloaded — auto-play-next replays it. */
    private var account: Account? = null

    /** Whether an audiobook session is active (drives every guard below). */
    @Volatile
    private var active = false

    private val requests = AtomicInteger()

    /** The play whose session is being opened. Until then the previous item stays active. */
    @Volatile
    private var opening: Request? = null

    /**
     * A book or episode is still to come, so the player can't show it yet: nothing else may start by itself. One
     * that the listener gave up on doesn't count.
     */
    val isOpening: Boolean get() = opening?.isWanted() == true || isHolding

    /** The listener's choice waits for their play, see [held]. */
    val isHolding: Boolean
        get() = listOf(held, opening).any { it?.choice != null && it.isLast() && it.isHeld() && clock() < it.heldUntil }

    /** The active item has ended, and nothing has started since. */
    private var ended = false

    /** The listener's own choice, if it could not be opened and the active item [ended]: this comes next, not its successor. */
    private var chosenNext: Choice? = null

    /** The listener's own choice that a pause kept from starting: the next play opens it, if it comes soon. */
    private var held: Request? = null

    private fun takeHeld() = held?.takeIf { it.isLast() && clock() < it.heldUntil }?.choice.also { held = null }

    /** Refreshed token pairs by the one each replaced, which the server no longer takes. */
    private val refreshed = ConcurrentHashMap<AudiobookshelfAuth.Tokens, AudiobookshelfAuth.Tokens>()

    private fun tokens(abs: AccountType.Audiobookshelf): AudiobookshelfAuth.Tokens? {
        var tokens = AudiobookshelfAuth.Tokens(abs.accessToken ?: return null, abs.refreshToken ?: return null)
        while (true) tokens = refreshed[tokens] ?: return tokens
    }

    /** [user]: see [ABSProgressSyncQueue.userOf]; an account edited to another user keeps its ID (beads_adagio-umw9). */
    private class Choice(val accountId: String, val user: String?, val libraryItemId: String, val episodeId: String?, val play: suspend (Request) -> Boolean)

    /** Whether the listener chose the active item again, with the same account and user, unless it has [ended] (beads_adagio-6ix4). */
    private fun Choice.isActiveItem() = active && !ended && accountId == account?.id && user == account?.let { queue.userOf(it) } &&
        libraryItemId == this@AudiobookPlaybackCoordinator.libraryItemId && episodeId == this@AudiobookPlaybackCoordinator.episodeId

    /**
     * A play still looking for its episode or session. The listener's last choice wins: any later play or
     * [stop] here takes its place, and so does one in the player. What the player does by itself, such as
     * going on to the next track, does not. Neither does pause, which only holds it until play.
     */
    private inner class Request(
        private val deadline: Long = Long.MAX_VALUE,
        /** The listener's own, see [held]. */
        val choice: Choice? = null,
        /** See [resumeUnasked]. */
        val isUnasked: Boolean = false,
    ) {
        /** Why it could not be opened, in iOS's words (beads_adagio-hd3). */
        var failure: String? = null
        /** Offline, with no complete download: no try can help, see [openNext] (beads_adagio-u6pd). */
        var isFinal = false
        val heldUntil = clock() + AUTO_START_LIMIT_MS
        private val id = requests.incrementAndGet()
        private val choices = listenerChoices()
        private val earlierPause = listenerPause()

        fun isLast(): Boolean = id == requests.get() && choices == listenerChoices()

        /** Paused since it was chosen. */
        fun isHeld(): Boolean = !isUnasked && listenerPause().let { it != 0 && it != earlierPause }

        /** Call on [mainDispatcher], right before acting on it. */
        fun isWanted(): Boolean = isLast() && !isHeld() && clock() < deadline

        /**
         * [isWanted] for a play that is ready. One that is held is kept now: play can come at any moment. One that
         * nobody tapped checks for a call again: one may have begun during the fetch, as on iOS (beads_adagio-noqh).
         */
        fun mayStart(): Boolean {
            if (choice != null && isLast() && isHeld()) held = this
            return isWanted() && !(isUnasked && isInCall())
        }

        /** A finished item starts over only when the listener chooses it (parity-t68.66). [place]: where it would go on. */
        fun isOver(place: Double?, duration: Double) = isUnasked && place != null && duration > 0 && isItemEnd(place, duration)
    }

    /** The session [syncPrevious] has closed: still [sessionId] unless a later sync reopened it. */
    private var closedSessionId: String? = null

    /** Global position at the last successful/attempted sync — timeListened accounting. */
    private var lastSyncedGlobal = 0.0

    /** [clock] time of the last sync — the ~20s throttle. */
    private var lastSyncAtMs = 0L

    /**
     * Last global position observed on a tick/seek/pause. Used by finalize
     * paths that run AFTER the player stopped (position no longer readable).
     */
    private var lastObservedGlobal = 0.0

    /**
     * In-memory last-known positions, by [placeKey] — resume precedence level 4. Written on Main only, and never
     * with a place read before the one it has, see [rememberPlace]; read from any thread.
     */
    private val lastKnownPositions = ConcurrentHashMap<String, Place>()

    /** The last read order before [deletePlaces]: such a place is not kept. Written on Main, in [placesWrite]. */
    @Volatile private var placesDeletedUpTo = Long.MIN_VALUE

    /** Writes of places to the downloads, and [deletePlaces]. ponytail: one for all books, the writes are tiny. */
    private val placesWrite = Mutex()

    /** A place and when it was read, see [ABSProgressSyncQueue.nextReadOrder]. */
    private class Place(val global: Double, val readOrder: Long, val at: Long)

    private fun lastKnown(key: String): Double? = lastKnownPositions[key]?.global

    private fun remember(f: FinalState) = rememberPlace(f.account, f.libraryItemId, f.episodeId, f.global, f.readOrder, f.readAt)

    /** Keeps [global] as the item's last-known place, unless the one kept was read later. Internal for tests. */
    internal fun rememberPlace(account: Account, itemId: String, episodeId: String?, global: Double, readOrder: Long, at: Long = clock()) {
        if (readOrder <= placesDeletedUpTo) return
        lastKnownPositions.merge(placeKey(account, itemId, episodeId), Place(global, readOrder, at)) { kept, new ->
            if (new.readOrder >= kept.readOrder) new else kept
        }
    }

    /** The item's last-known place. Internal for tests. */
    internal fun lastKnownPlace(account: Account, itemId: String, episodeId: String?): Double? = lastKnown(placeKey(account, itemId, episodeId))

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

    private val _openFailures = Channel<String>(Channel.CONFLATED)

    /**
     * Why the listener's choice could not be opened or play stopped, for the app to show wherever they are (beads_adagio-hd3).
     * Shown once. The latest waits for the app when nobody shows it, as in the car, until another item opens or play
     * opens this one (beads_adagio-klx7: iOS keeps it on the player).
     */
    val openFailures: Flow<String> = _openFailures.receiveAsFlow()

    init {
        // Forced sync on pause + finalize on stop, regardless of which surface
        // (UI, notification, Auto, audio-focus loss) drove the transition —
        // they all funnel through the wrapper's playback state.
        // On Main: ending the book changes its state, see [lastKnownPositions].
        playerState?.let { flow ->
            scope.launch(mainDispatcher) {
                var prev: PlaybackState? = null
                flow.collect { state ->
                    // Anything plays, also a station or a track: why a book didn't open is old news (as iOS, klx7).
                    if (state is PlaybackState.Playing && prev !is PlaybackState.Playing) _openFailures.tryReceive()
                    if (active) {
                        if ((state is PlaybackState.Paused || state is PlaybackState.Error) && prev is PlaybackState.Playing) {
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
            scope.launch(mainDispatcher) {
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
    suspend fun playAudiobook(account: Account, libraryItemId: String, resumeOverride: Double? = null, listPlace: AbsMediaProgress? = null) {
        playChosen(Choice(account.id, queue.userOf(account), libraryItemId, null) { startPlayback(account, libraryItemId, episodeId = null, context = null, resumeOverride, it, listPlace) })
    }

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
        listPlace: AbsMediaProgress? = null,
    ) {
        playChosen(Choice(account.id, queue.userOf(account), showLibraryItemId, episodeId) { startPlayback(account, showLibraryItemId, episodeId, context, resumeOverride, it, listPlace) })
    }

    /**
     * Goes on with the last book or episode, which nobody tapped, such as in the car (parity-t68.14). Returns whether
     * it started. No choice of the listener's: theirs goes first, and it is neither held nor tried again. Cancel
     * this when they pause; a pause by itself can also be Bluetooth giving way to the car.
     */
    suspend fun resumeUnasked(account: Account, libraryItemId: String, episodeId: String?): Boolean {
        if (isInCall()) return false // before the fetch: no session to open and close (beads_adagio-u3ey)
        val request = withContext(mainDispatcher) { Request(isUnasked = true) }
        return startPlayback(account, libraryItemId, episodeId, context = null, resumeOverride = null, request)
    }

    /** The listener's play ended a pause. Call on [mainDispatcher]. */
    fun onListenerPlay() {
        takeHeld()?.let { scope.launch { playChosen(it) } }
    }

    /** Whether something the listener chose is still being opened, other than the active item. */
    fun isChoiceOpening(): Boolean = opening?.choice?.let { !it.isActiveItem() } ?: false

    /**
     * The loaded file's address: the token the book was opened with may have expired. Any
     * request renews it, so this makes a small one first. Throws when the server can't be reached or refuses.
     */
    suspend fun freshFileUrl(): String {
        val (api, file) = withContext(mainDispatcher) { checkNotNull(this@AudiobookPlaybackCoordinator.api) to checkNotNull(currentFile) }
        AudiobookshelfUrl.resolve(api.hostBase, file.contentUrl) ?: throw AudiobookshelfApiException.NoStreamUrl
        api.getLibraries()
        return (api.resolveContentUrl(file.contentUrl)?.toString() ?: throw AudiobookshelfApiException.ReauthRequired)
            .also { _openFailures.tryReceive() } // it opens: why it didn't is old news
    }

    private suspend fun playChosen(choice: Choice) {
        val request = withContext(mainDispatcher) {
            chosenNext = null
            if (choice.isActiveItem()) player.allowReopen() else player.cancelReopen()
            Request(choice = choice).also { opening = it } // on Main, where the player asks isChoiceOpening
        }
        var started = false
        try {
            started = tryOpen(choice.play, request)
        } finally {
            // Not in the caller's scope: the screen it was chosen on may be gone.
            if (!started) scope.launch {
                withContext(mainDispatcher) {
                    if (!request.isLast()) return@withContext
                    if (request.isHeld()) {
                        held = request
                    } else if (ended) {
                        chosenNext = choice
                        openNext(open = choice.play)
                    } else {
                        request.failure?.let { _openFailures.trySend(it) }
                    }
                }
            }
        }
    }

    /**
     * [open], where an error becomes [Request.failure] to show, never a crash: this runs in [scope], which has
     * no handler and no caller to tell. The first reason found is kept.
     */
    private suspend fun tryOpen(open: suspend (Request) -> Boolean, request: Request): Boolean = try {
        open(request)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DebugLogger.log("ABS open failed — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
        request.failure = request.failure ?: loadErrorMessage(e)
        false
    }

    /**
     * Tries to [open] what comes next until it starts or the listener chooses otherwise, but not for long: see
     * [AUTO_START_LIMIT_MS]. One that is [Request.isFinal] gives up at once and says why, as on iOS: the next episode
     * (beads_adagio-u6pd) and the listener's own choice at the end alike (beads_adagio-6k9a).
     */
    private fun openNext(open: suspend (Request) -> Boolean) {
        val request = Request(clock() + AUTO_START_LIMIT_MS)
        scope.launch {
            var tries = 0
            while (withContext(mainDispatcher) { request.isWanted() }) {
                if (tryOpen(open, request)) return@launch
                if (request.isFinal) {
                    withContext(mainDispatcher) { if (request.isWanted()) player.giveUpNext(request.failure ?: NEXT_FAILED) }
                    return@launch
                }
                delay(NEXT_RETRY_MS[tries++.coerceAtMost(NEXT_RETRY_MS.lastIndex)])
            }
            withContext(mainDispatcher) { if (request.isLast() && !request.isHeld()) player.giveUpNext(NEXT_FAILED) }
        }
    }

    /**
     * Shared book/episode session bootstrap. [episodeId] null = book (chapters
     * from the session); non-null = podcast episode (chapters forced empty,
     * metadata = episode title / show title, progress keyed per-episode). Returns whether it started.
     */
    private suspend fun startPlayback(
        account: Account,
        libraryItemId: String,
        episodeId: String?,
        context: PodcastPlaybackContext?,
        resumeOverride: Double?,
        request: Request,
        listPlace: AbsMediaProgress? = null,
    ): Boolean {
        opening = request
        _openFailures.tryReceive() // another item, or this one again: the last one's failure is old news
        try {
            val abs = account.type as? AccountType.Audiobookshelf ?: return false
            return open(abs, account, libraryItemId, episodeId, context, resumeOverride, request, listPlace)
        } finally {
            if (opening === request) opening = null
        }
    }

    /** An api for [account] that uses its newest tokens and stores the ones it refreshes. */
    private fun apiFor(abs: AccountType.Audiobookshelf, account: Account): AudiobookshelfApi {
        var signIn = abs
        fun newestTokens(): AudiobookshelfAuth.Tokens? {
            (currentAccount(account).type as? AccountType.Audiobookshelf)
                ?.takeIf { it.host == abs.host && it.username == abs.username }?.let { signIn = it }
            return tokens(signIn)
        }
        var tokens = newestTokens()
        val api = apiFactory.create(abs.host, abs.username, null, tokens) { newTokens ->
            // None: the server refused the old ones, which must not sign the account out.
            if (newTokens != null) {
                tokens?.takeIf { it != newTokens }?.let { refreshed[it] = newTokens }
                tokens = newTokens
                onTokensRotated(account.copy(type = signIn), newTokens) // the sign-in they belong to
            }
        }
        api.auth.storedTokens = { newestTokens()?.also { tokens = it } }
        return api
    }

    private suspend fun open(
        abs: AccountType.Audiobookshelf,
        account: Account,
        libraryItemId: String,
        episodeId: String?,
        context: PodcastPlaybackContext?,
        resumeOverride: Double?,
        request: Request,
        listPlace: AbsMediaProgress?,
    ): Boolean {
        syncPrevious() // switching books/episodes: sync + close the previous session first

        val api = apiFor(abs, account)

        // Offline-first (iOS ymf.6): push queued progress BEFORE asking the
        // server for a resume position, so reconnecting never rewinds.
        if (!offlineMode()) runCatching { queue.flush(api, account) }
        // While an older send of it may still land, the server's place can be older than the app's (beads_adagio-kpl5).
        val queued = queue.pendingPlace(account, libraryItemId, episodeId)
        val sending = placeKey(account, libraryItemId, episodeId).let { key -> lastKnownPositions[key]?.takeIf { sends.isBusy(key) } }
        val pendingPosition = queued?.currentTime ?: sending?.global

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
                // The session of a finished item begins at 0, so it doesn't tell.
                if (request.isUnasked && pendingPosition == null && isFinished(api, libraryItemId, episodeId)) return false
                api.openPlaybackSession(libraryItemId, episodeId = episodeId, deviceId = deviceId())
            } catch (e: Exception) {
                DebugLogger.log("ABS startPlayback: open session failed — ${e::class.simpleName}", DebugLogger.Category.PLAYER)
                request.failure = loadErrorMessage(e)
                null
            }
        }
        if (session == null) {
            val offline = if (episodeId != null) {
                offlineBooks?.completeEpisode(account.id, libraryItemId, episodeId)
            } else {
                offlineBooks?.completeBook(account.id, libraryItemId)
            }
            if (offline == null || offline.timeline.files.isEmpty()) {
                DebugLogger.log("ABS startPlayback: no session and no complete download", DebugLogger.Category.PLAYER)
                request.isFinal = offlineMode()
                when {
                    offline != null -> request.failure = "This download is incomplete."
                    offlineMode() -> request.failure = "This ${if (episodeId != null) "episode" else "audiobook"} isn't downloaded for offline listening."
                }
                return false
            }
            return withContext(mainDispatcher) {
                val local = if (pendingPosition != null) pendingPosition to (queued?.lastUpdate ?: sending?.at) else offlinePlace(account, offline, episodeId)
                val place = offlineStart(local?.first, local?.second, listPlace)
                (request.mayStart() && !request.isOver(place, offline.timeline.totalDuration)).also {
                    if (it) startOffline(api, account, offline, resumeOverride, place, ctx, episodeId)
                }
            }
        }
        // A podcast episode is a single-file, no-chapter session by contract.
        val timeline = AudiobookTimeline(
            session.audioTracks.orEmpty(),
            if (episodeId == null) session.chapters.orEmpty() else emptyList(),
        )
        if (timeline.files.isEmpty()) {
            DebugLogger.log("ABS startPlayback: session has no audio tracks", DebugLogger.Category.PLAYER)
            request.failure = if (episodeId != null) "This episode has no playable audio." else "This audiobook has no playable files."
            return false
        }
        val started = withContext(mainDispatcher) {
            val place = pendingPosition ?: session.currentTime ?: lastKnown(placeKey(account, libraryItemId, episodeId))
            (request.mayStart() && !request.isOver(place, timeline.totalDuration)).also {
                if (it) startOnline(api, account, session, timeline, libraryItemId, episodeId, ctx, resumeOverride, pendingPosition)
            }
        }
        if (!started) api.closeSession(session.id) // best-effort by contract
        return started
    }

    private suspend fun isFinished(api: AudiobookshelfApi, libraryItemId: String, episodeId: String?): Boolean {
        val progress = if (episodeId != null) api.getEpisodeProgress(libraryItemId, episodeId) else api.getItem(libraryItemId).userMediaProgress
        return progress?.isFinished == true
    }

    /**
     * The download's saved place is its own account's (beads_adagio-7ro9) and user's (beads_adagio-y99u) only. With
     * when it was read, if known.
     */
    private fun offlinePlace(account: Account, offline: OfflineAudiobook, episodeId: String?): Pair<Double, Long?>? =
        lastKnownPositions[placeKey(account, offline.libraryItemId, episodeId)]?.let { it.global to it.at }
            ?: offline.placeOf(queue.userOf(account))?.takeIf { it > 0.0 && offline.accountId == account.id }?.let { it to offline.placeAt }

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
        finishPrevious(account, libraryItemId, episodeId)
        this.api = api
        this.timeline = timeline
        this.libraryItemId = libraryItemId
        this.episodeId = episodeId
        this.podcastContext = if (episodeId != null) ctx else null
        this.account = account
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
            cached = lastKnown(placeKey(account, libraryItemId, episodeId)),
            duration = totalDuration,
        ).coerceIn(0.0, timeline.totalDuration)

        lastSyncedGlobal = resume
        lastObservedGlobal = resume
        lastSyncAtMs = clock()
        lastChapterTitle = timeline.chapterAt(resume)?.title
        active = true
        loadFileAt(resume, renewUrl = false)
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
        place: Double?,
        ctx: PodcastPlaybackContext?,
        episodeId: String?,
    ) {
        finishPrevious(account, offline.libraryItemId, episodeId)
        this.api = api
        this.timeline = offline.timeline
        this.libraryItemId = offline.libraryItemId
        this.episodeId = episodeId
        this.podcastContext = if (episodeId != null) ctx else null
        this.account = account
        this.sessionId = null // syncs go to the queue only
        this.bookTitle = offline.title
        this.author = offline.author
        this.coverUrl = offline.coverPath?.let { java.io.File(it).toURI().toString() }
        this.totalDuration = offline.timeline.totalDuration

        val resume = resumePosition(
            override = resumeOverride,
            pendingQueue = place, // see [offlineStart]
            sessionTime = null,
            cached = null,
            duration = totalDuration,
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

    /**
     * Global position in seconds: active file's startOffset + player position. The last one known once the player
     * has stopped or plays something else, which [finalizeSession] learns a moment later.
     */
    fun globalPositionSeconds(): Double {
        val file = currentFile ?: return lastObservedGlobal
        if (playbackSource != null && playbackSource.value !is PlaybackSource.Audiobook) return lastObservedGlobal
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
        // 10s listened, not 3590s), as iOS (`listenedTo`, parity-b0w).
        val preSeek = globalPositionSeconds()
        val listened = listenedTo(preSeek)
        val target = globalSeconds.coerceIn(0.0, tl.totalDuration)
        if (ended) { // back into this item, instead of the next one
            requests.incrementAndGet()
            ended = false
            chosenNext = null
        }
        val location = tl.locate(target) ?: return
        lastObservedGlobal = target
        lastChapterTitle = tl.chapterAt(target)?.title
        player.retargetSleepTimer(chapterEndAhead(target))
        if (location.file == currentFile) {
            player.seekToPositionMs((location.fileOffset * 1000).toLong())
            publishSource(target)
        } else {
            loadFileAt(target, paused = playerState?.value is PlaybackState.Paused) // beads_adagio-zd9v
        }
        val order = queue.nextReadOrder()
        scope.launch { syncAt(target, tl, order, listened) }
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
        val order = queue.nextReadOrder()
        scope.launch { syncAt(endGlobal, tl, order) }
        if (tl.fileAfter(file) == null) {
            ended = true
            takeHeld()?.let { chosenNext = it }
            if (opening?.isWanted() == true) return // what comes next is being opened already
            chosenNext?.let { return openNext(open = it.play) }
        }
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
        val account = this.account // a download's too (parity-nv3)
        if (ctx == null || api == null || account == null) {
            stop()
            return
        }
        openNext { request ->
            val settings = persistenceService?.loadSettings()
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
            if (!withContext(mainDispatcher) { request.isWanted() }) return@openNext false
            if (next != null) {
                DebugLogger.log("ABS podcast: episode $epId ended — auto-playing ${next.id}", DebugLogger.Category.PLAYER)
                startPlayback(account, ctx.libraryItemId, next.id, ctx, resumeOverride = null, request)
            } else {
                DebugLogger.log("ABS podcast: reached end of show ${ctx.libraryItemId}", DebugLogger.Category.PLAYER)
                withContext(mainDispatcher) { if (request.isWanted()) stop() }
                true
            }
        }
    }

    /**
     * "Delete All My Data" (beads_adagio-6qq5): forgets the places kept in memory and in the downloads. One read before,
     * by the stop just before or a sync still on its way, is not kept afterwards; the server still gets it.
     */
    suspend fun deletePlaces(): Unit = placesWrite.withLock {
        withContext(mainDispatcher) {
            placesDeletedUpTo = queue.nextReadOrder()
            lastKnownPositions.clear()
        }
        offlineBooks?.forgetPlaces()
    }

    /**
     * "Delete All My Data" (beads_adagio-awjr): one try to send the queued places of [accounts] before they are
     * deleted, waited for at most [waitMs]. A send still on its way then goes on; the queue's deletion keeps it from
     * putting anything back. Refreshed tokens are not stored: the accounts go next.
     */
    suspend fun sendQueuedPlaces(accounts: List<Account>, waitMs: Long = SEND_BEFORE_DELETE_MS) {
        if (offlineMode()) return
        val sending = scope.launch {
            if (queue.isEmpty) return@launch
            accounts.filter { it.isEnabled }.forEach { account ->
                val abs = account.type as? AccountType.Audiobookshelf ?: return@forEach
                val api = apiFactory.create(abs.host, abs.username, null, tokens(abs)) {}
                launch { runCatching { queue.flush(api, account) } }
            }
        }
        withTimeoutOrNull(waitMs) { sending.join() }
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
        scope.launch {
            if (active) syncNow() // first: it takes older places out of the queue
            sendAllQueuedPlaces(waitMs = 0)
        }
    }

    /**
     * A list loads or the app went to the background (beads_adagio-xgsk): sends the queued places of every enabled
     * account, waited for at most [waitMs] so the list shows them sent (iOS awaits its flush). A send still on its way
     * then goes on. A failure keeps them queued; the queue sends one at a time per account.
     */
    suspend fun sendAllQueuedPlaces(waitMs: Long = SEND_BEFORE_LIST_MS) {
        if (offlineMode()) return
        val sending = scope.launch {
            if (queue.isEmpty) return@launch
            accounts().filter { it.isEnabled }.forEach { account ->
                val abs = account.type as? AccountType.Audiobookshelf ?: return@forEach
                launch { runCatching { queue.flush(apiFor(abs, account), account) } }
            }
        }
        withTimeoutOrNull(waitMs) { sending.join() }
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
        if (playing && clock() - lastSyncAtMs !in 0 until SYNC_INTERVAL_MS) { // negative: the clock was set back
            val playing = timeline
            val order = queue.nextReadOrder()
            scope.launch { syncAt(global, playing, order) }
        }
    }

    /**
     * `timeListened` up to [place]: the place moved since the last sync over the speed, at most the
     * wall clock since it, never below 0 (parity-eic, iOS `AudioPlayerService.timeListened`).
     */
    private fun listenedTo(place: Double): Double =
        ((place - lastSyncedGlobal) / speed).coerceAtMost((clock() - lastSyncAtMs) / 1000.0).coerceAtLeast(0.0)

    /** Syncs the current position, see [syncAt]. Kept as the last observed one: a stop before the next tick sends it (beads_adagio-2uv8). */
    internal suspend fun syncNow() {
        val (global, playing, order) = withContext(mainDispatcher) {
            Triple(globalPositionSeconds().also { lastObservedGlobal = it }, timeline, queue.nextReadOrder())
        }
        syncAt(global, playing, order)
    }

    /**
     * Reports position [global] on [playing] to the live session, unless another play has taken over since:
     * every play has its own timeline. `timeListened` is by default [listenedTo] [global]:
     * real time, not book seconds. Seeks pass the pre-seek one (review B2).
     *
     * On `SessionNotFound` (expired/foreign session) reopens via `/play` at the
     * current position and retries once. The place is in the offline queue before it is sent, and [FinalState.sync]
     * takes it out: a failed send, or one the app dies waiting for, leaves it there. Always resets the
     * throttle timer, so a forced sync (pause/seek/boundary) delays the next
     * periodic one.
     *
     * [readOrder]: when [global] was read. Places go out one at a time, the newest of each item only ([sends]).
     */
    private suspend fun syncAt(global: Double, playing: AudiobookTimeline?, readOrder: Long, timeListened: Double? = null) {
        val now = withContext(mainDispatcher) {
            if (timeline !== playing) return@withContext null
            finalState()?.copy(global = global, timeListened = timeListened ?: listenedTo(global), readOrder = readOrder)
                ?.takeIf { sends.take(it.placeKey, readOrder) }?.also {
                lastSyncedGlobal = global
                lastSyncAtMs = clock()
                remember(it)
            }
        } ?: return
        // Review B1: cache UNCONDITIONALLY — online listening must keep the
        // download manifest's resume position fresh, or reboot + airplane mode
        // resumes at the stale download-time position. A WHERE-id no-op for
        // books that aren't downloaded (and for episodes not downloaded).
        cachePositionToManifest(now)
        enqueueFinal(now) // the queue keeps the newest read of each item, so this never sets back a newer one
        if (now.sessionId == null) return
        sends.run(now.placeKey, readOrder) {
            try {
                now.sync(now.sessionId)
            } catch (e: AudiobookshelfApiException.SessionNotFound) {
                reopenSession(now, playing)
            } catch (_: Exception) {
                // queued already
            }
        }
    }

    /**
     * One place of an item at a time, and only the newest read (beads_adagio-utgc): the server and the downloaded
     * copy take whatever place comes last, so an older one still on its way must not land after a newer one. A newer
     * place takes the turn of an older one still waiting. Nobody waits for this but the sends themselves.
     * A place passed over takes its timeListened with it: the newer one counts from where that one was read.
     */
    private inner class InOrder {
        private val newest = ConcurrentHashMap<String, Long>()
        private val turns = ConcurrentHashMap<String, Mutex>()

        /** Whether [order] is the newest place read for [key] so far. */
        fun take(key: String, order: Long): Boolean = newest.merge(key, order) { a, b -> maxOf(a, b) } == order

        /** Whether a place of [key] is on its way, or waits to be sent again: the server may still get an older one. */
        fun isBusy(key: String): Boolean = turns[key]?.isLocked == true

        /**
         * [wait] false: at once, for a send the listener waits for. It takes the turn when it is free, so every later
         * send waits for it. Else an older one is on its way and may land after it (beads_adagio-kpl5): it goes anyway,
         * and keeps a place in line behind the older ones until it is done too; then [again] sends the newest place
         * again, which may be one read since that was never sent (no session, for example).
         */
        suspend fun run(
            key: String,
            order: Long,
            wait: Boolean = true,
            again: suspend () -> Unit = {},
            send: suspend () -> Unit,
        ) {
            if (!take(key, order)) return
            val turn = turns.computeIfAbsent(key) { Mutex() }
            if (wait) return turn.withLock { if (newest[key] == order) send() }
            if (turn.tryLock()) return try { send() } finally { turn.unlock() }
            val done = CompletableDeferred<Unit>()
            // Undispatched: in line before any send that starts after this one.
            scope.launch(start = CoroutineStart.UNDISPATCHED) { turn.withLock { done.await(); again() } }
            try { send() } finally { done.complete(Unit) }
        }
    }

    /** To the server, or the offline queue when it can't be reached. */
    private val sends = InOrder()

    /** To the download's manifest. Always waits for its turn, so `again` goes unused here. */
    private val cachedPlaces = InOrder()

    private val FinalState.placeKey get() = placeKey(account, libraryItemId, episodeId)

    /** Also by user: an account edited to another one keeps its ID, but not its places (beads_adagio-umw9). */
    private fun placeKey(account: Account, itemId: String, episodeId: String?) =
        "${account.id}/${queue.userOf(account)}/${progressKey(itemId, episodeId)}"

    private suspend fun reopenSession(now: FinalState, playing: AudiobookTimeline?) {
        try {
            val session = now.api.openPlaybackSession(now.libraryItemId, episodeId = now.episodeId, deviceId = deviceId())
            val reopened = session.id.takeIf { it.isNotEmpty() }
            val isCurrent = withContext(mainDispatcher) {
                (active && timeline === playing).also { if (it) sessionId = reopened }
            }
            if (!isCurrent) { // its last place was sent or queued when it ended
                reopened?.let { now.api.closeSession(it) }
                return
            }
            reopened?.let { now.sync(it) }
            DebugLogger.log("ABS sync: session reopened at ${now.global}s", DebugLogger.Category.PLAYER)
        } catch (_: Exception) {
            // queued already
        }
    }

    /**
     * Mirrors the synced position into the download manifest so offline resume
     * survives process death after the queue drains (bead .1.6, review B1).
     */
    private fun cachePositionToManifest(f: FinalState) {
        val offline = offlineBooks ?: return
        scope.launch {
            cachedPlaces.run(f.placeKey, f.readOrder) {
                placesWrite.withLock {
                    if (f.readOrder > placesDeletedUpTo) runCatching {
                        // As the user who heard it: a session still playing after an edit to another user keeps its own.
                        offline.savePosition(f.account.id, f.libraryItemId, f.episodeId, queue.userOf(f.account), f.global)
                    }
                }
            }
        }
    }

    // ---- Internals -----------------------------------------------------------

    /** [renewUrl] false only right after the server has answered: the token is good. [paused]: it waits there for play. */
    private fun loadFileAt(globalSeconds: Double, renewUrl: Boolean = true, paused: Boolean = false) {
        val tl = timeline ?: return
        val location = tl.locate(globalSeconds) ?: return
        // Offline manifests carry ready-to-play file:// URIs; server sessions
        // carry server-relative paths that need host + token resolution.
        val path = location.file.contentUrl
        val signed = if (path.startsWith("file:")) path else api?.resolveContentUrl(path)?.toString()
        // No token after a refused refresh (beads_adagio-6qeb): the player asks freshFileUrl, which takes a newer
        // stored sign-in or says the session expired, and the book waits at its place.
        val url = signed ?: api?.let { AudiobookshelfUrl.resolve(it.hostBase, path)?.toString() }
        // No address at all (beads_adagio-9m6w, iOS openingFailed): it says so and waits paused at its place; play
        // asks freshFileUrl again.
        if (url == null) {
            DebugLogger.log("ABS loadFileAt: unresolvable content URL", DebugLogger.Category.PLAYER)
            _openFailures.trySend(AudiobookshelfApiException.NoStreamUrl.message.orEmpty()) // never the address
        }
        currentFile = location.file
        lastObservedGlobal = globalSeconds.coerceIn(0.0, tl.totalDuration)
        val source = buildSource(lastObservedGlobal)
        _nowPlaying.value = source
        // Rate is passed per load — libVLC resets it on every media change.
        player.playAudiobookFile(url.orEmpty(), source, (location.fileOffset * 1000).toLong(), speed, renewUrl || signed == null, paused || url == null)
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
            accountId = account?.id,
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

    /** One item's facts, captured so that a sync can run after the state is cleared or another item's. */
    private data class FinalState(
        val api: AudiobookshelfApi,
        val account: Account,
        val sessionId: String?,
        val libraryItemId: String,
        val episodeId: String?,
        val global: Double,
        val timeListened: Double,
        val duration: Double,
        /** When [global] was read. */
        val readAt: Long,
        val readOrder: Long,
    )

    private fun FinalState.update() = AbsProgressUpdate.of(
        libraryItemId = libraryItemId,
        episodeId = episodeId,
        currentTime = global,
        duration = duration,
        isFinished = duration > 0 && isItemEnd(global, duration),
        lastUpdate = readAt,
        readOrder = readOrder,
    )

    private suspend fun FinalState.sync(session: String) {
        queue.sending(update(), account) // before: its answer may be lost after the server took it
        api.syncSession(session, currentTime = global, timeListened = timeListened, duration = duration)
        queue.synced(update(), account)
    }

    private fun finalState(): FinalState? {
        if (!active) return null
        return FinalState(
            api = api ?: return null,
            account = account ?: return null,
            sessionId = sessionId,
            libraryItemId = libraryItemId ?: return null,
            episodeId = episodeId,
            global = lastObservedGlobal,
            timeListened = listenedTo(lastObservedGlobal),
            duration = totalDuration,
            readAt = clock(),
            readOrder = queue.nextReadOrder(),
        )
    }

    private fun captureFinalState(): FinalState? {
        if (!active) return null
        val final = finalState()
        if (ended) deletePlayed()
        active = false
        ended = false
        chosenNext = null
        tickerJob?.cancel()
        final?.let(::remember)
        sessionId = null
        timeline = null
        currentFile = null
        libraryItemId = null
        episodeId = null
        podcastContext = null
        _nowPlaying.value = null
        this.api = null
        return final
    }

    /**
     * [wait] false: see [InOrder.run]. Sent out of turn, the place is sent again once the older sends are done, also
     * when one of them reopened the session this closes. Until then a return to the item resumes from it, see [open].
     * The queue file has it all along, see [syncAt].
     */
    private suspend fun runFinalSync(f: FinalState, wait: Boolean = true) {
        cachePositionToManifest(f) // B1: also on clean finalize
        enqueueFinal(f)
        val again: suspend () -> Unit = {
            // The queue keeps the newest place read: this one, unless a newer one was read meanwhile. A flush may
            // have sent this one before the older one landed.
            enqueueFinal(f)
            runCatching { queue.flush(f.api, f.account) }
        }
        sends.run(f.placeKey, f.readOrder, wait, again) {
            // SessionNotFound too: no point reopening a session we're closing. Queued already.
            f.sessionId?.let { runCatching { f.sync(it) } }
        }
        f.sessionId?.let { f.api.closeSession(it) } // best-effort by contract
    }

    private fun enqueueFinal(f: FinalState) = queue.enqueue(f.update(), f.account)

    /** Auto-delete of the active episode, which has [ended]. Not before it is left: until then a seek goes back into its file. */
    private fun deletePlayed() {
        val showId = libraryItemId ?: return
        val epId = episodeId ?: return
        val played = account ?: return
        val owner = played.id // read now: the next item may be on another account (beads_adagio-j7t6)
        // The account edited to another user since: the copy is that user's now, and not played by them (beads_adagio-y99u).
        if (queue.userOf(currentAccount(played)) != queue.userOf(played)) return
        scope.launch {
            if (shouldAutoDeleteEpisode(finished = true, settingOn = persistenceService?.loadSettings()?.autoDeleteEpisodeAfterPlayed == true)) {
                runCatching { offlineBooks?.deleteEpisode(owner, showId, epId) }
            }
        }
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
            // Opening the next episode again: sent and closed the first time.
            finalState()?.takeUnless { it.sessionId != null && it.sessionId == closedSessionId && it.global == lastSyncedGlobal }?.also {
                lastSyncedGlobal = it.global
                lastSyncAtMs = clock()
                closedSessionId = it.sessionId
                remember(it)
            }
        }
        final?.let { runFinalSync(it, wait = false) } // the next item doesn't wait for a send still on its way
    }

    /** The next item is about to start: sends what was heard of the previous one since [syncPrevious]. */
    private fun finishPrevious(nextAccount: Account, nextItemId: String, nextEpisodeId: String?) {
        // The same episode on another account is another download (beads_adagio-aqd3): the played one still goes.
        if (ended && (account?.id != nextAccount.id || libraryItemId != nextItemId || episodeId != nextEpisodeId)) deletePlayed()
        ended = false
        chosenNext = null
        val final = finalState() ?: return
        remember(final)
        val reopened = final.sessionId != closedSessionId
        // Its place is set anew; on another account or user it is another place (beads_adagio-6ix4, umw9).
        if (final.placeKey == placeKey(nextAccount, nextItemId, nextEpisodeId)) {
            if (reopened) final.sessionId?.let { scope.launch { final.api.closeSession(it) } }
        } else if (reopened || final.global != lastSyncedGlobal) {
            scope.launch {
                runFinalSync(final)
                runCatching { queue.flush(final.api, final.account) } // a closed session takes no more syncs
            }
        }
    }
}
