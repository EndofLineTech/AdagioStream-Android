package com.adagiostream.android.ui.screens.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.starScope
import com.adagiostream.android.service.library.withStar
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.navidrome.NavidromePlaylist
import com.adagiostream.android.service.navidrome.StarTarget
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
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
 *  - All write operations are optimistic — local state updates immediately.
 *  - On API error the local state is reverted to the previous value.
 *  - Failed creates are dropped (no local state was added, so no revert needed).
 */
@HiltViewModel
class NavidromePlaylistViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val navidromeApiFactory: NavidromeApiFactory,
    private val musicPlaybackCoordinator: MusicPlaybackCoordinator,
    private val persistenceService: PersistenceService,
    private val libraryRepository: MusicLibraryRepository,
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

    init {
        viewModelScope.launch {
            accountRepository.accounts.collect { accounts ->
                val subsonic = accounts
                    .filter { it.isEnabled }
                    .firstNotNullOfOrNull { it.type as? AccountType.Subsonic }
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

    /**
     * Loads all playlists from the active Navidrome API.
     *
     * Results are sorted alphabetically by name.  Guards against concurrent loads.
     */
    fun loadPlaylists() {
        val currentApi = browseApi() ?: return
        if (_playlistsState.value is LoadState.Loading) return

        viewModelScope.launch {
            _playlistsState.value = LoadState.Loading
            try {
                val loaded = currentApi.getPlaylists()
                    .sortedBy { it.name.lowercase() }
                _playlists.value = loaded
                _playlistsState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _playlistsState.value = LoadState.Error(e.playlistUserMessage)
            } catch (e: Exception) {
                _playlistsState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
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
        val currentApi = browseApi() ?: return
        if (_playlistDetailState.value is LoadState.Loading) return

        viewModelScope.launch {
            _selectedPlaylist.value = playlist
            _playlistTracks.value = emptyList()
            _playlistDetailState.value = LoadState.Loading
            try {
                val (updatedPlaylist, tracks) = currentApi.getPlaylist(playlist.id)
                _selectedPlaylist.value = updatedPlaylist
                _playlistTracks.value = tracks
                _playlistDetailState.value =
                    if (tracks.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _playlistDetailState.value = LoadState.Error(e.playlistUserMessage)
            } catch (e: Exception) {
                _playlistDetailState.value = LoadState.Error(loadErrorMessage(e))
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
                apply(wasStarred)
                _starError.value = (e as? NavidromeApiException)?.userMessage ?: STAR_FAILED_MESSAGE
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

    /**
     * Creates a new empty playlist with [name] (baw.4.3).
     *
     * On success, refreshes the full playlist list from the server.
     * Failed creates are dropped silently (no local state was optimistically added).
     */
    fun createPlaylist(name: String) {
        val currentApi = browseApi() ?: return
        viewModelScope.launch {
            try {
                currentApi.createPlaylist(name)
                // Refresh list from server so the new playlist appears with its real id.
                loadPlaylistsInternal(currentApi)
            } catch (_: Exception) {
                // Failed create — no local state to revert.
            }
        }
    }

    /**
     * Renames [playlist] to [newName] with an optimistic local update (baw.4.3).
     *
     * On API error, reverts the rename in both the playlists list and the
     * selected-playlist state.
     */
    fun renamePlaylist(playlist: NavidromePlaylist, newName: String) {
        val currentApi = browseApi() ?: return
        // Snapshot for revert
        val oldList = _playlists.value
        val oldSelected = _selectedPlaylist.value

        // Optimistic update
        val renamed = playlist.copy(name = newName)
        _playlists.value = _playlists.value
            .map { if (it.id == playlist.id) renamed else it }
            .sortedBy { it.name.lowercase() }
        if (_selectedPlaylist.value?.id == playlist.id) {
            _selectedPlaylist.value = renamed
        }

        viewModelScope.launch {
            try {
                currentApi.updatePlaylist(id = playlist.id, name = newName)
            } catch (_: Exception) {
                // Revert optimistic update
                _playlists.value = oldList
                _selectedPlaylist.value = oldSelected
            }
        }
    }

    /**
     * Deletes [playlist] with an optimistic local removal (baw.4.3).
     *
     * On API error, puts the playlist back and restores [LoadState.Loaded].
     */
    fun deletePlaylist(playlist: NavidromePlaylist) {
        val currentApi = browseApi() ?: return
        // Snapshot for revert
        val oldList = _playlists.value
        val oldState = _playlistsState.value

        // Optimistic removal
        _playlists.value = _playlists.value.filter { it.id != playlist.id }
        if (_playlists.value.isEmpty()) {
            _playlistsState.value = LoadState.Empty
        }

        viewModelScope.launch {
            try {
                currentApi.deletePlaylist(playlist.id)
            } catch (_: Exception) {
                // Revert
                _playlists.value = oldList
                _playlistsState.value = oldState
            }
        }
    }

    private val _playlistEditError = MutableStateFlow<String?>(null)

    /** Message of the last failed add to playlist, shown as an alert; null when none (beads_adagio-n0jg). */
    val playlistEditError: StateFlow<String?> = _playlistEditError.asStateFlow()

    fun clearPlaylistEditError() {
        _playlistEditError.value = null
    }

    /**
     * Adds [trackId] to playlist [playlistId] via a `updatePlaylist` call (baw.4.3).
     *
     * Calls [onAdded] on success. On failure sets [playlistEditError] instead,
     * with iOS's words; never the server address or login (beads_adagio-n0jg).
     */
    fun addTrackToPlaylist(playlistId: String, trackId: String, onAdded: () -> Unit = {}) {
        val currentApi = browseApi() ?: return onAdded()
        viewModelScope.launch {
            try {
                currentApi.updatePlaylist(id = playlistId, songIdsToAdd = listOf(trackId))
                onAdded()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _playlistEditError.value =
                    (e as? NavidromeApiException)?.playlistUserMessage ?: "Failed to add track to playlist."
            }
        }
    }

    private val _isRemovingTrack = MutableStateFlow(false)

    /**
     * True while a [removeTrackAt] call is in flight (baw.16). The removal touches
     * every row's index (a second concurrent removal would race against the
     * server refresh and could target the wrong row once indices shift), so the
     * UI disables the "Remove from Playlist" action for the whole list until this
     * one completes.
     */
    val isRemovingTrack: StateFlow<Boolean> = _isRemovingTrack.asStateFlow()

    /**
     * Removes the track at [index] in the currently-displayed [playlistTracks] from
     * [playlist] (baw.9.2).
     *
     * CRITICAL: `updatePlaylist`'s `songIndexToRemove` param is INDEX-based, not
     * song-ID-based. With duplicate tracks in a playlist (the same song appearing
     * twice), removing by ID would be ambiguous — the server has no way to know
     * which occurrence to drop. This method always sends the exact 0-based [index]
     * of the row the user tapped/swiped in the list currently on screen, so
     * duplicates are handled correctly regardless of which occurrence is removed.
     *
     * Optimistically removes the row locally, then — once the server call
     * succeeds — refreshes the playlist from the server so the client converges
     * on canonical state (e.g. if another client edited the playlist concurrently).
     * On API failure the optimistic removal is reverted.
     *
     * Ignores calls while a removal is already in flight ([isRemovingTrack]) —
     * without this, a fast double-tap could fire a second `updatePlaylist` whose
     * index no longer matches the (already-shifted) server-side list.
     */
    fun removeTrackAt(playlist: NavidromePlaylist, index: Int) {
        val currentApi = browseApi() ?: return
        if (_isRemovingTrack.value) return
        val oldTracks = _playlistTracks.value
        if (index !in oldTracks.indices) return

        _isRemovingTrack.value = true
        _playlistTracks.value = oldTracks.toMutableList().apply { removeAt(index) }

        viewModelScope.launch {
            try {
                currentApi.updatePlaylist(id = playlist.id, indicesToRemove = listOf(index))
                // Refresh from server afterward for canonical state (baw.9.2).
                val (updatedPlaylist, tracks) = currentApi.getPlaylist(playlist.id)
                _selectedPlaylist.value = updatedPlaylist
                _playlistTracks.value = tracks
                _playlistDetailState.value = if (tracks.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (_: Exception) {
                // Revert optimistic removal.
                _playlistTracks.value = oldTracks
            } finally {
                _isRemovingTrack.value = false
            }
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers
    // -------------------------------------------------------------------------

    /** Internal load that uses an already-resolved [api] to avoid null check duplication. */
    private suspend fun loadPlaylistsInternal(currentApi: NavidromeApi) {
        _playlistsState.value = LoadState.Loading
        try {
            val loaded = currentApi.getPlaylists()
                .sortedBy { it.name.lowercase() }
            _playlists.value = loaded
            _playlistsState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
        } catch (e: NavidromeApiException) {
            _playlistsState.value = LoadState.Error(e.playlistUserMessage)
        } catch (e: Exception) {
            _playlistsState.value = LoadState.Error(loadErrorMessage(e))
        }
    }
}

// -------------------------------------------------------------------------
// NavidromeApiException user-facing message (playlist scope)
// -------------------------------------------------------------------------

private val NavidromeApiException.playlistUserMessage: String
    get() = when (this) {
        is NavidromeApiException.AuthFailed ->
            "Authentication failed. Check your username and password in Settings → Accounts."
        is NavidromeApiException.Unreachable ->
            "Cannot reach the server. Check your network and server address."
        is NavidromeApiException.TimedOut ->
            "The request timed out. Check your network connection."
        is NavidromeApiException.ServerError ->
            "Server error (HTTP $statusCode). Try again later."
        is NavidromeApiException.NotSubsonicServer ->
            "The server didn't respond as expected. Verify the server URL in Settings."
        is NavidromeApiException.SubsonicError ->
            message ?: "Subsonic error $code"
        is NavidromeApiException.InvalidUrl ->
            "Invalid server URL. Check the address in Settings → Accounts."
        is NavidromeApiException.DecodingError ->
            "Unexpected server response. The server may need updating."
    }
