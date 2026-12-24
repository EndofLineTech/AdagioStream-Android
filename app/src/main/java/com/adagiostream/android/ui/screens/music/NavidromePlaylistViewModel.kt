package com.adagiostream.android.ui.screens.music

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.starScope
import com.adagiostream.android.service.library.withStar
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.serverText
import com.adagiostream.android.service.navidrome.userMessage
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.navidrome.NavidromePlaylist
import com.adagiostream.android.service.navidrome.StarTarget
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for Navidrome playlist browse, play, and editing (baw.4.2 / baw.4.3).
 *
 * Drives:
 *  - [NavidromePlaylistListScreen] — list of all server-side playlists.
 *  - [NavidromePlaylistDetailScreen] — tracks for one playlist + "Play All".
 *  - [AddToPlaylistSheet] — inline "add to playlist" from album/genre/search rows.
 *
 * NAMING: [NavidromePlaylist] is intentionally distinct from the IPTV M3U
 * [CustomPlaylist] system.  These two playlist concepts are entirely separate
 * and must never be mixed.
 *
 * CRUD (baw.4.3):
 *  - Rename, delete and remove-track are optimistic — local state updates immediately.
 *  - On API error [playlistEditError] says what failed. Only the failed rename or delete
 *    is put back; a failed remove-track reloads the playlist from the server instead (the
 *    server may have applied it).
 *  - Edits run in a scope that outlives this ViewModel, so leaving a screen never abandons one.
 *  - Remove-track works out the position from the server's list just before sending,
 *    so an out-of-date screen never removes the wrong song.
 */
