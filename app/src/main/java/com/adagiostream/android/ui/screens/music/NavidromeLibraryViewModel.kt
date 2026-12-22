package com.adagiostream.android.ui.screens.music

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.navidrome.Album
import com.adagiostream.android.service.navidrome.AlbumListType
import com.adagiostream.android.service.navidrome.Artist
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiException
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.library.starScope
import com.adagiostream.android.service.library.withStar
import com.adagiostream.android.service.navidrome.StarTarget
import com.adagiostream.android.service.navidrome.SubsonicGenre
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
 * ViewModel for the Navidrome music library browse UI (baw.2.3).
 *
 * Drives three nested screens:
 *  - [MusicLibraryScreen] — artist list (root)
 *  - [ArtistDetailScreen] — albums for a selected artist
 *  - [AlbumDetailScreen]  — tracks for a selected album
 *
 * State model: each screen has its own [LoadState] flow so navigation state is
 * preserved independently.  All network calls live-browse the [NavidromeApi];
 * no Room cache is used (library caching is a follow-on bead).
 *
 * The API is resolved lazily on first access by watching [AccountManager.accounts]
 * for the first enabled [AccountType.Subsonic] entry.  If no Subsonic account is
 * configured the [api] flow remains `null`, and callers render the empty state.
 */
@HiltViewModel
class NavidromeLibraryViewModel @Inject constructor(
    private val accountRepository: AccountRepository,
    private val navidromeApiFactory: NavidromeApiFactory,
    private val musicPlaybackCoordinator: MusicPlaybackCoordinator,
    private val persistenceService: PersistenceService,
    private val libraryRepository: MusicLibraryRepository,
    private val audiobookshelfApiProvider: AudiobookshelfApiProvider,
) : ViewModel() {

    // -------------------------------------------------------------------------
    // LoadState — mirrors the iOS NavidromeLibraryViewModel pattern
    // -------------------------------------------------------------------------

    /**
     * Loading state for each browse level.
     *
     * Transitions: Idle → Loading → Loaded | Empty | Error(msg)
     * Retry: reset to Idle then call the relevant load function.
     */
    sealed class LoadState {
        /** Initial state before the first load has been requested. */
        object Idle : LoadState()

        /** A network request is in-flight. */
        object Loading : LoadState()

        /** Data loaded successfully and the list is non-empty. */
        object Loaded : LoadState()

        /** Data loaded successfully but the list is empty. */
        object Empty : LoadState()

        /**
         * The load failed.  [message] is a user-facing string derived from
         * [NavidromeApiException] — never the raw exception message which may
         * expose server internals.
         */
        data class Error(val message: String) : LoadState()
    }

    // -------------------------------------------------------------------------
    // Resolved API (null until a Subsonic account is found)
    // -------------------------------------------------------------------------

    private val _api = MutableStateFlow<NavidromeApi?>(null)

    /** Account the current [_api] belongs to; star changes from another account are ignored (beads_adagio-x32). */
    private var starScope: String? = null

    /** The active [NavidromeApi], or `null` if no Subsonic account is configured. */
    val api: StateFlow<NavidromeApi?> = _api.asStateFlow()

    private val _audiobooksAvailable = MutableStateFlow(false)

    /**
     * Whether an enabled Audiobookshelf account exists (beads_adagio-59p.1.4)
     * — gates the "Audiobooks" browse row on the Library tab, mirroring how
     * the Navidrome browse gates on a Subsonic account.
     */
    val audiobooksAvailable: StateFlow<Boolean> = _audiobooksAvailable.asStateFlow()

    private val _podcastsAvailable = MutableStateFlow(false)

    /**
     * Whether the enabled Audiobookshelf account has at least one PODCAST
     * library (beads_adagio-59p.2.1) — gates the "Podcasts" browse row.
     * Unlike [audiobooksAvailable] (account presence is enough), this needs a
     * `GET /api/libraries` probe, done best-effort per account change: a
     * failed probe just leaves the row hidden, exactly like iOS's
     * `hasPodcastLibrary` gate.
     */
    val podcastsAvailable: StateFlow<Boolean> = _podcastsAvailable.asStateFlow()

    init {
        // Watch for account changes (add/remove/edit) and rebuild the API.
        viewModelScope.launch {
            accountRepository.accounts.collect { accounts ->
                val subsonic = accounts
                    .filter { it.isEnabled }
                    .firstNotNullOfOrNull { it.type as? AccountType.Subsonic }

                starScope = subsonic?.starScope
                _api.value = subsonic?.let { s ->
                    navidromeApiFactory.create(s.host, s.username, s.password)
                }

                _audiobooksAvailable.value = accounts.any {
                    it.isEnabled && it.type is AccountType.Audiobookshelf
                }

                val absApi = audiobookshelfApiProvider.apiFrom(accounts)
                if (absApi == null) {
                    _podcastsAvailable.value = false
                } else {
                    // ponytail: re-probes on every accounts emission (rare —
                    // add/edit/token rotation); cache per host if it ever
                    // shows up in traffic.
                    launch {
                        _podcastsAvailable.value = try {
                            absApi.getLibraries().any { it.isPodcast }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Offline mode (baw.12)
    // -------------------------------------------------------------------------

    private val _offlineMode = MutableStateFlow(false)

    /** Whether Offline Mode is on — the Music tab shows downloads only and fires no network requests. */
    val offlineMode: StateFlow<Boolean> = _offlineMode.asStateFlow()

    private val _downloadedTracks = MutableStateFlow<List<Track>>(emptyList())

    /** Completed downloads as playable [Track]s, newest first — the offline library listing. */
    val downloadedTracks: StateFlow<List<Track>> = _downloadedTracks.asStateFlow()

    init {
        viewModelScope.launch {
            persistenceService.settings.collect { _offlineMode.value = it.offlineMode }
        }
        // Refresh the offline listing whenever the completed-download index changes.
        viewModelScope.launch {
            libraryRepository.observeCompletedDownloads().collect {
                _downloadedTracks.value = libraryRepository.downloadedTracks()
            }
        }
    }

    /**
     * The API for network browse/search — `null` when Offline Mode is on, so
     * every `load*` function below no-ops without firing a request (baw.12).
     * Playback intentionally bypasses this gate: downloaded tracks resolve to
     * local files via the coordinator's DownloadLocator.
     */
    private fun browseApi(): NavidromeApi? = if (_offlineMode.value) null else _api.value

    // -------------------------------------------------------------------------
    // Artist list state
    // -------------------------------------------------------------------------

    private val _artists = MutableStateFlow<List<Artist>>(emptyList())
    val artists: StateFlow<List<Artist>> = _artists.asStateFlow()

    private val _artistsState = MutableStateFlow<LoadState>(LoadState.Idle)
    val artistsState: StateFlow<LoadState> = _artistsState.asStateFlow()

    /**
     * Loads all artists from the active Navidrome API.
     *
     * Guards against concurrent loads.  If no API is configured the state
     * stays [LoadState.Idle] (the screen renders the "no account" empty state).
     */
    fun loadArtists() {
        val api = browseApi() ?: return
        if (_artistsState.value is LoadState.Loading) return

        viewModelScope.launch {
            _artistsState.value = LoadState.Loading
            try {
                val loaded = api.getArtists()
                    .sortedBy { it.name.lowercase() }
                _artists.value = loaded
                _artistsState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _artistsState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _artistsState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets artist state to [LoadState.Idle] so the screen can trigger a fresh load. */
    fun retryArtists() {
        _artistsState.value = LoadState.Idle
        loadArtists()
    }

    // -------------------------------------------------------------------------
    // Artist detail (albums) state
    // -------------------------------------------------------------------------

    private val _selectedArtist = MutableStateFlow<Artist?>(null)
    val selectedArtist: StateFlow<Artist?> = _selectedArtist.asStateFlow()

    private val _artistAlbums = MutableStateFlow<List<Album>>(emptyList())
    val artistAlbums: StateFlow<List<Album>> = _artistAlbums.asStateFlow()

    private val _albumsState = MutableStateFlow<LoadState>(LoadState.Idle)
    val albumsState: StateFlow<LoadState> = _albumsState.asStateFlow()

    /** Last artistId passed to [loadAlbums] — retained so [retryAlbums] works even when the fetch failed before [selectedArtist] was populated. */
    private var requestedArtistId: String? = null

    /** Offline mode the current [artistAlbums] were loaded under. */
    private var albumsLoadedOffline = false

    /**
     * Loads albums for [artistId] from `getArtist`.
     *
     * Takes the ID (not an [Artist]) because each nav destination gets its own
     * ViewModel instance — the artists list from the previous screen is NOT in
     * memory here (beads_adagio-bkd).  `getArtist` returns the artist object too,
     * which populates [selectedArtist] for the title bar.
     *
     * No-ops when [artistId] is already loaded (avoids redundant reloads during
     * recomposition).  Guards against concurrent loads.
     */
    fun loadAlbums(artistId: String) {
        // Skip if already loaded for this artist
        // Mode is part of the cache key: an online list must not survive a flip to
        // offline (non-downloaded rows would stream) and vice versa.
        if (_selectedArtist.value?.id == artistId && _albumsState.value == LoadState.Loaded &&
            albumsLoadedOffline == _offlineMode.value
        ) return
        if (_albumsState.value is LoadState.Loading) return
        if (_offlineMode.value) {
            albumsLoadedOffline = true
            // Offline: settle from the download cache instead of no-opping at Idle,
            // which the screen renders as an endless spinner (beads_adagio-qz2).
            requestedArtistId = artistId
            loadOffline(_albumsState) {
                val downloadedAlbumIds = libraryRepository.downloadedTracks().map { it.albumId }.toSet()
                _selectedArtist.value = libraryRepository.cachedArtists().firstOrNull { it.id == artistId }
                val albums = libraryRepository.cachedAlbumsForArtist(artistId)
                    .filter { it.id in downloadedAlbumIds }
                    .sortedWith(compareBy({ it.year ?: Int.MAX_VALUE }, { it.title.lowercase() }))
                _artistAlbums.value = albums
                albums.isEmpty()
            }
            return
        }
        val api = browseApi() ?: return
        // Only flip once a load actually starts; else a stale offline list would satisfy the cache check.
        albumsLoadedOffline = false
        requestedArtistId = artistId

        viewModelScope.launch {
            _artistAlbums.value = emptyList()
            _albumsState.value = LoadState.Loading
            try {
                val (artist, albums) = api.getArtist(artistId)
                _selectedArtist.value = artist
                val sorted = albums.sortedWith(
                    compareBy({ it.year ?: Int.MAX_VALUE }, { it.title.lowercase() }),
                )
                _artistAlbums.value = sorted
                _albumsState.value = if (sorted.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _albumsState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _albumsState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    fun retryAlbums() {
        val artistId = requestedArtistId ?: return
        _albumsState.value = LoadState.Idle
        loadAlbums(artistId)
    }

    // -------------------------------------------------------------------------
    // Album detail (tracks) state
    // -------------------------------------------------------------------------

    private val _selectedAlbum = MutableStateFlow<Album?>(null)
    val selectedAlbum: StateFlow<Album?> = _selectedAlbum.asStateFlow()

    /**
     * Human-readable artist display name from the `getAlbum` response.
     *
     * Always sourced from the Subsonic `"artist"` string field — never from
     * `artistId`.  The iOS bug that showed `artistId` in the now-playing subtitle
     * came from not threading this field through the ViewModel.
     */
    private val _selectedAlbumArtistName = MutableStateFlow<String?>(null)
    val selectedAlbumArtistName: StateFlow<String?> = _selectedAlbumArtistName.asStateFlow()

    private val _albumTracks = MutableStateFlow<List<Track>>(emptyList())
    val albumTracks: StateFlow<List<Track>> = _albumTracks.asStateFlow()

    private val _tracksState = MutableStateFlow<LoadState>(LoadState.Idle)
    val tracksState: StateFlow<LoadState> = _tracksState.asStateFlow()

    /** Last albumId passed to [loadTracks] — retained so [retryTracks] works even when the fetch failed before [selectedAlbum] was populated. */
    private var requestedAlbumId: String? = null

    /** Offline mode the current [albumTracks] were loaded under. */
    private var tracksLoadedOffline = false

    /**
     * Loads tracks for [albumId] from `getAlbum`.
     *
     * Takes the ID (not an [Album]) because each nav destination gets its own
     * ViewModel instance — the albums list from the previous screen is NOT in
     * memory here (beads_adagio-bkd).  `getAlbum` returns the album object too,
     * which populates [selectedAlbum] for the header.
     *
     * No-ops if this album is already loaded.  Guards against concurrent loads.
     */
    fun loadTracks(albumId: String) {
        if (_selectedAlbum.value?.id == albumId && _tracksState.value == LoadState.Loaded &&
            tracksLoadedOffline == _offlineMode.value
        ) return
        if (_tracksState.value is LoadState.Loading) return
        if (_offlineMode.value) {
            tracksLoadedOffline = true
            // Offline: only downloaded tracks are playable (beads_adagio-qz2).
            requestedAlbumId = albumId
            loadOffline(_tracksState) {
                val tracks = libraryRepository.downloadedTracks()
                    .filter { it.albumId == albumId }
                    .sortedWith(compareBy({ it.discNumber }, { it.trackNumber ?: Int.MAX_VALUE }))
                _selectedAlbum.value = libraryRepository.cachedAlbum(albumId)
                _selectedAlbumArtistName.value = tracks.firstOrNull()?.artist
                _albumTracks.value = tracks
                tracks.isEmpty()
            }
            return
        }
        val api = browseApi() ?: return
        // Only flip once a load actually starts; else a stale offline list would satisfy the cache check.
        tracksLoadedOffline = false
        requestedAlbumId = albumId

        viewModelScope.launch {
            _albumTracks.value = emptyList()
            _selectedAlbumArtistName.value = null
            _tracksState.value = LoadState.Loading
            try {
                val (album, artistName, tracks) = api.getAlbum(albumId)
                _selectedAlbum.value = album
                _selectedAlbumArtistName.value = artistName
                _albumTracks.value = tracks.sortedWith(
                    compareBy({ it.discNumber }, { it.trackNumber ?: Int.MAX_VALUE }),
                )
                _tracksState.value = if (tracks.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _tracksState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _tracksState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /**
     * Runs a cache-only [load] (returns true when empty) and settles [state] to
     * Loaded / Empty / Error — never left at Idle or Loading (beads_adagio-qz2).
     */
    private fun loadOffline(state: MutableStateFlow<LoadState>, load: suspend () -> Boolean) {
        viewModelScope.launch {
            state.value = LoadState.Loading
            state.value = try {
                if (load()) LoadState.Empty else LoadState.Loaded
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    fun retryTracks() {
        val albumId = requestedAlbumId ?: return
        _tracksState.value = LoadState.Idle
        loadTracks(albumId)
    }

    // -------------------------------------------------------------------------
    // Browse → play bridge (baw.3.8)
    // -------------------------------------------------------------------------

    /**
     * Starts playback from a tapped track (baw.3.8).
     *
     * PO decision: tapping a track enqueues the WHOLE loaded album and starts from
     * the tapped index, so auto-advance works immediately. No-op when no Subsonic
     * API is configured or the track is not in the loaded list.
     */
    fun playTrack(track: Track) {
        // Offline the list is downloads-only and resolves to local files, so no
        // account/api is required — mirrors playDownloadedTrack (beads_adagio-qz2).
        val api = _api.value
        if (api == null && !_offlineMode.value) return
        val tracks = _albumTracks.value
        val startIndex = tracks.indexOfFirst { it.id == track.id }
        if (startIndex < 0) return
        musicPlaybackCoordinator.playAlbum(
            tracks = tracks,
            startIndex = startIndex,
            api = api,
            albumTitle = _selectedAlbum.value?.title,
        )
    }

    /**
     * Starts playback from a tapped track in the offline (downloads-only) list
     * (baw.12). Enqueues the WHOLE downloaded list from the tapped index —
     * mirrors [playTrack]. Downloaded tracks resolve to local files via the
     * coordinator's DownloadLocator, so no network is touched for audio and no
     * configured account is required (api may be null — baw.17).
     */
    fun playDownloadedTrack(track: Track) {
        val tracks = _downloadedTracks.value
        val startIndex = tracks.indexOfFirst { it.id == track.id }
        if (startIndex < 0) return
        musicPlaybackCoordinator.playAlbum(
            tracks = tracks,
            startIndex = startIndex,
            api = _api.value,
            albumTitle = "Downloads",
        )
    }

    // -------------------------------------------------------------------------
    // Album browse list (baw.9.1) — getAlbumList2 with a selectable ordering.
    // -------------------------------------------------------------------------

    private val _albumListType = MutableStateFlow(AlbumListType.NEWEST)
    val albumListType: StateFlow<AlbumListType> = _albumListType.asStateFlow()

    private val _albumBrowseList = MutableStateFlow<List<Album>>(emptyList())
    val albumBrowseList: StateFlow<List<Album>> = _albumBrowseList.asStateFlow()

    private val _albumBrowseState = MutableStateFlow<LoadState>(LoadState.Idle)
    val albumBrowseState: StateFlow<LoadState> = _albumBrowseState.asStateFlow()

    /**
     * Loads a page of albums from `getAlbumList2` ordered by [type] (baw.9.1).
     *
     * Guards against concurrent loads. Callers switching the list-type picker
     * should use [selectAlbumListType] instead, which resets state to [LoadState.Idle]
     * first so the load is never treated as a no-op duplicate request.
     */
    fun loadAlbumBrowseList(type: AlbumListType = _albumListType.value) {
        val api = browseApi() ?: return
        if (_albumBrowseState.value is LoadState.Loading) return

        viewModelScope.launch {
            _albumListType.value = type
            _albumBrowseState.value = LoadState.Loading
            try {
                val loaded = api.getAlbumList2(type = type)
                _albumBrowseList.value = loaded
                _albumBrowseState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _albumBrowseState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _albumBrowseState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets browse state to [LoadState.Idle] so the screen can trigger a fresh load. */
    fun retryAlbumBrowseList() {
        _albumBrowseState.value = LoadState.Idle
        loadAlbumBrowseList()
    }

    /** Switches the list-type picker to [type] and reloads (baw.9.1). */
    fun selectAlbumListType(type: AlbumListType) {
        _albumBrowseState.value = LoadState.Idle
        loadAlbumBrowseList(type)
    }

    // -------------------------------------------------------------------------
    // Genre browse state (baw.2.4)
    // -------------------------------------------------------------------------

    private val _genres = MutableStateFlow<List<SubsonicGenre>>(emptyList())
    val genres: StateFlow<List<SubsonicGenre>> = _genres.asStateFlow()

    private val _genresState = MutableStateFlow<LoadState>(LoadState.Idle)
    val genresState: StateFlow<LoadState> = _genresState.asStateFlow()

    /**
     * Loads all genres from the active Navidrome API.
     *
     * Results are sorted alphabetically by name.  Guards against concurrent loads.
     */
    fun loadGenres() {
        val api = browseApi() ?: return
        if (_genresState.value is LoadState.Loading) return

        viewModelScope.launch {
            _genresState.value = LoadState.Loading
            try {
                val loaded = api.getGenres()
                    .sortedBy { it.name.lowercase() }
                _genres.value = loaded
                _genresState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _genresState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _genresState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets genre state to [LoadState.Idle] so the screen can trigger a fresh load. */
    fun retryGenres() {
        _genresState.value = LoadState.Idle
        loadGenres()
    }

    // -------------------------------------------------------------------------
    // Genre detail (songs by genre) state (baw.2.4)
    // -------------------------------------------------------------------------

    private val _selectedGenre = MutableStateFlow<SubsonicGenre?>(null)
    val selectedGenre: StateFlow<SubsonicGenre?> = _selectedGenre.asStateFlow()

    private val _genreTracks = MutableStateFlow<List<Track>>(emptyList())
    val genreTracks: StateFlow<List<Track>> = _genreTracks.asStateFlow()

    private val _genreTracksState = MutableStateFlow<LoadState>(LoadState.Idle)
    val genreTracksState: StateFlow<LoadState> = _genreTracksState.asStateFlow()

    /**
     * Loads songs for [genre] from `getSongsByGenre`.
     *
     * Results are sorted alphabetically by title.  No-ops when [genre] is the
     * same as the currently loaded genre (avoids redundant reloads on recomposition).
     * Guards against concurrent loads.
     */
    fun loadSongsByGenre(genre: SubsonicGenre) {
        if (_selectedGenre.value?.name == genre.name && _genreTracksState.value == LoadState.Loaded) return
        val api = browseApi() ?: return
        if (_genreTracksState.value is LoadState.Loading) return

        viewModelScope.launch {
            _selectedGenre.value = genre
            _genreTracks.value = emptyList()
            _genreTracksState.value = LoadState.Loading
            try {
                val loaded = api.getSongsByGenre(genre.name)
                    .sortedBy { it.title.lowercase() }
                _genreTracks.value = loaded
                _genreTracksState.value = if (loaded.isEmpty()) LoadState.Empty else LoadState.Loaded
            } catch (e: NavidromeApiException) {
                _genreTracksState.value = LoadState.Error(e.userMessage(api))
            } catch (e: Exception) {
                _genreTracksState.value = LoadState.Error(loadErrorMessage(e))
            }
        }
    }

    fun retryGenreTracks() {
        val genre = _selectedGenre.value ?: return
        _genreTracksState.value = LoadState.Idle
        loadSongsByGenre(genre)
    }

    // -------------------------------------------------------------------------
    // Star / unstar (baw.5.2)
    // -------------------------------------------------------------------------

    /**
     * Toggles the starred state of [track] in Navidrome (baw.5.2).
     *
     * Performs an optimistic UI update — flips [Track.starred] immediately in
     * the in-memory state, then calls [NavidromeApi.star] or [NavidromeApi.unstar].
     * On error the update is reverted.
     *
     * Architecturally separate from IPTV favourite IDs ([toggleFavorite] /
     * [favoriteIds]): stars are a Navidrome-only concept, stored server-side.
     */
    fun toggleStar(track: Track) {
        toggleStar(track.id, StarTarget.SONG, track.starred ?: false) { updateTrackInLists(track.copy(starred = it)) }
    }

    /** Toggles the open album's star — album detail header (beads_adagio-4ik; iOS AlbumDetailView). */
    fun toggleAlbumStar() {
        val album = _selectedAlbum.value ?: return
        toggleStar(album.id, StarTarget.ALBUM, album.starred) { starred ->
            _selectedAlbum.value = _selectedAlbum.value?.let { if (it.id == album.id) it.copy(starred = starred) else it }
        }
    }

    /** Toggles the open artist's star — artist detail top bar (beads_adagio-4ik; iOS ArtistDetailView). */
    fun toggleArtistStar() {
        val artist = _selectedArtist.value ?: return
        toggleStar(artist.id, StarTarget.ARTIST, artist.starred) { starred ->
            _selectedArtist.value = _selectedArtist.value?.let { if (it.id == artist.id) it.copy(starred = starred) else it }
        }
    }

    private val _starError = MutableStateFlow<String?>(null)

    /** Message of the last failed star toggle, shown as an alert; null when none (beads_adagio-4ik). */
    val starError: StateFlow<String?> = _starError.asStateFlow()

    fun clearStarError() {
        _starError.value = null
    }

    /** Ids with a star request in flight — further taps on them are ignored until it settles. */
    private val starsInFlight = mutableSetOf<Pair<StarTarget, String>>()

    /**
     * Optimistic star/unstar of [id]: [apply] the new state now, re-[apply] the old one on failure
     * and surface the error. Offline Mode reports an error instead of silently doing nothing.
     */
    private fun toggleStar(id: String, target: StarTarget, current: Boolean, apply: (Boolean) -> Unit) {
        if (_offlineMode.value) {
            _starError.value = STAR_OFFLINE_MESSAGE
            return
        }
        val api = _api.value ?: return
        val scope = starScope ?: return
        if (!starsInFlight.add(target to id)) return
        apply(!current)
        viewModelScope.launch {
            try {
                if (!current) api.star(id, target) else api.unstar(id, target)
                libraryRepository.setStarred(scope, target, id, !current)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                apply(current)
                _starError.value = (e as? NavidromeApiException)?.userMessage(api) ?: STAR_FAILED_MESSAGE
            } finally {
                starsInFlight.remove(target to id)
            }
        }
    }

    // Each screen has its own ViewModel, so a star toggled on another screen reaches this one's
    // lists through the repository (beads_adagio-x32). Declared after the lists it patches.
    init {
        viewModelScope.launch {
            libraryRepository.starChanges.collect { c ->
                if (c.scope != starScope) return@collect
                _artistAlbums.update { l -> l.map { it.withStar(c) } }
                _selectedAlbum.update { it?.withStar(c) }
                _selectedArtist.update { it?.withStar(c) }
                _albumTracks.update { l -> l.map { it.withStar(c) } }
                _genreTracks.update { l -> l.map { it.withStar(c) } }
            }
        }
    }

    /** Replaces the track with matching id in all in-memory track lists. */
    private fun updateTrackInLists(updated: Track) {
        _albumTracks.value = _albumTracks.value.map { if (it.id == updated.id) updated else it }
        _genreTracks.value = _genreTracks.value.map { if (it.id == updated.id) updated else it }
    }

    // -------------------------------------------------------------------------
    // Genre browse → play bridge (baw.2.4 + baw.3.8)
    // -------------------------------------------------------------------------

    /**
     * Starts playback from a tapped genre track (baw.2.4 + baw.3.8).
     *
     * Mirrors [playTrack] but operates on the [_genreTracks] queue.
     * Tapping a track enqueues the WHOLE loaded genre track list and starts
     * from the tapped index, so auto-advance works immediately.
     */
    fun playGenreTrack(track: Track) {
        val api = _api.value ?: return
        val tracks = _genreTracks.value
        val startIndex = tracks.indexOfFirst { it.id == track.id }
        if (startIndex < 0) return
        musicPlaybackCoordinator.playAlbum(
            tracks = tracks,
            startIndex = startIndex,
            api = api,
            albumTitle = _selectedGenre.value?.name,
        )
    }
}

// -------------------------------------------------------------------------
// NavidromeApiException user-facing message
// -------------------------------------------------------------------------

/**
 * Maps a [NavidromeApiException] to a short user-facing message suitable for
 * display in error states. A Subsonic error shows the server's own text only when
 * [serverText] lets it through (no address, login or password of [api]'s account);
 * otherwise just its code.
 */
internal fun NavidromeApiException.userMessage(api: NavidromeApi?): String =
    when (this) {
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
            serverText(api)?.let { "Subsonic error $code: $it" } ?: "Subsonic error $code."
        is NavidromeApiException.InvalidUrl ->
            "Invalid server URL. Check the address in Settings → Accounts."
        is NavidromeApiException.DecodingError ->
            "Unexpected server response. The server may need updating."
    }

/**
 * Anything that looks like a query, address or host, a URL-encoded character, a user
 * named by the server ("User bob is not authorized", but not Navidrome's standard
 * "User not authorized for the given operation"), or something already hidden.
 * ponytail: a plain word host such as `localhost` passes; good enough while every login and dotted name is caught.
 */
private val addressOrLogin = Regex(
    """@|://|=|%[0-9A-Fa-f]{2}|(?i:\buser(?:name)?[\s:'"]+(?!(?:is\s+)?not\b)\w)|\*\*\*\*|\(hidden\)|[\w-]\.[A-Za-z]{2,}|\d{1,3}(\.\d{1,3}){3}|[0-9A-Fa-f]*:[0-9A-Fa-f]*:|\w:\d{2,5}\b""",
)

/**
 * The server's error text when it is safe and short enough to show; null otherwise
 * (beads_adagio-mod1, -qvab). Checked against [api], the account that got the error,
 * so after an account switch it is still that account's login and password.
 */
internal fun NavidromeApiException.SubsonicError.serverText(api: NavidromeApi?): String? =
    message.trim().takeIf {
        it.isNotEmpty() && it.length <= 200 && !addressOrLogin.containsMatchIn(it) && api?.holdsCredentials(it) != true
    }
