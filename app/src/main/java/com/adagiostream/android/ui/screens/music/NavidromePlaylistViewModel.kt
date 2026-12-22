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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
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
 *  - On API error [playlistEditError] says what failed. Rename and delete are put back;
 *    a failed remove-track reloads the playlist from the server instead (the server may
 *    have applied it).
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
                if (gen == detailGen) _playlistDetailState.value = LoadState.Error(e.playlistUserMessage)
            } catch (e: Exception) {
                if (gen == detailGen) _playlistDetailState.value = LoadState.Error(loadErrorMessage(e))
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

    private val _playlistEditError = MutableStateFlow<String?>(null)

    /**
     * Message of the last failed playlist edit, shown by the screen as iOS's "Error"
     * alert ([PlaylistEditErrorDialog]); null when none. Never holds the server
     * address or login (beads_adagio-n0jg, -5piu, -mod1).
     */
    val playlistEditError: StateFlow<String?> = _playlistEditError.asStateFlow()

    fun clearPlaylistEditError() {
        _playlistEditError.value = null
    }

    /**
     * Runs one playlist edit in [viewModelScope], so it outlives the sheet or screen
     * that asked for it. Completes with true on success; on failure runs [onError]
     * and sets [playlistEditError] (iOS's [fallback] unless the error says more).
     * Offline Mode or no enabled account: no request, a message, and false.
     */
    private fun edit(
        fallback: String,
        onError: suspend (NavidromeApi) -> Unit = {},
        block: suspend (NavidromeApi) -> Unit,
    ): Deferred<Boolean> {
        val currentApi = browseApi()
        if (currentApi == null) {
            _playlistEditError.value =
                if (persistenceService.settings.value.offlineMode) PLAYLIST_OFFLINE_MESSAGE else fallback
            return CompletableDeferred(false)
        }
        return viewModelScope.async {
            try {
                block(currentApi)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _playlistEditError.value = playlistEditMessage(e, fallback)
                onError(currentApi)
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

    /**
     * Renames [playlist] to [newName] with an optimistic local update (baw.4.3).
     *
     * On API error, reverts the rename in both the playlists list and the
     * selected-playlist state, and says so.
     */
    fun renamePlaylist(playlist: NavidromePlaylist, newName: String) {
        if (browseApi() == null) {
            edit("Failed to rename playlist.") {}
            return
        }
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

        edit("Failed to rename playlist.", onError = {
            _playlists.value = oldList
            _selectedPlaylist.value = oldSelected
        }) { api -> api.updatePlaylist(id = playlist.id, name = newName) }
    }

    /**
     * Deletes [playlist] with an optimistic local removal (baw.4.3).
     *
     * On API error, puts the playlist back, restores the list state and says so.
     */
    fun deletePlaylist(playlist: NavidromePlaylist): Deferred<Boolean> {
        if (browseApi() == null) return edit("Failed to delete playlist.") {}
        // Snapshot for revert
        val oldList = _playlists.value
        val oldState = _playlistsState.value

        // Optimistic removal
        _playlists.value = _playlists.value.filter { it.id != playlist.id }
        if (_playlists.value.isEmpty()) {
            _playlistsState.value = LoadState.Empty
        }

        return edit("Failed to delete playlist.", onError = {
            _playlists.value = oldList
            _playlistsState.value = oldState
        }) { api -> api.deletePlaylist(playlist.id) }
    }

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
     * position could hit a hidden song (fixed in 0.65.0, navidrome PR #6468). On those
     * servers, if `getPlaylists`' stored count is more than the songs shown, nothing
     * is sent and [PLAYLIST_HIDDEN_SONGS_MESSAGE] says why (beads_adagio-s55f).
     *
     * Not covered: another client changing the playlist between the check and the
     * send. Subsonic has no conditional update, so that gap cannot be closed here.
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
        if (browseApi() == null) {
            edit("Failed to remove track.") {}
            return
        }
        if (_isRemovingTrack.value) return
        _isRemovingTrack.value = true

        if (drawn.getOrNull(index) != songId) {
            edit("Failed to remove track.") { api ->
                _playlistEditError.value = PLAYLIST_CHANGED_MESSAGE
                reloadPlaylistDetail(api, playlist.id)
            }.invokeOnCompletion { _isRemovingTrack.value = false }
            return
        }
        val shown = _playlistTracks.value
        if (shown.map { it.id } == drawn) _playlistTracks.value = shown.toMutableList().apply { removeAt(index) }

        edit("Failed to remove track.", onError = { api -> reloadPlaylistDetail(api, playlist.id) }) { api ->
            val (fetched, tracks) = api.getPlaylist(playlist.id)
            val onServer = tracks.map { it.id }
            val position = when {
                hasHiddenSongs(api, fetched, onServer.size) -> null
                // Unchanged: the tapped row is exactly the row on the server.
                onServer == drawn && onServer.getOrNull(index) == songId -> index
                // Changed: only a song that is in both lists exactly once can be found again.
                drawn.count { it == songId } == 1 && onServer.count { it == songId } == 1 -> onServer.indexOf(songId)
                else -> null.also { _playlistEditError.value = PLAYLIST_CHANGED_MESSAGE }
            }
            if (position != null) api.updatePlaylist(id = playlist.id, indicesToRemove = listOf(position))
            reloadPlaylistDetail(api, playlist.id)
        }.invokeOnCompletion { _isRemovingTrack.value = false }
    }

    /**
     * True, with [PLAYLIST_HIDDEN_SONGS_MESSAGE] set, if [fetched] comes from Navidrome
     * before 0.65 and holds songs `getPlaylist` hid. Its own songCount cannot tell
     * (it is the number shown, navidrome model/playlist.go refreshStats); `getPlaylists`
     * reads the stored count, which counts every entry.
     */
    private suspend fun hasHiddenSongs(api: NavidromeApi, fetched: NavidromePlaylist, shown: Int): Boolean {
        val version = fetched.navidromeVersion ?: return false
        if (!navidromeHidesSongsFromIndex(version)) return false
        val stored = api.getPlaylists().firstOrNull { it.id == fetched.id }?.songCount
        return (stored != shown).also { if (it) _playlistEditError.value = PLAYLIST_HIDDEN_SONGS_MESSAGE }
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
        if (_selectedPlaylist.value?.id != id) return
        val gen = ++detailGen
        fun stale() = gen != detailGen || _selectedPlaylist.value?.id != id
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
                LoadState.Error((e as? NavidromeApiException)?.playlistUserMessage ?: loadErrorMessage(e))
        }
    }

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
            serverText?.let { "Subsonic error $code: $it" } ?: "Subsonic error $code."
        is NavidromeApiException.InvalidUrl ->
            "Invalid server URL. Check the address in Settings → Accounts."
        is NavidromeApiException.DecodingError ->
            "Unexpected server response. The server may need updating."
    }

internal const val PLAYLIST_CHANGED_MESSAGE = "The playlist changed. It has been reloaded."

internal const val PLAYLIST_HIDDEN_SONGS_MESSAGE =
    "This playlist has songs the server can't play, so songs can't be removed here. Remove them on the server first."

/**
 * True for Navidrome before 0.65.0, whose `songIndexToRemove` counts songs `getPlaylist` hides.
 * A version it cannot read counts as old: the extra check only costs one request.
 */
internal fun navidromeHidesSongsFromIndex(serverVersion: String): Boolean {
    val (major, minor) = Regex("""^(\d+)\.(\d+)""").find(serverVersion)?.destructured ?: return true
    return major.toInt() == 0 && minor.toInt() < 65
}

internal const val PLAYLIST_OFFLINE_MESSAGE = "You're offline. Turn off Offline Mode to change playlists."

/**
 * What to show for a failed playlist edit: the API error's own words, else iOS's
 * [fallback] ("Failed to create playlist." …). Never the text of other errors,
 * which can hold the address or login.
 */
internal fun playlistEditMessage(e: Throwable, fallback: String): String = when (e) {
    is NavidromeApiException.SubsonicError -> e.serverText?.let { "Subsonic error ${e.code}: $it" } ?: fallback
    is NavidromeApiException -> e.playlistUserMessage
    else -> fallback
}

/**
 * Anything that looks like a login, query, address or host, or something already hidden.
 * ponytail: a plain word host such as `localhost` passes; good enough while every login and dotted name is caught.
 */
private val addressOrLogin = Regex(
    """@|://|=|\*\*\*\*|\(hidden\)|[\w-]\.[A-Za-z]{2,}|\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f]*:[0-9A-Fa-f]*:|\w:\d{2,5}\b""",
)

/** The server's error text when it is safe and short enough to show; null otherwise (beads_adagio-mod1). */
private val NavidromeApiException.SubsonicError.serverText: String?
    get() = message.trim().takeIf { it.isNotEmpty() && it.length <= 200 && !addressOrLogin.containsMatchIn(it) }
