package com.adagiostream.android.ui.screens.podcasts

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AbsEpisode
import com.adagiostream.android.service.audiobookshelf.AbsMediaProgress
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeEntry
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeOrder
import com.adagiostream.android.service.audiobookshelf.PodcastPlaybackContext
import com.adagiostream.android.service.audiobookshelf.PodcastProgressHydrator
import com.adagiostream.android.service.audiobookshelf.PodcastShow
import com.adagiostream.android.service.audiobookshelf.partitionItemsInProgress
import com.adagiostream.android.service.audiobookshelf.sortedEpisodes
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.PodcastPlaybackLauncher
import com.adagiostream.android.ui.screens.audiobooks.AbsLoadState
import com.adagiostream.android.ui.screens.audiobooks.ActiveAbsAccount
import com.adagiostream.android.ui.screens.audiobooks.userMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

/**
 * ViewModel for one podcast library (beads_adagio-59p.2.1): the By Show grid,
 * the Recent Episodes flat list, and the Continue Listening episode shelf.
 *
 * Shows come from `GET /api/libraries/{id}/items` (minified, title-sorted
 * server-side). Recent Episodes needs each show's `media.episodes[]`, which
 * only the EXPANDED item detail carries — so it fetches `GET /api/items/{id}`
 * per show, bounded-parallel, cached per show for the screen's lifetime.
 *
 * Episode progress is hydrated on demand as rows become visible — see
 * [PodcastProgressHydrator].
 */