@HiltViewModel
class NavidromePlaylistViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val navidromeApiFactory: NavidromeApiFactory,
    private val musicPlaybackCoordinator: MusicPlaybackCoordinator,
    private val persistenceService: PersistenceService,
    private val libraryRepository: MusicLibraryRepository,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {

    /**
     * The API for network playlist browse/CRUD — `null` when Offline Mode is on
     * (baw.12/baw.17), so loads and edits no-op without firing a request even
     * from a back-stack screen. The play bridge intentionally bypasses this gate
     * (playback of downloaded tracks stays allowed offline).
     */
    private fun browseApi(): NavidromeApi? =
        if (persistenceService.settings.value.offlineMode) null else _api.value

    // -------------------------------------------------------------------------
    // LoadState — same shape as NavidromeLibraryViewModel.LoadState
    // -------------------------------------------------------------------------

    sealed class LoadState {
        object Idle : LoadState()
        object Loading : LoadState()
        object Loaded : LoadState()
        object Empty : LoadState()
        data class Error(val message: String) : LoadState()
    }

    // -------------------------------------------------------------------------
    // API resolution
    // -------------------------------------------------------------------------

    private val _api = MutableStateFlow<NavidromeApi?>(null)

    /** Account the current [_api] belongs to; star changes from another account are ignored (beads_adagio-x32). */
    private var starScope: String? = null
    val api: StateFlow<NavidromeApi?> = _api.asStateFlow()

    private val _leaveDetail = MutableStateFlow(false)

    /**
     * True once the account changed under an open playlist: the detail screen leaves, and
     * [loadPlaylistDetail] no longer loads, so the old account's playlist id is never sent
     * to the new account's server (PR #123 review).
     */
    val leaveDetail: StateFlow<Boolean> = _leaveDetail.asStateFlow()

    /** True while [this] is still the account's API; work for an older one must not touch the screen. */
    private fun NavidromeApi.isCurrent() = _api.value === this
    /** The Subsonic account [_api] was made for; null when none. */
    private var account: AccountType.Subsonic? = null

    /** Drops every list and playlist loaded for the previous account; loads still in flight are ignored. */
    private fun forgetLoaded() {
        listLoad?.cancel()
        _playlists.value = emptyList()
        _playlistsState.value = LoadState.Idle
        detailGen++
        _selectedPlaylist.value = null
        _playlistTracks.value = emptyList()
        _playlistDetailState.value = LoadState.Idle
        _leaveDetail.value = true
        _playlistEditError.value = null
        pendingEditErrors.clear()
        _starError.value = null
        starsInFlight.clear()
        _isRemovingTrack.value = false
        _isDeletingPlaylist.value = false
        _deletedPlaylistId.value = null
    }

    init {
        viewModelScope.launch {
            accountRepository.accounts.collect { accounts ->
                val enabled = accounts.filter { it.isEnabled }.firstOrNull { it.type is AccountType.Subsonic }
                val subsonic = enabled?.type as? AccountType.Subsonic
                if (subsonic == account) return@collect
                // Another account (or none): nothing loaded for the old one may stay, or a tap
                // would send its playlist ids to the new server (PR #123 review).
                if (account != null) forgetLoaded()
                // First account after a restore: a detail screen saved under another account, or
                // this one edited to another server or user while the app was gone, must leave,
                // not load its id here. Only a hash is saved ([playlistAccountKey]).
                if (enabled != null) {
                    val key = playlistAccountKey(enabled)
                    val saved = savedStateHandle.get<String>(PLAYLIST_ACCOUNT_KEY)
                    if (account == null && saved != null && saved != key) _leaveDetail.value = true
                    savedStateHandle[PLAYLIST_ACCOUNT_KEY] = key
                }
                account = subsonic
                starScope = subsonic?.starScope
                _api.value = subsonic?.let { s ->
                    navidromeApiFactory.create(s.host, s.username, s.password)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Playlist list state
    // -------------------------------------------------------------------------

    private val _playlists = MutableStateFlow<List<NavidromePlaylist>>(emptyList())
    val playlists: StateFlow<List<NavidromePlaylist>> = _playlists.asStateFlow()

    private val _playlistsState = MutableStateFlow<LoadState>(LoadState.Idle)
    val playlistsState: StateFlow<LoadState> = _playlistsState.asStateFlow()

    private var listLoad: Job? = null

    /**
     * Loads all playlists from the active Navidrome API.
     *
     * Results are sorted alphabetically by name.  Guards against concurrent loads.
     * A list already shown stays on screen while it is refreshed: the list screen
     * reloads each time it shows, so a playlist deleted from its detail screen goes
     * (iOS reloads the list after a delete).
     */
    fun loadPlaylists(): Job? {
        val currentApi = browseApi() ?: return null
        if (listLoad?.isActive == true) return listLoad
        return viewModelScope.launch { loadPlaylistsInternal(currentApi) }.also { listLoad = it }
    }

    fun retryPlaylists() {
        _playlistsState.value = LoadState.Idle
        loadPlaylists()
    }

    // -------------------------------------------------------------------------
    // Playlist detail state
    // -------------------------------------------------------------------------

    private val _selectedPlaylist = MutableStateFlow<NavidromePlaylist?>(null)
    val selectedPlaylist: StateFlow<NavidromePlaylist?> = _selectedPlaylist.asStateFlow()

    private val _playlistTracks = MutableStateFlow<List<Track>>(emptyList())
    val playlistTracks: StateFlow<List<Track>> = _playlistTracks.asStateFlow()

    // A track starred on another screen reaches this list through the repository (beads_adagio-x32).
    init {
        viewModelScope.launch {
            libraryRepository.starChanges.collect { c ->
                if (c.scope != starScope) return@collect
                _playlistTracks.update { l -> l.map { it.withStar(c) } }
            }
        }
    }

    /**
     * Bumped by every playlist load and reload; an answer is shown only if nothing newer started
     * meanwhile, so the screen does not fall back to an older list. Display only: [removeTrackAt]
     * checks the server's list itself, so a stale screen can no longer remove the wrong song.
     */
    private var detailGen = 0

    private val _playlistDetailState = MutableStateFlow<LoadState>(LoadState.Idle)
    val playlistDetailState: StateFlow<LoadState> = _playlistDetailState.asStateFlow()

    /**
     * Loads tracks for [playlist] from `getPlaylist`.
     *
     * No-ops when [playlist] is already the loaded playlist (avoids redundant
     * reloads on recomposition).  Guards against concurrent loads.
     */
    fun loadPlaylistDetail(playlist: NavidromePlaylist) {
        if (_selectedPlaylist.value?.id == playlist.id &&
            _playlistDetailState.value == LoadState.Loaded
        ) return
        if (_leaveDetail.value) return
        val currentApi = browseApi() ?: return
        if (_playlistDetailState.value is LoadState.Loading) return

        viewModelScope.launch {
            val gen = ++detailGen
            _selectedPlaylist.value = playlist
            _playlistTracks.value = emptyList()
            _playlistDetailState.value = LoadState.Loading
            try {
                val (updatedPlaylist, tracks) = currentApi.getPlaylist(playlist.id)
                if (gen != detailGen) return@launch
                _selectedPlaylist.value = updatedPlaylist
                _playlistTracks.value = tracks
                _playlistDetailState.value =
                    if (tracks.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                if (gen == detailGen) _playlistDetailState.value = LoadState.Error(e.userMessage(currentApi))
            } catch (e: Exception) {
                if (gen == detailGen) _playlistDetailState.value = LoadState.Error(loadErrorMessage(e, currentApi))
            }
        }
    }

    fun retryPlaylistDetail() {
        val playlist = _selectedPlaylist.value ?: return
        _playlistDetailState.value = LoadState.Idle
        loadPlaylistDetail(playlist)
    }

    // -------------------------------------------------------------------------
    // Playlist → play bridge (baw.4.2 + E3 coordinator reuse)
    // -------------------------------------------------------------------------

    /**
     * Starts playback from a tapped playlist track (baw.4.2).
     *
     * Enqueues the WHOLE playlist track list and starts from the tapped index,
     * so auto-advance works immediately.  Mirrors [NavidromeLibraryViewModel.playTrack].
     *
     * No-op when no API is configured or the track is not in the current list.
     */
    fun playPlaylistTrack(track: Track) {
        val currentApi = _api.value ?: return
        val tracks = _playlistTracks.value
        val startIndex = tracks.indexOfFirst { it.id == track.id }
        if (startIndex < 0) return
        musicPlaybackCoordinator.playAlbum(
            tracks = tracks,
            startIndex = startIndex,
            api = currentApi,
            albumTitle = _selectedPlaylist.value?.name,
        )
    }

    /**
     * Optimistically toggles [track]'s Navidrome star, reverting on failure
     * (beads_adagio-4ik). Mirrors [NavidromeLibraryViewModel.toggleStar].
     */
    fun toggleStar(track: Track) {
        if (persistenceService.settings.value.offlineMode) {
            _starError.value = STAR_OFFLINE_MESSAGE
            return
        }
        val currentApi = _api.value ?: return
        val scope = starScope ?: return
        if (!starsInFlight.add(track.id)) return
        val wasStarred = track.starred ?: false
        fun apply(starred: Boolean) {
            _playlistTracks.value = _playlistTracks.value.map { if (it.id == track.id) it.copy(starred = starred) else it }
        }
        apply(!wasStarred)
        viewModelScope.launch {
            try {
                if (wasStarred) currentApi.unstar(track.id, StarTarget.SONG) else currentApi.star(track.id, StarTarget.SONG)
                libraryRepository.setStarred(scope, StarTarget.SONG, track.id, !wasStarred)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!currentApi.isCurrent()) return@launch // the account changed: its tracks are gone
                apply(wasStarred)
                _starError.value = (e as? NavidromeApiException)?.userMessage(currentApi) ?: STAR_FAILED_MESSAGE
            } finally {
                starsInFlight.remove(track.id)
            }
        }
    }

    private val _starError = MutableStateFlow<String?>(null)

    /** Message of the last failed star toggle, shown as an alert; null when none. */
    val starError: StateFlow<String?> = _starError.asStateFlow()

    fun clearStarError() {
        _starError.value = null
    }

    /** Track ids with a star request in flight — further taps are ignored until it settles. */
    private val starsInFlight = mutableSetOf<String>()

    /** Plays the playlist from the first track. */
    fun playAllPlaylistTracks() {
        val first = _playlistTracks.value.firstOrNull() ?: return
        playPlaylistTrack(first)
    }

    // -------------------------------------------------------------------------
    // Playlist CRUD (baw.4.3)
    // -------------------------------------------------------------------------

    private val _playlistEditError = MutableStateFlow<String?>(null)

    /**
     * Message of the oldest failed playlist edit not yet dismissed, shown by the screen
     * as iOS's "Error" alert ([PlaylistEditErrorDialog]); null when none. Never holds
     * the server address or login (beads_adagio-n0jg, -5piu, -mod1, -qvab).
     */
    val playlistEditError: StateFlow<String?> = _playlistEditError.asStateFlow()

    /** Messages waiting behind the one shown, so a second failure is not lost (beads_adagio-qvab). */
    private val pendingEditErrors = ArrayDeque<String>()

    private fun showEditError(message: String) {
        when {
            _playlistEditError.value == null -> _playlistEditError.value = message
            message != _playlistEditError.value && message !in pendingEditErrors -> pendingEditErrors.addLast(message)
        }
    }

    /** Dismisses the shown message; the next one waiting, if any, shows instead. */
    fun clearPlaylistEditError() {
        _playlistEditError.value = pendingEditErrors.removeFirstOrNull()
    }

    /**
     * Cancelled only with the process, never with this ViewModel: an edit that was sent
     * finishes even when the user leaves the screen or sheet that asked for it
     * (beads_adagio-qvab). Internal so tests can cancel it.
     */
    internal val editJob = SupervisorJob()
    private val editScope = CoroutineScope(editJob + Dispatchers.Main.immediate)

    /**
     * Runs one playlist edit in [editScope], so it outlives the sheet or screen that
     * asked for it. [optimistic] runs first, only when a request will be sent.
     * Completes with true on success; on failure runs [onError], which undoes only this edit,
     * then shows iOS's [fallback] (unless the error says more), both only while the account is still current.
     * Offline Mode or no enabled account: no request, a message, and false.
     */
    private fun edit(
        fallback: String,
        optimistic: () -> Unit = {},
        onError: suspend (NavidromeApi) -> Unit = {},
        block: suspend (NavidromeApi) -> Unit,
    ): Deferred<Boolean> {
        val currentApi = browseApi()
        if (currentApi == null) {
            showEditError(if (persistenceService.settings.value.offlineMode) PLAYLIST_OFFLINE_MESSAGE else fallback)
            return CompletableDeferred(false)
        }
        optimistic()
        return editScope.async {
            try {
                block(currentApi)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Undo and report only while it is still this account's screen (PR #123 review).
                if (currentApi.isCurrent()) {
                    // Undo first: the screen reacts to the message, and must not see it beside the optimistic state.
                    // onError may suspend (a reload), so check again: the user may have switched accounts meanwhile.
                    onError(currentApi)
                    if (currentApi.isCurrent()) showEditError(playlistEditMessage(e, fallback, currentApi))
                }
                false
            }
        }
    }

    /**
     * Creates a playlist named [name] holding [songIds], then refreshes the list
     * (baw.4.3). The add-to-playlist sheet passes the song, like iOS.
     */
    fun createPlaylist(name: String, songIds: List<String> = emptyList()): Deferred<Boolean> =
        edit("Failed to create playlist.") { api ->
            api.createPlaylist(name, songIds)
            // Refresh list from server so the new playlist appears with its real id.
            loadPlaylistsInternal(api)
        }

    /** Sets the name of playlist [id] wherever it is shown, if it is now [from] (any name when null). */
    private fun showName(id: String, to: String, from: String? = null) {
        fun NavidromePlaylist.renamed() = if (this.id == id && (from == null || name == from)) copy(name = to) else this
        _playlists.update { l -> l.map { it.renamed() }.sortedBy { it.name.lowercase() } }
        _selectedPlaylist.update { it?.renamed() }
    }

    /**
     * Renames [playlist] to [newName] with an optimistic local update (baw.4.3).
     *
     * On success the new name is set again, in case a reload meanwhile brought back the
     * old one. On API error only the name is put back, and only where it is still
     * [newName], so newer changes (a reload, another edit) stay (beads_adagio-qvab).
     */
    fun renamePlaylist(playlist: NavidromePlaylist, newName: String): Deferred<Boolean> =
        edit(
            "Failed to rename playlist.",
            optimistic = { showName(playlist.id, newName) },
            onError = { showName(playlist.id, playlist.name, from = newName) },
        ) { api ->
            api.updatePlaylist(id = playlist.id, name = newName)
            if (api.isCurrent()) showName(playlist.id, newName)
        }

    private val _isDeletingPlaylist = MutableStateFlow(false)

    /** True while a delete is in flight; the detail screen shows it busy and blocks a second delete. */
    val isDeletingPlaylist: StateFlow<Boolean> = _isDeletingPlaylist.asStateFlow()

    private val _deletedPlaylistId = MutableStateFlow<String?>(null)

    /**
     * Id of the playlist the server deleted; its detail screen leaves when it sees it.
     * Kept here, not in the screen, so it still leaves after a rotation (beads_adagio-qvab).
     */
    val deletedPlaylistId: StateFlow<String?> = _deletedPlaylistId.asStateFlow()

    /**
     * Deletes [playlist] with an optimistic local removal (baw.4.3).
     *
     * On API error only this playlist is put back and the error is shown.
     */
    fun deletePlaylist(playlist: NavidromePlaylist): Deferred<Boolean> = edit(
        "Failed to delete playlist.",
        optimistic = {
            _isDeletingPlaylist.value = true
            _playlists.value = _playlists.value.filter { it.id != playlist.id }
            if (_playlists.value.isEmpty()) _playlistsState.value = LoadState.Empty
        },
        onError = {
            _playlists.update { l -> if (l.any { it.id == playlist.id }) l else (l + playlist).sortedBy { it.name.lowercase() } }
            if (_playlistsState.value == LoadState.Empty) _playlistsState.value = LoadState.Loaded
        },
    ) { api ->
        api.deletePlaylist(playlist.id)
        if (api.isCurrent()) _deletedPlaylistId.value = playlist.id
    }.also { it.invokeOnCompletion { _isDeletingPlaylist.value = false } }

    /**
     * Adds [trackId] to playlist [playlistId] via a `updatePlaylist` call (baw.4.3),
     * then reloads that playlist if it is the open one (iOS). Completes with false
     * and sets [playlistEditError] on failure (beads_adagio-n0jg).
     */
    fun addTrackToPlaylist(playlistId: String, trackId: String): Deferred<Boolean> =
        edit("Failed to add track to playlist.") { api ->
            api.updatePlaylist(id = playlistId, songIdsToAdd = listOf(trackId))
            if (_selectedPlaylist.value?.id == playlistId) reloadPlaylistDetail(api, playlistId)
        }

    private val _isRemovingTrack = MutableStateFlow(false)

    /**
     * True while a [removeTrackAt] call is in flight (baw.16); the UI disables
     * "Remove from Playlist" meanwhile. Needed for correctness: a second removal
     * could change the server's list between the first one's check and its send.
     */
    val isRemovingTrack: StateFlow<Boolean> = _isRemovingTrack.asStateFlow()

    /**
     * Removes the tapped row — position [index] on screen, song [songId] — from
     * [playlist] (baw.9.2). [drawn] is the song IDs of the rows the screen drew,
     * so the check below compares the server with what the user saw.
     *
     * `updatePlaylist` removes by position (`songIndexToRemove`), and the list on
     * screen can be out of date (another client, an overlapping reload). So just
     * before sending, the playlist is fetched and compared. If it matches [drawn],
     * the tapped [index] is sent (so the tapped copy of a song that is in it twice goes).
     * If it changed, the song's new position is sent only if [songId] is in both
     * [drawn] and the server's list exactly once. Otherwise nothing is sent: the
     * user is told the playlist changed and it is reloaded (PR #107 reviews, P1).
     * A tap on a row [drawn] does not hold, or a failed fetch, sends nothing either.
     *
     * Navidrome before 0.65 leaves missing files and songs from libraries the user
     * can't see out of `getPlaylist` but counts them in `songIndexToRemove`, so a
     * position could hit a hidden song (fixed in 0.65.0, navidrome PR #6468); 0.55-0.60
     * instead drop every hidden song on any update. On those servers, if `getPlaylists`'
     * stored count differs from the songs shown, nothing is sent and
     * [PLAYLIST_HIDDEN_SONGS_MESSAGE] says why (beads_adagio-s55f, see [hiddenSongsRefusal]).
     *
     * Not covered: another client changing the playlist between the check and the
     * send, or between the `getPlaylist` and `getPlaylists` reads (they are not one
     * snapshot, so a removal elsewhere in between can make the counts match while a
     * song is hidden). Subsonic has no conditional update, so that gap cannot be closed here.
     *
     * The row goes at once; afterwards, and after any failure, the playlist is
     * reloaded from the server, never put back (the server may have applied a
     * removal whose answer was lost). Ignored while a removal is in flight.
     */
    fun removeTrackAt(
        playlist: NavidromePlaylist,
        index: Int,
        songId: String,
        drawn: List<String> = _playlistTracks.value.map { it.id },
    ) {
        if (_isRemovingTrack.value) return
        val tapped = drawn.getOrNull(index) == songId
        edit(
            "Failed to remove track.",
            optimistic = {
                _isRemovingTrack.value = true
                val shown = _playlistTracks.value
                if (tapped && shown.map { it.id } == drawn) _playlistTracks.value = shown.toMutableList().apply { removeAt(index) }
            },
            onError = { api -> reloadPlaylistDetail(api, playlist.id) },
        ) { api ->
            val refusal = if (!tapped) PLAYLIST_CHANGED_MESSAGE else {
                val (fetched, tracks) = api.getPlaylist(playlist.id)
                val onServer = tracks.map { it.id }
                hiddenSongsRefusal(api, fetched, onServer.size) ?: run {
                    val position = when {
                        // Unchanged: the tapped row is exactly the row on the server.
                        onServer == drawn && onServer.getOrNull(index) == songId -> index
                        // Changed: only a song that is in both lists exactly once can be found again.
                        drawn.count { it == songId } == 1 && onServer.count { it == songId } == 1 -> onServer.indexOf(songId)
                        else -> return@run PLAYLIST_CHANGED_MESSAGE
                    }
                    api.updatePlaylist(id = playlist.id, indicesToRemove = listOf(position))
                    null
                }
            }
            if (refusal != null && api.isCurrent()) showEditError(refusal)
            reloadPlaylistDetail(api, playlist.id)
        }.invokeOnCompletion { _isRemovingTrack.value = false }
    }

    /**
     * Why a remove must not be sent because of songs `getPlaylist` hid, or null if it may.
     * Only Navidrome before 0.65 hides them ([navidromeHidesSongsFromIndex]; a Navidrome
     * answer with no version counts as old). [fetched]'s own songCount cannot tell (it is
     * the number shown, navidrome model/playlist.go refreshStats); `getPlaylists` reads the
     * stored count, which counts every entry. A playlist `getPlaylists` no longer lists
     * was changed elsewhere (deleted, or made private by another user).
     */
    private suspend fun hiddenSongsRefusal(api: NavidromeApi, fetched: NavidromePlaylist, shown: Int): String? {
        val version = fetched.navidromeVersion ?: return null
        if (!navidromeHidesSongsFromIndex(version)) return null
        val stored = api.getPlaylists().firstOrNull { it.id == fetched.id } ?: return PLAYLIST_CHANGED_MESSAGE
        return PLAYLIST_HIDDEN_SONGS_MESSAGE.takeIf { stored.songCount != shown }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /**
     * Reloads the open playlist after an edit (iOS `loadPlaylist`). A failed reload
     * shows on the detail screen as a load error and empties the list, so no stale
     * row is left to remove by index.
     */
    private suspend fun reloadPlaylistDetail(currentApi: NavidromeApi, id: String) {
        // Only the open playlist: a remove on A that answers after B was opened must not show A's rows in B.
        if (_selectedPlaylist.value?.id != id || !currentApi.isCurrent()) return
        val gen = ++detailGen
        fun stale() = gen != detailGen || _selectedPlaylist.value?.id != id || !currentApi.isCurrent()
        try {
            val (updatedPlaylist, tracks) = currentApi.getPlaylist(id)
            if (stale()) return
            _selectedPlaylist.value = updatedPlaylist
            _playlistTracks.value = tracks
            _playlistDetailState.value = if (tracks.isEmpty()) LoadState.Empty else LoadState.Loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stale()) return
            _playlistTracks.value = emptyList()
            _playlistDetailState.value =
                LoadState.Error((e as? NavidromeApiException)?.userMessage(currentApi) ?: loadErrorMessage(e, currentApi))
        }
    }

    /**
     * Internal load that uses an already-resolved [currentApi]. A list already shown stays
     * shown while it loads, and stays if the refresh fails: the error then comes as the
     * "Error" alert instead of replacing the list (PR #123 review).
     */
    private suspend fun loadPlaylistsInternal(currentApi: NavidromeApi) {
        if (!currentApi.isCurrent()) return // never mark the new account's list Loading for the old one
        val shown = _playlistsState.value == LoadState.Loaded || _playlistsState.value == LoadState.Empty
        if (!shown) _playlistsState.value = LoadState.Loading
        try {
            val loaded = currentApi.getPlaylists()
                .sortedBy { it.name.lowercase() }
            if (!currentApi.isCurrent()) return // the account changed meanwhile
            _playlists.value = loaded
            _playlistsState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!currentApi.isCurrent()) return
            val message = (e as? NavidromeApiException)?.userMessage(currentApi) ?: loadErrorMessage(e, currentApi)
            if (shown) showEditError(message) else _playlistsState.value = LoadState.Error(message)
        }
    }
}

/** SavedStateHandle key holding [playlistAccountKey] of the account the ViewModel was made for. */
internal const val PLAYLIST_ACCOUNT_KEY = "playlistAccountId"

/**
 * What the playlist ViewModel saves to know, after a restore, whether it is still the same
 * account on the same server: a SHA-256 hex of the account id, host and user name. Editing
 * an account keeps its id, so the id alone is not enough; the hash keeps the host and user
 * name out of saved state, which is written to disk (PR #123 review).
 */
internal fun playlistAccountKey(account: Account): String {
    val subsonic = account.type as? AccountType.Subsonic
    val text = "${account.id}|${subsonic?.host}|${subsonic?.username}"
    return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }
}

internal const val PLAYLIST_CHANGED_MESSAGE = "The playlist changed. It has been reloaded."

internal const val PLAYLIST_HIDDEN_SONGS_MESSAGE =
    "This playlist has songs the server can't play, so songs can't be removed here. Remove them on the server first."

/**
 * True for Navidrome before 0.65.0, whose `songIndexToRemove` counts songs `getPlaylist` hides
 * (fixed by navidrome PR #6468). A version it cannot read ("dev", "" when Navidrome sent none)
 * counts as old, and so does a 0.65.0 pre-release, which may predate the fix: the extra check
 * only costs one request.
 */
internal fun navidromeHidesSongsFromIndex(serverVersion: String): Boolean {
    val (major, minor, preRelease) = Regex("""^(\d+)\.(\d+)(\.0-)?""").find(serverVersion)?.destructured ?: return true
    return major.toInt() == 0 && (minor.toInt() < 65 || minor.toInt() == 65 && preRelease.isNotEmpty())
}

internal const val PLAYLIST_OFFLINE_MESSAGE = "You're offline. Turn off Offline Mode to change playlists."

/**
 * What to show for a failed playlist edit: the API error's own words, else iOS's
 * [fallback] ("Failed to create playlist." …). Never the text of other errors,
 * which can hold the address or login, nor server text holding [api]'s login or password.
 */
internal fun playlistEditMessage(e: Throwable, fallback: String, api: NavidromeApi? = null): String = when (e) {
    is NavidromeApiException.SubsonicError -> e.serverText(api)?.let { "Subsonic error ${e.code}: $it" } ?: fallback
    is NavidromeApiException -> e.userMessage(api)
    else -> fallback
}
