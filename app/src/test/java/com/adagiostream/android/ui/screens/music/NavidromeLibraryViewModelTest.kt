package com.adagiostream.android.ui.screens.music

import app.cash.turbine.test
import kotlin.time.Duration.Companion.seconds
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.db.DownloadEntity
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.navidrome.StarTarget
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.LibraryTrackPlayer
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import com.adagiostream.android.service.player.MusicQueueManager
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.awaitSettled
import com.adagiostream.android.testutil.mockSlow
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import com.adagiostream.android.service.library.StarChange
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * NavidromeLibraryViewModel state-machine tests using Turbine (baw.2.3).
 *
 * Tests the Idle → Loading → Loaded / Empty / Error transition for each browse
 * level (artists, albums, tracks), plus no-account idle behaviour.
 *
 * Architecture: [AccountRepository] is faked inline with a [MutableStateFlow].
 * [NavidromeApi] is backed by [MockWebServer] so the network layer is exercised
 * without real network I/O.
 */
class NavidromeLibraryViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var api: NavidromeApi
    private lateinit var viewModel: NavidromeLibraryViewModel

    // Records what the browse→play bridge would start (baw.3.8).
    private val playedSources = mutableListOf<PlaybackSource.Library>()
    private val playedUrls = mutableListOf<String>()
    private val fakeTrackPlayer = object : LibraryTrackPlayer {
        override fun playLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long) {
            playedSources += source
            playedUrls += streamUrl
        }
        override fun stop() {}
    }

    // Fake AccountRepository — simple MutableStateFlow, no Android dependencies.
    private val fakeAccountsFlow = MutableStateFlow<List<Account>>(emptyList())
    private val fakeAccountRepository = object : AccountRepository {
        override val accounts: StateFlow<List<Account>> = fakeAccountsFlow
    }

    // Live settings feed — drives offline mode (baw.12).
    private val settingsFlow = MutableStateFlow(AppSettings())
    private val fakePersistenceService = mockk<PersistenceService> {
        every { settings } returns settingsFlow
        every { loadSettingsSync() } answers { settingsFlow.value }
    }

    // Track id -> local file, for the coordinator's local-first lookup.
    private val localPaths = mutableMapOf<String, String>()

    // Download index feed — drives the offline downloaded-tracks listing (baw.12).
    private val completedDownloadsFlow = MutableStateFlow<List<DownloadEntity>>(emptyList())
    private val starChangesFlow = MutableSharedFlow<StarChange>(extraBufferCapacity = 16)
    private val fakeLibraryRepository = mockk<MusicLibraryRepository>(relaxed = true) {
        every { starChanges } returns starChangesFlow
        every { observeCompletedDownloads() } returns completedDownloadsFlow
        coEvery { downloadedTracks() } returns emptyList()
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()

        val client = testHttpClient()

        api = NavidromeApi(
            client = client,
            host = server.url("/").toString().trimEnd('/'),
            username = "alice",
            password = "sesame",
        )

        val factory = NavidromeApiFactory { host, username, password ->
            NavidromeApi(client = client, host = host, username = username, password = password)
        }

        viewModel = NavidromeLibraryViewModel(
            accountRepository = fakeAccountRepository,
            navidromeApiFactory = factory,
            musicPlaybackCoordinator = MusicPlaybackCoordinator(
                MusicQueueManager(),
                fakeTrackPlayer,
                downloadLocator = { localPaths[it] },
                persistenceService = fakePersistenceService,
            ),
            persistenceService = fakePersistenceService,
            libraryRepository = fakeLibraryRepository,
            // No ABS account in these tests — the podcast-library probe never
            // fires (apiFrom returns null → podcastsAvailable stays false).
            audiobookshelfApiProvider = mockk<AudiobookshelfApiProvider> {
                every { apiFrom(any()) } returns null
            },
        )
        mainDispatcherRule.track(viewModel)
    }

    @After
    fun tearDown() {
        server.close()
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private suspend fun setSubsonicAccount() {
        fakeAccountsFlow.value = listOf(
            Account(
                id = "test-subsonic",
                name = "My Navidrome",
                type = AccountType.Subsonic(
                    host = server.url("/").toString().trimEnd('/'),
                    username = "alice",
                    password = "sesame",
                ),
            ),
        )
        // The VM's init collector builds the API asynchronously — without this,
        // a load*() call racing ahead of it no-ops on a null api and the test
        // times out waiting for a state that never comes (beads_adagio-k77).
        viewModel.api.first { it != null }
    }

    private fun mockOk(body: String): MockResponse =
        MockResponse.Builder().code(200).body(body).build()

    // -------------------------------------------------------------------------
    // Initial state
    // -------------------------------------------------------------------------

    @Test
    fun `initial artistsState is Idle`() = runTest {
        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `api is null when no Subsonic account configured`() = runTest {
        viewModel.api.test(timeout = 10.seconds) {
            assertNull(awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `api becomes non-null when Subsonic account is added`() = runTest {
        viewModel.api.test(timeout = 10.seconds) {
            assertNull(awaitItem()) // initial: no account
            setSubsonicAccount()
            val resolved = awaitItem()
            assertTrue("api should be non-null after account is set", resolved != null)
            cancelAndIgnoreRemainingEvents()
        }
    }

    // -------------------------------------------------------------------------
    // loadArtists — state machine
    // -------------------------------------------------------------------------

    @Test
    fun `loadArtists transitions Idle then Loading then Loaded on success`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockSlow(ARTISTS_OK_FIXTURE))

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())

            viewModel.loadArtists()

            val loading = awaitItem()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loading, loading)

            val loaded = awaitItem()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, loaded)

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadArtists populates artists list on success`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTISTS_OK_FIXTURE))

        viewModel.loadArtists()

        // Wait for completion
        viewModel.artistsState.test(timeout = 10.seconds) {
            // Consume until Loaded
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                val s = awaitItem()
                states.add(s)
                if (s == NavidromeLibraryViewModel.LoadState.Loaded) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        val artists = viewModel.artists.value
        assertEquals(2, artists.size)
        val names = artists.map { it.name }
        assertTrue(names.contains("Blur"))
        assertTrue(names.contains("Coldplay"))
    }

    @Test
    fun `loadArtists transitions to Empty when server returns no artists`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTISTS_EMPTY_FIXTURE))

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists()
            val result = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, result)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadArtists transitions to Error on auth failure`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong credentials"}}}"""),
        )

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists()
            val result = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertTrue("Expected Error state", result is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a load error never shows server text holding the login`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":50,"message":"Library of alice is locked"}}}"""),
        )

        viewModel.loadArtists()
        val state = viewModel.artistsState.first { it is NavidromeLibraryViewModel.LoadState.Error }

        assertEquals("Subsonic error 50.", (state as NavidromeLibraryViewModel.LoadState.Error).message)
    }

    @Test
    fun `loadArtists is no-op when no Subsonic account configured`() = runTest {
        // No setSubsonicAccount() call

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists()
            // Should remain Idle — no state change
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadArtists is no-op while already Loading`() = runTest {
        setSubsonicAccount()
        // Delayed response holds the Loading window open so the second call
        // reliably lands while the first is still in flight.
        server.enqueue(mockSlow(ARTISTS_OK_FIXTURE))

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists() // triggers Loading
            awaitItem() // Loading

            // Second call should be a no-op
            viewModel.loadArtists()

            // Let the first request finish before the test ends — otherwise its
            // coroutine, still blocked on Dispatchers.IO, resumes onto a reset
            // Main dispatcher and poisons a later test (same pattern as
            // NavidromePlaylistViewModelTest). Exactly ONE Loaded also proves
            // the second call was a no-op (only one response is enqueued).
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    // -------------------------------------------------------------------------
    // loadAlbums — state machine
    // -------------------------------------------------------------------------

    @Test
    fun `loadAlbums transitions to Loaded and populates artistAlbums`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))

        val fakeArtist = com.adagiostream.android.service.navidrome.Artist(
            id = "ar1", name = "Radiohead", albumCount = 2, updatedAt = 0,
        )

        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbums(fakeArtist.id)
            val result = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, result)
            cancelAndIgnoreRemainingEvents()
        }

        val albums = viewModel.artistAlbums.value
        assertEquals(2, albums.size)
    }

    @Test
    fun `loadAlbums sorts by year then title`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))

        val fakeArtist = com.adagiostream.android.service.navidrome.Artist(
            id = "ar1", name = "Radiohead", albumCount = 2, updatedAt = 0,
        )
        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbums(fakeArtist.id)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val albums = viewModel.artistAlbums.value
        // 1997 should come before 2000
        assertEquals(1997, albums.first().year)
        assertEquals(2000, albums.last().year)
    }

    // -------------------------------------------------------------------------
    // loadTracks — state machine
    // -------------------------------------------------------------------------

    @Test
    fun `loadTracks transitions to Loaded and exposes artistName`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))

        val fakeAlbum = com.adagiostream.android.service.navidrome.Album(
            id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 0,
        )

        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks(fakeAlbum.id)
            val result = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, result)
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals("Radiohead", viewModel.selectedAlbumArtistName.value)
        assertEquals(3, viewModel.albumTracks.value.size)
    }

    @Test
    fun `loadTracks artist display name is from artist field not artistId`() = runTest {
        setSubsonicAccount()
        // Album response with no artist field — artistName must be null
        server.enqueue(
            mockOk(
                """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{"id":"al2","artistId":"ar1","title":"Kid A","song":[]}}}""",
            ),
        )

        val fakeAlbum = com.adagiostream.android.service.navidrome.Album(
            id = "al2", artistId = "ar1", title = "Kid A", updatedAt = 0,
        )
        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks(fakeAlbum.id)
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        // Must be null, not "ar1" (iOS bug was using artistId here)
        assertNull(
            "artistName must be null when server omits 'artist' field, never the artistId",
            viewModel.selectedAlbumArtistName.value,
        )
    }

    // -------------------------------------------------------------------------
    // Browse → play bridge (baw.3.8)
    // -------------------------------------------------------------------------

    @Test
    fun `playTrack enqueues the whole album and starts from the tapped index`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))

        val fakeAlbum = com.adagiostream.android.service.navidrome.Album(
            id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 0,
        )
        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks(fakeAlbum.id)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.albumTracks.value
        assertEquals(3, tracks.size)
        // Tap the 2nd track (Paranoid Android, t2).
        viewModel.playTrack(tracks[1])

        assertEquals(1, playedSources.size)
        val source = playedSources.first()
        assertEquals(3, source.queue.size)          // whole album enqueued
        assertEquals(1, source.index)               // started from tapped index
        assertEquals("t2", source.currentTrack.id)
    }

    @Test
    fun `playTrack is a no-op when no Subsonic account is configured`() = runTest {
        // No account → no api. Calling playTrack must not start anything.
        viewModel.playTrack(com.adagiostream.android.testutil.TestFixtures.makeTrack())
        assertTrue(playedSources.isEmpty())
    }

    // -------------------------------------------------------------------------
    // retryArtists
    // -------------------------------------------------------------------------

    @Test
    fun `retryArtists resets to Idle then triggers fresh load`() = runTest {
        setSubsonicAccount()
        // First load fails
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Auth error"}}}"""),
        )
        // Retry load succeeds
        server.enqueue(mockOk(ARTISTS_OK_FIXTURE))

        // Drive to Error
        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists()
            val errorState = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertTrue("Should be Error state", errorState is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }

        // Retry
        viewModel.artistsState.test(timeout = 10.seconds) {
            viewModel.retryArtists()
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last() == NavidromeLibraryViewModel.LoadState.Loaded) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, viewModel.artistsState.value)
    }

    // -------------------------------------------------------------------------
    // retryAlbums / retryTracks after a failed first fetch (beads_adagio-bkd)
    // — the failed fetch never populated selectedArtist/selectedAlbum, so retry
    // must fall back to the stored requested ID.
    // -------------------------------------------------------------------------

    @Test
    fun `retryAlbums works when the first fetch failed before selectedArtist was set`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"boom"}}}"""),
        )
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))

        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbums("ar1")
            assertTrue(awaitSettled(NavidromeLibraryViewModel.LoadState.Loading) is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }
        assertNull(viewModel.selectedArtist.value)

        viewModel.albumsState.test(timeout = 10.seconds) {
            viewModel.retryAlbums()
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last() == NavidromeLibraryViewModel.LoadState.Loaded) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, viewModel.albumsState.value)
        // selectedArtist is populated from the getArtist response for the title bar.
        assertEquals("ar1", viewModel.selectedArtist.value?.id)
        assertEquals(2, viewModel.artistAlbums.value.size)
    }

    @Test
    fun `retryTracks works when the first fetch failed before selectedAlbum was set`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":0,"message":"boom"}}}"""),
        )
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))

        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks("al1")
            assertTrue(awaitSettled(NavidromeLibraryViewModel.LoadState.Loading) is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }
        assertNull(viewModel.selectedAlbum.value)

        viewModel.tracksState.test(timeout = 10.seconds) {
            viewModel.retryTracks()
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last() == NavidromeLibraryViewModel.LoadState.Loaded) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, viewModel.tracksState.value)
        // selectedAlbum is populated from the getAlbum response for the header.
        assertEquals("al1", viewModel.selectedAlbum.value?.id)
        assertEquals(3, viewModel.albumTracks.value.size)
    }

    // -------------------------------------------------------------------------
    // Album browse list (baw.9.1) — loadAlbumBrowseList / selectAlbumListType
    // -------------------------------------------------------------------------

    @Test
    fun `initial albumBrowseState is Idle and default list type is Newest`() = runTest {
        assertEquals(
            com.adagiostream.android.service.navidrome.AlbumListType.NEWEST,
            viewModel.albumListType.value,
        )
        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadAlbumBrowseList transitions Idle then Loading then Loaded on success`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockSlow(ALBUM_LIST_OK_FIXTURE))

        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbumBrowseList()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loading, awaitItem())
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(2, viewModel.albumBrowseList.value.size)
    }

    @Test
    fun `loadAlbumBrowseList transitions to Empty when server returns no albums`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_LIST_EMPTY_FIXTURE))

        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbumBrowseList()
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadAlbumBrowseList is no-op when no Subsonic account configured`() = runTest {
        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbumBrowseList()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `selectAlbumListType updates the picker and reloads with the new type`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_LIST_OK_FIXTURE))
        server.enqueue(mockOk(ALBUM_LIST_EMPTY_FIXTURE))

        // First load — default NEWEST.
        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbumBrowseList()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        // Switch to RANDOM — must re-request (not a no-op) and land on Empty.
        viewModel.albumBrowseState.test(timeout = 10.seconds) {
            viewModel.selectAlbumListType(com.adagiostream.android.service.navidrome.AlbumListType.RANDOM)
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last() == NavidromeLibraryViewModel.LoadState.Empty) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(
            com.adagiostream.android.service.navidrome.AlbumListType.RANDOM,
            viewModel.albumListType.value,
        )

        val request = server.takeRequest()
        assertEquals("newest", request.url.queryParameter("type"))
        val secondRequest = server.takeRequest()
        assertEquals("random", secondRequest.url.queryParameter("type"))
    }

    // -------------------------------------------------------------------------
    // Genre browse (baw.2.4) — loadGenres state machine
    // -------------------------------------------------------------------------

    @Test
    fun `initial genresState is Idle`() = runTest {
        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadGenres transitions Idle then Loading then Loaded on success`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockSlow(GENRES_OK_FIXTURE))

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loading, awaitItem())
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadGenres populates genres list sorted alphabetically by name`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRES_OK_FIXTURE))

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val genres = viewModel.genres.value
        assertEquals(3, genres.size)
        // Sorted alphabetically: Classical, Jazz, Rock
        assertEquals("Classical", genres[0].name)
        assertEquals("Jazz", genres[1].name)
        assertEquals("Rock", genres[2].name)
    }

    @Test
    fun `loadGenres transitions to Empty when server returns no genres`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRES_EMPTY_FIXTURE))

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadGenres transitions to Error on auth failure`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong credentials"}}}"""),
        )

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            val result = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertTrue("Expected Error state", result is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadGenres is no-op when no Subsonic account configured`() = runTest {
        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadGenres is no-op while already Loading`() = runTest {
        setSubsonicAccount()
        // Delayed response holds the Loading window open for the second call.
        server.enqueue(mockSlow(GENRES_OK_FIXTURE))

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            awaitItem() // Loading
            viewModel.loadGenres() // second call — no-op

            // Drain the in-flight IO request before the test ends (see
            // `loadArtists is no-op while already Loading`) — exactly ONE
            // Loaded proves the second call was a no-op.
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `retryGenres resets to Idle then triggers fresh load`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Auth error"}}}"""),
        )
        server.enqueue(mockOk(GENRES_OK_FIXTURE))

        viewModel.genresState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadGenres()
            val errorState = awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            assertTrue("Should be Error state", errorState is NavidromeLibraryViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.genresState.test(timeout = 10.seconds) {
            viewModel.retryGenres()
            val states = mutableListOf<NavidromeLibraryViewModel.LoadState>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last() == NavidromeLibraryViewModel.LoadState.Loaded) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, viewModel.genresState.value)
    }

    // -------------------------------------------------------------------------
    // Genre detail — loadSongsByGenre state machine (baw.2.4)
    // -------------------------------------------------------------------------

    @Test
    fun `loadSongsByGenre transitions to Loaded and populates genreTracks`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(2, viewModel.genreTracks.value.size)
    }

    @Test
    fun `loadSongsByGenre sorts tracks alphabetically by title`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.genreTracks.value
        assertEquals(2, tracks.size)
        // Alphabetical: "Bohemian Rhapsody" < "We Will Rock You"
        assertEquals("Bohemian Rhapsody", tracks[0].title)
        assertEquals("We Will Rock You", tracks[1].title)
    }

    @Test
    fun `loadSongsByGenre exposes artist NAME not artistId`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.genreTracks.value
        // artist field must be the human-readable name from "artist" JSON field, never the artistId
        assertTrue(
            "All tracks must have artist name 'Queen' from the 'artist' field, not the artistId 'ar1'",
            tracks.all { it.artist == "Queen" },
        )
    }

    @Test
    fun `loadSongsByGenre transitions to Empty when server returns no songs`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_EMPTY_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Empty Genre", songCount = 0, albumCount = 0,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadSongsByGenre is no-op when same genre already Loaded`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        // First load
        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        // Second call with the same genre — no-op; no new Loading emitted
        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitItem()) // current state
            viewModel.loadSongsByGenre(fakeGenre)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadSongsByGenre is no-op when no Subsonic account configured`() = runTest {
        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // -------------------------------------------------------------------------
    // Genre browse → play bridge (baw.2.4 + baw.3.8)
    // -------------------------------------------------------------------------

    @Test
    fun `playGenreTrack enqueues genre tracks and starts from tapped index`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(GENRE_SONGS_FIXTURE))

        val fakeGenre = com.adagiostream.android.service.navidrome.SubsonicGenre(
            name = "Rock", songCount = 2, albumCount = 1,
        )

        viewModel.genreTracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadSongsByGenre(fakeGenre)
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.genreTracks.value
        assertEquals(2, tracks.size)
        // Tap the second track (We Will Rock You, sg1 — index 1 after alpha sort)
        viewModel.playGenreTrack(tracks[1])

        assertEquals(1, playedSources.size)
        val source = playedSources.first()
        assertEquals(2, source.queue.size)           // whole genre queue enqueued
        assertEquals(1, source.index)                // started from tapped index
        assertEquals(tracks[1].id, source.currentTrack.id)
    }

    @Test
    fun `playGenreTrack is no-op when no Subsonic account configured`() = runTest {
        viewModel.playGenreTrack(com.adagiostream.android.testutil.TestFixtures.makeTrack())
        assertTrue(playedSources.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Offline mode (baw.12)
    // -------------------------------------------------------------------------

    @Test
    fun `offline mode suppresses all network browse loads`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)
        // If any load slipped through, this response would be consumed.
        server.enqueue(mockOk(ARTISTS_OK_FIXTURE))

        viewModel.loadArtists()
        viewModel.loadGenres()
        viewModel.loadAlbumBrowseList()
        viewModel.loadAlbums("ar1")
        viewModel.loadTracks("al1")
        viewModel.loadSongsByGenre(
            com.adagiostream.android.service.navidrome.SubsonicGenre(name = "Rock", songCount = 1, albumCount = 1),
        )
        viewModel.toggleStar(com.adagiostream.android.testutil.TestFixtures.makeTrack())

        assertEquals("no network request may fire in offline mode", 0, server.requestCount)
        assertEquals(NavidromeLibraryViewModel.LoadState.Idle, viewModel.artistsState.value)
        assertEquals(NavidromeLibraryViewModel.LoadState.Idle, viewModel.genresState.value)
        assertEquals(NavidromeLibraryViewModel.LoadState.Idle, viewModel.albumBrowseState.value)
        assertEquals(NavidromeLibraryViewModel.LoadState.Idle, viewModel.genreTracksState.value)
        // Album/track detail settle from the download cache instead of sticking at
        // Idle (= infinite spinner) — beads_adagio-qz2, covered below.
    }

    // beads_adagio-qz2: offline detail screens used to stay Idle forever.

    @Test
    fun `offline loadAlbums settles to cached albums that have downloads without a request`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)
        val beatles = com.adagiostream.android.service.navidrome.Artist(id = "ar1", name = "Beatles", updatedAt = 0)
        coEvery { fakeLibraryRepository.cachedArtists() } returns listOf(beatles)
        coEvery { fakeLibraryRepository.cachedAlbumsForArtist("ar1") } returns listOf(
            com.adagiostream.android.service.navidrome.Album(id = "al1", artistId = "ar1", title = "Abbey Road", updatedAt = 0),
            com.adagiostream.android.service.navidrome.Album(id = "al2", artistId = "ar1", title = "Help!", updatedAt = 0),
        )
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d1", albumId = "al1", artistId = "ar1"),
        )

        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbums("ar1")
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf("al1"), viewModel.artistAlbums.value.map { it.id })
        assertEquals("Beatles", viewModel.selectedArtist.value?.name)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `offline loadAlbums with nothing downloaded settles to Empty not Idle`() = runTest {
        settingsFlow.value = AppSettings(offlineMode = true)
        coEvery { fakeLibraryRepository.cachedArtists() } returns emptyList()
        coEvery { fakeLibraryRepository.cachedAlbumsForArtist("ar1") } returns emptyList()

        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            // No account at all: offline browse must still settle (baw.17 — downloads need no account).
            viewModel.loadAlbums("ar1")
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `offline loadTracks settles to the album's downloaded tracks without a request`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)
        coEvery { fakeLibraryRepository.cachedAlbum("al1") } returns
            com.adagiostream.android.service.navidrome.Album(id = "al1", artistId = "ar1", title = "Abbey Road", updatedAt = 0)
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d2", albumId = "al1", artist = "Beatles", trackNumber = 2),
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "dx", albumId = "other"),
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d1", albumId = "al1", artist = "Beatles", trackNumber = 1),
        )

        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks("al1")
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(listOf("d1", "d2"), viewModel.albumTracks.value.map { it.id })
        assertEquals("Abbey Road", viewModel.selectedAlbum.value?.title)
        assertEquals("Beatles", viewModel.selectedAlbumArtistName.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `offline loadTracks with nothing downloaded settles to Empty not Idle`() = runTest {
        settingsFlow.value = AppSettings(offlineMode = true)
        coEvery { fakeLibraryRepository.cachedAlbum("al1") } returns null

        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks("al1")
            assertEquals(NavidromeLibraryViewModel.LoadState.Empty, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `browse loads work again after offline mode is turned off`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)
        viewModel.loadArtists()
        assertEquals(0, server.requestCount)

        settingsFlow.value = AppSettings(offlineMode = false)
        server.enqueue(mockOk(ARTISTS_OK_FIXTURE))

        viewModel.artistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadArtists()
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `offlineMode state mirrors persisted settings`() = runTest {
        assertEquals(false, viewModel.offlineMode.value)
        settingsFlow.value = AppSettings(offlineMode = true)
        assertEquals(true, viewModel.offlineMode.value)
    }

    @Test
    fun `downloadedTracks refreshes from the repository when the download index changes`() = runTest {
        val downloaded = listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d1", title = "One"),
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d2", title = "Two"),
        )
        coEvery { fakeLibraryRepository.downloadedTracks() } returns downloaded
        completedDownloadsFlow.value = listOf(mockk(relaxed = true))

        assertEquals(listOf("d1", "d2"), viewModel.downloadedTracks.value.map { it.id })
    }

    // M1 (PR #53 review): offline is part of the detail-load cache key — an
    // already-Loaded list must be re-fetched when offline mode flips.

    @Test
    fun `loadTracks reloads downloads-only after flipping offline and full list after flipping back`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))
        coEvery { fakeLibraryRepository.cachedAlbum("al1") } returns
            com.adagiostream.android.service.navidrome.Album(id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 0)
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "t1", albumId = "al1"),
        )

        viewModel.albumTracks.test(timeout = 10.seconds) {
            assertEquals(emptyList<com.adagiostream.android.service.navidrome.Track>(), awaitItem())
            viewModel.loadTracks("al1")
            while (awaitItem().size != 3) Unit // online: whole album

            settingsFlow.value = AppSettings(offlineMode = true)
            viewModel.offlineMode.first { it }
            viewModel.loadTracks("al1")
            assertEquals(listOf("t1"), awaitItem().map { it.id })
            assertEquals("offline reload must not hit the network", 1, server.requestCount)

            settingsFlow.value = AppSettings(offlineMode = false)
            viewModel.offlineMode.first { !it }
            viewModel.tracksState.first { it == NavidromeLibraryViewModel.LoadState.Loaded } // offline load settled
            viewModel.loadTracks("al1")
            while (awaitItem().size != 3) Unit // back online: whole album again
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `loadAlbums reloads downloads-only after flipping offline`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))
        coEvery { fakeLibraryRepository.cachedArtists() } returns emptyList()
        coEvery { fakeLibraryRepository.cachedAlbumsForArtist("ar1") } returns listOf(
            com.adagiostream.android.service.navidrome.Album(id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 0),
            com.adagiostream.android.service.navidrome.Album(id = "al2", artistId = "ar1", title = "Kid A", updatedAt = 0),
        )
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "t1", albumId = "al1"),
        )

        viewModel.artistAlbums.test(timeout = 10.seconds) {
            assertEquals(emptyList<com.adagiostream.android.service.navidrome.Album>(), awaitItem())
            viewModel.loadAlbums("ar1")
            while (awaitItem().size != 2) Unit // online: both albums

            settingsFlow.value = AppSettings(offlineMode = true)
            viewModel.offlineMode.first { it }
            viewModel.loadAlbums("ar1")
            assertEquals(listOf("al1"), awaitItem().map { it.id })
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1, server.requestCount)
    }

    // qz2 LOW: an online load with no account must not flip the cache key, or the
    // downloads-only list survives once an account is configured.
    @Test
    fun `loadTracks refetches after going online with no account then adding one`() = runTest {
        settingsFlow.value = AppSettings(offlineMode = true)
        viewModel.offlineMode.first { it }
        coEvery { fakeLibraryRepository.cachedAlbum("al1") } returns
            com.adagiostream.android.service.navidrome.Album(id = "al1", artistId = "ar1", title = "OK Computer", updatedAt = 0)
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "t1", albumId = "al1"),
        )
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE))

        viewModel.albumTracks.test(timeout = 10.seconds) {
            assertEquals(emptyList<com.adagiostream.android.service.navidrome.Track>(), awaitItem())
            viewModel.loadTracks("al1")
            assertEquals(listOf("t1"), awaitItem().map { it.id })
            viewModel.tracksState.first { it == NavidromeLibraryViewModel.LoadState.Loaded }

            settingsFlow.value = AppSettings(offlineMode = false)
            viewModel.offlineMode.first { !it }
            viewModel.loadTracks("al1") // no account yet: no-op
            assertEquals(0, server.requestCount)

            setSubsonicAccount()
            viewModel.loadTracks("al1")
            while (awaitItem().size != 3) Unit // full album fetched
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(1, server.requestCount)
    }

    // T1: offline playTrack with no account plays the local file, no network.
    @Test
    fun `offline playTrack without an account plays the local file with no request`() = runTest {
        settingsFlow.value = AppSettings(offlineMode = true)
        viewModel.offlineMode.first { it }
        localPaths["d1"] = "/data/music/downloads/d1.mp3"
        coEvery { fakeLibraryRepository.cachedAlbum("al1") } returns null
        coEvery { fakeLibraryRepository.downloadedTracks() } returns listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d1", albumId = "al1"),
        )
        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks("al1")
            assertEquals(NavidromeLibraryViewModel.LoadState.Loaded, awaitSettled(NavidromeLibraryViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        viewModel.playTrack(viewModel.albumTracks.value.single())

        assertEquals("d1", playedSources.single().currentTrack.id)
        assertTrue(playedUrls.single().let { it.startsWith("file:") && it.endsWith("d1.mp3") })
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `playDownloadedTrack enqueues the downloaded list and starts from the tapped index`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)

        val downloaded = listOf(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d1", title = "One"),
            com.adagiostream.android.testutil.TestFixtures.makeTrack(id = "d2", title = "Two"),
        )
        coEvery { fakeLibraryRepository.downloadedTracks() } returns downloaded
        completedDownloadsFlow.value = listOf(mockk(relaxed = true))

        viewModel.playDownloadedTrack(downloaded[1])

        assertEquals(1, playedSources.size)
        val source = playedSources.first()
        assertEquals(2, source.queue.size) // whole downloaded list enqueued
        assertEquals(1, source.index) // started from tapped index
        assertEquals("d2", source.currentTrack.id)
        assertEquals("no network request may fire for offline playback", 0, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // Album / artist star toggle (beads_adagio-4ik; iOS NavidromeStarButton)
    // -------------------------------------------------------------------------

    @Test
    fun `loadTracks exposes album starred state and toggleAlbumStar unstars it`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ALBUM_DETAIL_FIXTURE.replace("\"year\": 1997,", "\"year\": 1997, \"starred\": \"2024-01-01T00:00:00Z\",")))
        viewModel.tracksState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadTracks("al1")
            awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            cancelAndIgnoreRemainingEvents()
        }
        assertTrue(viewModel.selectedAlbum.value!!.starred)
        server.takeRequest() // getAlbum

        server.enqueue(mockOk("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))
        viewModel.toggleAlbumStar()

        assertEquals(false, viewModel.selectedAlbum.value!!.starred) // optimistic
        val request = server.takeRequest()
        assertEquals("/rest/unstar.view", request.url.encodedPath)
        assertEquals("al1", request.url.queryParameter("albumId"))
        assertEquals(null, request.url.queryParameter("id"))
        coVerify(timeout = 5000) { fakeLibraryRepository.setStarred(any(), StarTarget.ALBUM, "al1", false) }
    }

    private fun scope() = "${server.url("/").toString().trimEnd('/')}|alice"

    private suspend fun openArtist() {
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))
        viewModel.loadAlbums("ar1")
        viewModel.albumsState.first { it == NavidromeLibraryViewModel.LoadState.Loaded }
    }

    @Test
    fun `a star recorded elsewhere updates the open artist's album list and selected album`() = runTest {
        setSubsonicAccount()
        openArtist()
        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)

        starChangesFlow.emit(StarChange(scope(), StarTarget.ALBUM, "al1", true))

        assertEquals(true, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)
        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al2" }.starred)
    }

    @Test
    fun `a song star does not star the album or artist that share its id`() = runTest {
        setSubsonicAccount()
        openArtist()

        starChangesFlow.emit(StarChange(scope(), StarTarget.SONG, "al1", true))
        starChangesFlow.emit(StarChange(scope(), StarTarget.SONG, "ar1", true))

        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)
        assertEquals(false, viewModel.selectedArtist.value!!.starred)

        starChangesFlow.emit(StarChange(scope(), StarTarget.ARTIST, "ar1", true))
        assertEquals(true, viewModel.selectedArtist.value!!.starred)
    }

    @Test
    fun `an unrelated later change does not bring back a star the server no longer has`() = runTest {
        setSubsonicAccount()
        openArtist()
        starChangesFlow.emit(StarChange(scope(), StarTarget.ALBUM, "al1", true)) // star A here
        assertEquals(true, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)

        // Unstarred from another client; reload gets the server's value.
        server.takeRequest()
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))
        viewModel.retryAlbums()
        viewModel.albumsState.first { it == NavidromeLibraryViewModel.LoadState.Loaded }
        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)

        starChangesFlow.emit(StarChange(scope(), StarTarget.ALBUM, "al2", true)) // star something else

        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)
        assertEquals(true, viewModel.artistAlbums.value.first { it.id == "al2" }.starred)
    }

    @Test
    fun `a change from another account is ignored`() = runTest {
        setSubsonicAccount()
        openArtist()

        starChangesFlow.emit(StarChange("other-host|bob", StarTarget.ALBUM, "al1", true))

        assertEquals(false, viewModel.artistAlbums.value.first { it.id == "al1" }.starred)
    }

    @Test
    fun `toggleArtistStar stars the artist and reverts on API error`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(ARTIST_DETAIL_FIXTURE))
        viewModel.albumsState.test(timeout = 10.seconds) {
            assertEquals(NavidromeLibraryViewModel.LoadState.Idle, awaitItem())
            viewModel.loadAlbums("ar1")
            awaitSettled(NavidromeLibraryViewModel.LoadState.Loading)
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(false, viewModel.selectedArtist.value!!.starred)
        server.takeRequest() // getArtist

        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Forbidden"}}}"""),
        )
        viewModel.selectedArtist.test(timeout = 10.seconds) {
            assertEquals(false, awaitItem()!!.starred)
            viewModel.toggleArtistStar()
            assertEquals(true, awaitItem()!!.starred)  // optimistic
            assertEquals(false, awaitItem()!!.starred) // reverted
            cancelAndIgnoreRemainingEvents()
        }
        val request = server.takeRequest()
        assertEquals("/rest/star.view", request.url.encodedPath)
        assertEquals("ar1", request.url.queryParameter("artistId"))
        assertEquals(null, request.url.queryParameter("id"))
        coVerify(exactly = 0) { fakeLibraryRepository.setStarred(any(), any(), any(), any()) } // failed -> nothing recorded
    }

    private val starFailed =
        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Forbidden"}}}"""

    private suspend fun openAlbum(id: String, fixture: String) {
        server.enqueue(mockOk(fixture))
        viewModel.loadTracks(id)
        viewModel.tracksState.first { it == NavidromeLibraryViewModel.LoadState.Loaded }
        server.takeRequest() // getAlbum
    }

    @Test
    fun `toggleAlbumStar reverts and surfaces the API error on failure`() = runTest {
        setSubsonicAccount()
        openAlbum("al1", ALBUM_DETAIL_FIXTURE)
        server.enqueue(mockOk(starFailed))

        viewModel.toggleAlbumStar()
        assertEquals(true, viewModel.selectedAlbum.value!!.starred) // optimistic
        viewModel.starError.first { it != null }

        assertEquals("Authentication failed. Check your username and password in Settings → Accounts.", viewModel.starError.value)
        assertEquals(false, viewModel.selectedAlbum.value!!.starred) // reverted
        viewModel.clearStarError()
        assertEquals(null, viewModel.starError.value)
    }

    @Test
    fun `star toggles offline tell the user and fire no request`() = runTest {
        setSubsonicAccount()
        openAlbum("al1", ALBUM_DETAIL_FIXTURE)
        settingsFlow.value = AppSettings(offlineMode = true)
        viewModel.offlineMode.first { it }
        val before = server.requestCount

        viewModel.toggleAlbumStar()

        assertEquals("You're offline. Turn off Offline Mode to change stars.", viewModel.starError.value)
        assertEquals(false, viewModel.selectedAlbum.value!!.starred)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun `a second tap while the first star request is in flight is ignored`() = runTest {
        setSubsonicAccount()
        openAlbum("al1", ALBUM_DETAIL_FIXTURE)
        server.enqueue(
            MockResponse.Builder().code(200).body(starFailed).bodyDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS).build(),
        )

        viewModel.toggleAlbumStar()
        viewModel.toggleAlbumStar() // would otherwise un-star optimistically and send a 2nd request
        assertEquals(true, viewModel.selectedAlbum.value!!.starred)
        viewModel.starError.first { it != null }

        assertEquals(false, viewModel.selectedAlbum.value!!.starred)
        assertEquals(2, server.requestCount) // getAlbum + one star
    }

    @Test
    fun `a late star failure is ignored after navigating to another album`() = runTest {
        setSubsonicAccount()
        openAlbum("al1", ALBUM_DETAIL_FIXTURE)
        val albumB = ALBUM_DETAIL_FIXTURE
            .replace("\"id\": \"al1\"", "\"id\": \"al9\"")
            .replace("\"year\": 1997,", "\"year\": 1997, \"starred\": \"2024-01-01T00:00:00Z\",")
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/rest/star.view") {
                    MockResponse.Builder().code(200).body(starFailed)
                        .bodyDelay(400, java.util.concurrent.TimeUnit.MILLISECONDS).build()
                } else {
                    mockOk(albumB)
                }
        }

        viewModel.toggleAlbumStar() // album A, response arrives late
        viewModel.loadTracks("al9")
        viewModel.selectedAlbum.first { it?.id == "al9" }
        viewModel.starError.first { it != null }

        assertEquals("al9", viewModel.selectedAlbum.value!!.id)
        assertEquals(true, viewModel.selectedAlbum.value!!.starred) // B untouched by A's revert
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    companion object {
        private const val ARTISTS_OK_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "artists": {
                  "index": [
                    {"name":"B","artist":[{"id":"ar2","name":"Blur","albumCount":7}]},
                    {"name":"C","artist":[{"id":"ar3","name":"Coldplay","albumCount":9}]}
                  ]
                }
              }
            }
        """

        private const val ARTISTS_EMPTY_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "artists": { "index": [] }
              }
            }
        """

        private const val ARTIST_DETAIL_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "artist": {
                  "id": "ar1",
                  "name": "Radiohead",
                  "albumCount": 2,
                  "album": [
                    {"id":"al2","artistId":"ar1","name":"Kid A","songCount":10,"year":2000},
                    {"id":"al1","artistId":"ar1","name":"OK Computer","songCount":12,"year":1997}
                  ]
                }
              }
            }
        """

        private const val ALBUM_DETAIL_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "album": {
                  "id": "al1",
                  "artistId": "ar1",
                  "artist": "Radiohead",
                  "title": "OK Computer",
                  "year": 1997,
                  "songCount": 3,
                  "song": [
                    {"id":"t1","albumId":"al1","artistId":"ar1","title":"Airbag","track":1,"duration":229},
                    {"id":"t2","albumId":"al1","artistId":"ar1","title":"Paranoid Android","track":2,"duration":387},
                    {"id":"t3","albumId":"al1","artistId":"ar1","title":"Karma Police","track":3,"duration":261}
                  ]
                }
              }
            }
        """

        // Album list fixtures (baw.9.1)

        private const val ALBUM_LIST_OK_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "albumList2": {
                  "album": [
                    {"id":"al1","artistId":"ar1","name":"OK Computer","songCount":12,"year":1997},
                    {"id":"al2","artistId":"ar1","name":"Kid A","songCount":10,"year":2000}
                  ]
                }
              }
            }
        """

        private const val ALBUM_LIST_EMPTY_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "albumList2": { "album": [] }
              }
            }
        """

        // Genre fixtures (baw.2.4)

        private const val GENRES_OK_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "genres": {
                  "genre": [
                    {"value":"Rock","songCount":42,"albumCount":8},
                    {"value":"Jazz","songCount":15,"albumCount":3},
                    {"value":"Classical","songCount":7,"albumCount":2}
                  ]
                }
              }
            }
        """

        private const val GENRES_EMPTY_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "genres": { "genre": [] }
              }
            }
        """

        /**
         * Two Rock songs returned in unsorted order (We Will Rock You first, Bohemian Rhapsody second)
         * so that the sort-by-title test can verify the ViewModel sorts them correctly.
         */
        private const val GENRE_SONGS_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "songsByGenre": {
                  "song": [
                    {"id":"sg1","albumId":"al1","artistId":"ar1","title":"We Will Rock You","artist":"Queen","track":1,"duration":121},
                    {"id":"sg2","albumId":"al1","artistId":"ar1","title":"Bohemian Rhapsody","artist":"Queen","track":2,"duration":355}
                  ]
                }
              }
            }
        """

        private const val GENRE_SONGS_EMPTY_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "songsByGenre": { "song": [] }
              }
            }
        """
    }
}