@HiltViewModel
class PodcastLibraryViewModel @Inject constructor(
    accountRepository: AccountRepository,
    apiProvider: AudiobookshelfApiProvider,
    private val playback: AudiobookPlaybackCoordinator,
    private val persistenceService: PersistenceService,
    private val playbackLauncher: PodcastPlaybackLauncher,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /** The library whose shows this screen shows: the nav arg, or the new account's after a switch. */
    var libraryId: String = savedStateHandle["libraryId"] ?: ""
        private set

    /** Set by an account switch: the next load checks [libraryId] is the new account's. */
    private var checkLibrary = false

    /** The two browse modes, mirroring iOS's By Show | Recent Episodes menu. */
    enum class BrowseMode(val displayName: String) {
        BY_SHOW("By Show"),
        RECENT("Recent Episodes"),
    }

    private val active: ActiveAbsAccount = ActiveAbsAccount(viewModelScope, accountRepository, apiProvider) {
        // Spinner, no old rows to tap, then the new account's shows (beads_adagio-et6b).
        _shows.value = emptyList()
        _recentEpisodes.value = emptyList()
        _continueListening.value = emptyList()
        _showsState.value = AbsLoadState.Idle
        _recentState.value = AbsLoadState.Idle
        showEpisodesCache.clear()
        hydrator.clear()
        checkLibrary = true
        load()
    }
    val api: StateFlow<AudiobookshelfApi?> = active.api

    private val _browseMode = MutableStateFlow(BrowseMode.BY_SHOW)
    val browseMode: StateFlow<BrowseMode> = _browseMode.asStateFlow()

    private val _shows = MutableStateFlow<List<PodcastShow>>(emptyList())
    val shows: StateFlow<List<PodcastShow>> = _shows.asStateFlow()

    private val _showsState = MutableStateFlow<AbsLoadState>(AbsLoadState.Idle)
    val showsState: StateFlow<AbsLoadState> = _showsState.asStateFlow()

    private val _recentEpisodes = MutableStateFlow<List<PodcastEpisodeEntry>>(emptyList())

    /**
     * Every show's episodes flattened for the Recent Episodes mode: each show
     * internally sorted per the episode-order setting, shows folded together
     * in show-list order. Episodes are GROUPED BY SHOW, not interleaved
     * chronologically across shows — the same known iOS limitation
     * (`PodcastRecentEpisodes.aggregate`), accepted per the epic. True
     * cross-show ordering would flatten first then sort the whole set.
     */
    val recentEpisodes: StateFlow<List<PodcastEpisodeEntry>> = _recentEpisodes.asStateFlow()

    private val _recentState = MutableStateFlow<AbsLoadState>(AbsLoadState.Idle)
    val recentState: StateFlow<AbsLoadState> = _recentState.asStateFlow()

    private val _continueListening = MutableStateFlow<List<PodcastEpisodeEntry>>(emptyList())

    /** In-progress podcast episodes for the shelf, server order (most recent
     *  first) — the episode half of [partitionItemsInProgress]. */
    val continueListening: StateFlow<List<PodcastEpisodeEntry>> = _continueListening.asStateFlow()

    // The persisted episode-order setting, refreshed per load. Internal — the
    // UI reads order via the already-sorted episode lists, not this flow.
    private val _episodeOrder = MutableStateFlow(PodcastEpisodeOrder.NEWEST_FIRST)

    private val hydrator: PodcastProgressHydrator = PodcastProgressHydrator(
        fetch = { itemId, episodeId ->
            val api = active.api.value ?: throw IllegalStateException("No Audiobookshelf API")
            api.getEpisodeProgress(itemId, episodeId)
        },
    )

    /** Hydrated per-episode progress keyed by [PodcastProgressHydrator.key].
     *  Absent key = not yet hydrated. */
    val episodeProgress: StateFlow<Map<String, AbsMediaProgress?>> = hydrator.progress

    /** Expanded show details fetched for Recent Episodes, cached per show id
     *  so re-entering the mode doesn't refetch. Concurrent: detail fetches
     *  resume on IO threads under tests' unconfined dispatcher. */
    private val showEpisodesCache = java.util.concurrent.ConcurrentHashMap<String, List<AbsEpisode>>()


    fun setBrowseMode(mode: BrowseMode) {
        _browseMode.value = mode
        if (mode == BrowseMode.RECENT && _recentState.value == AbsLoadState.Idle) {
            loadRecentEpisodes()
        }
    }

    /** Loads the show list and (best-effort) the Continue Listening shelf. */
    fun load() {
        val api = active.api.value ?: return
        if (_showsState.value is AbsLoadState.Loading) return

        active.launch {
            _episodeOrder.value = persistenceService.loadSettings().podcastEpisodeSortOrder
            _showsState.value = AbsLoadState.Loading
            try {
                if (checkLibrary) {
                    // The old account's library may not be on this server: keep it if it is, else its first podcast library.
                    val podcasts = api.getLibraries().filter { it.isPodcast }
                    val library = podcasts.firstOrNull { it.id == libraryId } ?: podcasts.firstOrNull()
                    if (library == null) {
                        showsFailed(AbsLoadState.Empty)
                        return@launch
                    }
                    libraryId = library.id
                    checkLibrary = false
                }
                val items = api.getLibraryItems(libraryId)
                val shows = items.mapNotNull { PodcastShow.from(it, libraryIdFallback = libraryId) }
                _shows.value = shows
                _showsState.value = if (shows.isEmpty()) AbsLoadState.Empty else AbsLoadState.Loaded
                // After a switch in Recent mode, the new account's episodes follow its shows.
                if (_browseMode.value == BrowseMode.RECENT && _recentState.value == AbsLoadState.Idle) loadRecentEpisodes()
            } catch (e: CancellationException) {
                throw e // an account switch: the new account's load owns the state now
            } catch (e: AudiobookshelfApiException) {
                showsFailed(AbsLoadState.Error(e.userMessage))
            } catch (e: Exception) {
                showsFailed(AbsLoadState.Error(loadErrorMessage(e)))
            }
        }
        // The shelf is SERVER-WIDE (items-in-progress spans all libraries),
        // matching the audiobooks shelf. Best-effort: a failure leaves it
        // empty and never blocks the show grid.
        active.launch {
            _continueListening.value = try {
                partitionItemsInProgress(api.getItemsInProgress()).episodes
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    /** The show list ended Empty or failed: Recent, waiting on it after a switch, ends the same way, not spinning. */
    private fun showsFailed(state: AbsLoadState) {
        _showsState.value = state
        if (_browseMode.value == BrowseMode.RECENT && _recentState.value == AbsLoadState.Idle) _recentState.value = state
    }

    /**
     * Loads the Recent Episodes list: one expanded item fetch per show,
     * bounded to [DETAIL_FETCH_CONCURRENCY] in flight (ceiling: a library of
     * N shows costs N requests total, first entry only — results are cached).
     * Requires the show list; called lazily on first switch to
     * [BrowseMode.RECENT].
     */
    fun loadRecentEpisodes() {
        val api = active.api.value ?: return
        if (_recentState.value is AbsLoadState.Loading) return

        active.launch {
            _recentState.value = AbsLoadState.Loading
            playback.sendAllQueuedPlaces() // first, so the list shows them sent (beads_adagio-xgsk)
            try {
                // Shows may still be loading on a fast mode switch — reuse
                // the already-fetched list or fetch it here.
                val shows = _shows.value.ifEmpty {
                    api.getLibraryItems(libraryId)
                        .mapNotNull { PodcastShow.from(it, libraryIdFallback = libraryId) }
                }
                val order = _episodeOrder.value
                val semaphore = Semaphore(DETAIL_FETCH_CONCURRENCY)
                val perShow = coroutineScope {
                    shows.map { show ->
                        async {
                            val episodes = showEpisodesCache[show.id] ?: semaphore.withPermit {
                                (api.getItem(show.id).media?.episodes ?: emptyList())
                                    .also { showEpisodesCache[show.id] = it }
                            }
                            sortedEpisodes(episodes, order).map { episode ->
                                PodcastEpisodeEntry(
                                    episode = episode,
                                    showLibraryItemId = show.id,
                                    showTitle = show.title,
                                )
                            }
                        }
                    }.awaitAll()
                }
                val flattened = perShow.flatten()
                _recentEpisodes.value = flattened
                _recentState.value =
                    if (flattened.isEmpty()) AbsLoadState.Empty else AbsLoadState.Loaded
            } catch (e: CancellationException) {
                throw e
            } catch (e: AudiobookshelfApiException) {
                _recentState.value = AbsLoadState.Error(e.userMessage)
            } catch (e: Exception) {
                _recentState.value = AbsLoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /**
     * Row-visibility hook: LazyColumn composes only visible rows, so each
     * row's first composition requests its own hydration. The hydrator
     * dedupes and bounds concurrency — scrolling back over hydrated rows
     * costs nothing.
     */
    fun onEpisodeVisible(showLibraryItemId: String, episodeId: String) {
        active.launch {
            hydrator.hydrate(listOf(showLibraryItemId to episodeId))
        }
    }

    /**
     * Plays an episode from the Continue Listening shelf or the Recent
     * Episodes list (beads_adagio-59p.2.2). When the show's episode list is
     * already cached (Recent mode fetched it) the full auto-play context goes
     * along; otherwise the coordinator fetches the show detail itself.
     */
    fun playEpisode(entry: PodcastEpisodeEntry) {
        val account = active.account ?: return
        val context = showEpisodesCache[entry.showLibraryItemId]?.let { episodes ->
            PodcastPlaybackContext(
                libraryItemId = entry.showLibraryItemId,
                showTitle = entry.showTitle,
                episodes = episodes,
                order = _episodeOrder.value,
            )
        }
        val listPlace = episodeProgress.value[PodcastProgressHydrator.key(entry.showLibraryItemId, entry.episode.id)]
        playbackLauncher.play(account, entry.showLibraryItemId, entry.episode.id, context, listPlace) // outlives this screen
    }

    /** Resets the show list to Idle and reloads (shelf included). */
    fun retry() {
        _showsState.value = AbsLoadState.Idle
        load()
    }

    /** Resets Recent Episodes to Idle and reloads. */
    fun retryRecent() {
        _recentState.value = AbsLoadState.Idle
        // After a switch the library is not settled yet: the show load settles it, then loads Recent.
        if (checkLibrary) retry() else loadRecentEpisodes()
    }

    companion object {
        /** Max concurrent expanded-item fetches for Recent Episodes. */
        private const val DETAIL_FETCH_CONCURRENCY = 4
    }
}
