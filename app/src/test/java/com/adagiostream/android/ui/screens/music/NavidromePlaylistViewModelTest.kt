package com.adagiostream.android.ui.screens.music

import app.cash.turbine.test
import kotlin.time.Duration.Companion.seconds
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.NavidromeApiFactory
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.LibraryTrackPlayer
import com.adagiostream.android.service.player.MusicPlaybackCoordinator
import com.adagiostream.android.service.player.MusicQueueManager
import com.adagiostream.android.service.navidrome.NavidromePlaylist
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.player.PlaybackSource
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.awaitSettled
import com.adagiostream.android.testutil.mockSlow
import com.adagiostream.android.testutil.testHttpClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * NavidromePlaylistViewModel tests (baw.4.2, baw.4.3).
 *
 * Tests:
 *  - loadPlaylists: state machine + sorting
 *  - loadPlaylistDetail: state machine + track population
 *  - playPlaylistTrack: enqueues playlist as queue
 *  - createPlaylist: refreshes list on success
 *  - renamePlaylist: optimistic update + rollback on error
 *  - deletePlaylist: optimistic removal + rollback on error
 *  - edits: report success, or an error message (never an address or login) on failure
 */
class NavidromePlaylistViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private lateinit var api: NavidromeApi
    private lateinit var viewModel: NavidromePlaylistViewModel

    private val playedSources = mutableListOf<PlaybackSource.Library>()
    private val fakeTrackPlayer = object : LibraryTrackPlayer {
        override fun playLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long) {
            playedSources += source
        }
        override fun stop() {}
    }

    private val starChangesFlow = kotlinx.coroutines.flow.MutableSharedFlow<com.adagiostream.android.service.library.StarChange>(extraBufferCapacity = 16)
    private val fakeLibraryRepository = io.mockk.mockk<com.adagiostream.android.service.library.MusicLibraryRepository>(relaxed = true) {
        io.mockk.every { starChanges } returns starChangesFlow
    }

    private val fakeAccountsFlow = MutableStateFlow<List<Account>>(emptyList())
    private val fakeAccountRepository = object : AccountRepository {
        override val accounts: StateFlow<List<Account>> = fakeAccountsFlow
    }

    // Live settings feed — drives offline mode (baw.17).
    private val settingsFlow = MutableStateFlow(AppSettings())
    private val fakePersistenceService = io.mockk.mockk<PersistenceService> {
        io.mockk.every { settings } returns settingsFlow
        io.mockk.every { loadSettingsSync() } answers { settingsFlow.value }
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

        viewModel = NavidromePlaylistViewModel(
            accountRepository = fakeAccountRepository,
            navidromeApiFactory = NavidromeApiFactory { host, user, pass ->
                NavidromeApi(client = client, host = host, username = user, password = pass)
            },
            musicPlaybackCoordinator = MusicPlaybackCoordinator(
                MusicQueueManager(),
                fakeTrackPlayer,
            ),
            persistenceService = fakePersistenceService,
            libraryRepository = fakeLibraryRepository,
        )
        mainDispatcherRule.track(viewModel, viewModel.editJob)
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun setSubsonicAccount() {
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
    }

    private fun mockOk(body: String): MockResponse =
        MockResponse.Builder().code(200).body(body).build()

    private fun statusOk() = mockOk("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}""")

    // -------------------------------------------------------------------------
    // Initial state
    // -------------------------------------------------------------------------

    @Test
    fun `initial playlistsState is Idle`() = runTest {
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    // -------------------------------------------------------------------------
    // Offline mode (baw.17)
    // -------------------------------------------------------------------------

    @Test
    fun `offline mode suppresses playlist loads and CRUD`() = runTest {
        setSubsonicAccount()
        settingsFlow.value = AppSettings(offlineMode = true)
        // If any call slipped through the gate, this response would be consumed.
        server.enqueue(statusOk())

        val playlist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "pl1", name = "Road Trip", songCount = 1,
        )
        viewModel.loadPlaylists()
        viewModel.loadPlaylistDetail(playlist)
        viewModel.createPlaylist("New")
        viewModel.renamePlaylist(playlist, "Renamed")
        viewModel.deletePlaylist(playlist)
        viewModel.addTrackToPlaylist("pl1", "t1")

        assertEquals("no network request may fire in offline mode", 0, server.requestCount)
        assertEquals("You're offline. Turn off Offline Mode to change playlists.", viewModel.playlistEditError.value)
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistsState.value)
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistDetailState.value)
    }

    // -------------------------------------------------------------------------
    // loadPlaylists state machine
    // -------------------------------------------------------------------------

    @Test
    fun `loadPlaylists transitions Idle then Loading then Loaded`() = runTest {
        setSubsonicAccount()
        // Delayed headers hold Loading open so Turbine reliably sees it (beads_adagio-bku).
        server.enqueue(mockSlow(PLAYLISTS_OK_FIXTURE))

        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())

            viewModel.loadPlaylists()

            assertEquals(NavidromePlaylistViewModel.LoadState.Loading, awaitItem())
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitItem())

            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadPlaylists populates and sorts playlists alphabetically`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))

        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val playlists = viewModel.playlists.value
        assertEquals(2, playlists.size)
        // Alphabetical: "My Mix" before "Workout Jams"
        assertEquals("My Mix", playlists[0].name)
        assertEquals("Workout Jams", playlists[1].name)
    }

    @Test
    fun `loadPlaylists transitions to Empty when no playlists`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_EMPTY_FIXTURE))

        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            assertEquals(NavidromePlaylistViewModel.LoadState.Empty, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadPlaylists transitions to Error on auth failure`() = runTest {
        setSubsonicAccount()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Wrong credentials"}}}"""),
        )

        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            val result = awaitSettled(NavidromePlaylistViewModel.LoadState.Loading)
            assertTrue("Expected Error state", result is NavidromePlaylistViewModel.LoadState.Error)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadPlaylists is no-op when no Subsonic account configured`() = runTest {
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `loadPlaylists is no-op while already Loading`() = runTest {
        setSubsonicAccount()
        // Only ONE response queued — proves the second loadPlaylists() was a no-op.
        // Delayed headers hold Loading open so Turbine reliably sees it (beads_adagio-bku).
        server.enqueue(mockSlow(PLAYLISTS_OK_FIXTURE))

        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            assertEquals(NavidromePlaylistViewModel.LoadState.Loading, awaitItem())

            // Second call while Loading — should be a no-op (guard in loadPlaylists).
            viewModel.loadPlaylists()

            // Let the first request finish so the server is not closed while
            // the coroutine is still on IO (which would cause an uncaught exception
            // that poisons the next test via UncaughtExceptionsBeforeTest).
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitItem())

            cancelAndIgnoreRemainingEvents()
        }

        // Exactly one HTTP request proves the second loadPlaylists() call was a no-op.
        assertEquals(1, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // loadPlaylistDetail state machine
    // -------------------------------------------------------------------------

    @Test
    fun `loadPlaylistDetail transitions to Loaded and populates tracks`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 2,
        )

        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(2, viewModel.playlistTracks.value.size)
    }

    @Test
    fun `loadPlaylistDetail exposes tracks with artist NAME not artistId`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 2,
        )

        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.playlistTracks.value
        assertTrue(
            "Track artist must be display name, not artistId",
            tracks.all { it.artist == "Pink Floyd" },
        )
    }

    // -------------------------------------------------------------------------
    // playPlaylistTrack
    // -------------------------------------------------------------------------

    @Test
    fun `playPlaylistTrack enqueues all playlist tracks and starts from tapped index`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 2,
        )

        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.playlistTracks.value
        assertEquals(2, tracks.size)

        // Tap second track
        viewModel.playPlaylistTrack(tracks[1])

        assertEquals(1, playedSources.size)
        val source = playedSources.first()
        assertEquals(2, source.queue.size)          // whole playlist queued
        assertEquals(1, source.index)               // started from tapped index
        assertEquals(tracks[1].id, source.currentTrack.id)
    }

    @Test
    fun `playPlaylistTrack is no-op when no account configured`() = runTest {
        viewModel.playPlaylistTrack(
            com.adagiostream.android.testutil.TestFixtures.makeTrack(),
        )
        assertTrue(playedSources.isEmpty())
    }

    // -------------------------------------------------------------------------
    // removeTrackAt — index-based removal, duplicate-safe (baw.9.2)
    // -------------------------------------------------------------------------

    @Test
    fun `removeTrackAt with duplicate tracks targets the exact tapped index`() = runTest {
        setSubsonicAccount()
        // Playlist has the SAME song ("s1") at index 0 and index 2.
        server.enqueue(mockOk(PLAYLIST_WITH_DUPLICATE_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 3,
        )
        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val tracks = viewModel.playlistTracks.value
        assertEquals(3, tracks.size)
        assertEquals("s1", tracks[0].id)
        assertEquals("s2", tracks[1].id)
        assertEquals("s1", tracks[2].id) // duplicate of index 0

        // Remove the SECOND occurrence (index 2), not the first.
        server.enqueue(mockOk(PLAYLIST_WITH_DUPLICATE_FIXTURE)) // the server's list, checked before sending
        server.enqueue(statusOk()) // updatePlaylist response
        server.enqueue(mockOk(PLAYLIST_AFTER_REMOVE_DUPLICATE_FIXTURE)) // refresh

        viewModel.removeTrackAt(fakePlaylist, index = 2, songId = "s1")

        // Optimistic removal — the tapped row (index 2) is gone immediately.
        assertEquals(2, viewModel.playlistTracks.value.size)

        // The updatePlaylist request must target index 2, never index 0.
        val playlistsRequest = server.takeRequest() // consumed by loadPlaylistDetail (getPlaylist)
        assertTrue(playlistsRequest.url.encodedPath.contains("getPlaylist"))
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath.contains("getPlaylist")) // the check
        val updateRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(updateRequest.url.encodedPath.contains("updatePlaylist"))
        assertEquals("2", updateRequest.url.queryParameter("songIndexToRemove"))

        // Drain the in-flight removeTrackAt coroutine (updatePlaylist + refresh
        // getPlaylist) before the test ends — otherwise it's still suspended on
        // Dispatchers.IO when Main is reset and its resumption poisons a later
        // test (UncaughtExceptionsBeforeTest), same as the in-flight-guard test.
        viewModel.isRemovingTrack.test(timeout = 10.seconds) {
            var value = awaitItem()
            while (value) value = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `removeTrackAt reloads the playlist from the server on API error`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 2,
        )
        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }

        val originalTracks = viewModel.playlistTracks.value
        assertEquals(2, originalTracks.size)

        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE)) // the server's list, checked before sending
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Not found"}}}"""),
        )
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE)) // reload: the server still holds both songs

        // Reads inline at the moment the error is set: the reload must already have put the rows back.
        var rowsWhenErrorShown: List<String>? = null
        val reader = backgroundScope.launch(Dispatchers.Unconfined) {
            viewModel.playlistEditError.first { it != null }
            rowsWhenErrorShown = viewModel.playlistTracks.value.map { it.id }
        }

        viewModel.removeTrackAt(fakePlaylist, index = 0, songId = "s1")

        // Wait for the revert.
        viewModel.playlistTracks.test(timeout = 10.seconds) {
            val states = mutableListOf<List<Track>>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last().size == originalTracks.size) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        // By id: a Track's updatedAt is the second it was fetched, and the reload can fall in the next one (beads_adagio-42my).
        assertEquals(originalTracks.map { it.id }, viewModel.playlistTracks.value.map { it.id })
        viewModel.editJob.children.forEach { it.join() }
        reader.join()
        assertEquals("the reload is done before the error shows", originalTracks.map { it.id }, rowsWhenErrorShown)
    }

    @Test
    fun `a failed remove whose reload lands after an account switch shows no error under the new account`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B"), lostAnswers = 1) // the remove's answer is lost: an error
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val gets = java.util.concurrent.atomic.AtomicInteger()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                // The 3rd getPlaylist (open, the check before sending, then the reload after the error) stalls.
                if (path.contains("getPlaylist") && !path.contains("getPlaylists") && gets.incrementAndGet() == 3) {
                    held.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return fake.dispatch(request)
            }
        }
        setSubsonicAccount() // alice
        val vm = noRetryViewModel()
        openOnFake(vm)

        try {
            vm.removeTrackAt(vm.selectedPlaylist.value!!, 0, "A")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { held.await(5, TimeUnit.SECONDS) }
            fakeAccountsFlow.value = listOf(
                Account(
                    id = "other",
                    name = "Other",
                    type = AccountType.Subsonic(host = server.url("/").toString().trimEnd('/'), username = "bob", password = "hunter2"),
                ),
            )
        } finally {
            release.countDown()
        }
        vm.editJob.children.forEach { it.join() }

        assertEquals("alice's error never reaches bob's screen", null, vm.playlistEditError.value)
    }

    @Test
    fun `an out-of-range tap sends nothing, says the playlist changed and reloads it`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.add("C") } // only the reload can show C

        vm.removeTrackAt(vm.selectedPlaylist.value!!, index = 99, songId = "A")

        assertNothingRemoved(fake, vm, listOf("A", "B", "C"))
    }

    @Test
    fun `removeTrackAt ignores a second call while a removal is in flight`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_WITH_DUPLICATE_FIXTURE))

        val fakePlaylist = com.adagiostream.android.service.navidrome.NavidromePlaylist(
            id = "p1", name = "My Mix", songCount = 3,
        )
        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(fakePlaylist)
            assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, awaitSettled(NavidromePlaylistViewModel.LoadState.Loading))
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(3, viewModel.playlistTracks.value.size)

        // Only ONE updatePlaylist + refresh pair queued: if the in-flight guard
        // didn't fire, the second removeTrackAt() below would send a SECOND
        // updatePlaylist request that finds no response queued and times out.
        server.enqueue(mockOk(PLAYLIST_WITH_DUPLICATE_FIXTURE)) // the server's list, checked before sending
        server.enqueue(statusOk()) // updatePlaylist for the first (and only) removal
        server.enqueue(mockOk(PLAYLIST_AFTER_REMOVE_DUPLICATE_FIXTURE)) // refresh

        assertTrue(!viewModel.isRemovingTrack.value)
        viewModel.removeTrackAt(fakePlaylist, index = 0, songId = "s1")
        // The flag flips synchronously, before the network call suspends.
        assertTrue(viewModel.isRemovingTrack.value)

        // Second call arrives while the first is still in flight — must be
        // ignored, even though index 0 is still in range of the
        // (optimistically-shrunk) local list.
        viewModel.removeTrackAt(fakePlaylist, index = 0, songId = "s1")

        // Wait for the in-flight removal to finish.
        viewModel.isRemovingTrack.test(timeout = 10.seconds) {
            var value = awaitItem()
            while (value) value = awaitItem()
            cancelAndIgnoreRemainingEvents()
        }

        // getPlaylist (load) + getPlaylist (check) + updatePlaylist + getPlaylist (refresh) = 4 total.
        assertEquals(4, server.requestCount)
        assertEquals(2, viewModel.playlistTracks.value.size)
    }

    // -------------------------------------------------------------------------
    // createPlaylist (baw.4.3)
    // -------------------------------------------------------------------------

    @Test
    fun `createPlaylist loads refreshed playlist list on success`() = runTest {
        setSubsonicAccount()
        // First load playlists with 2 items
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }
        assertEquals(2, viewModel.playlists.value.size)

        // Enqueue both responses before starting the observation so the
        // background refresh completes before the server is closed in @After.
        server.enqueue(statusOk())  // createPlaylist response
        server.enqueue(mockOk(PLAYLISTS_AFTER_CREATE_FIXTURE)) // getPlaylists refresh

        // Observe the list, not the state: the refresh goes Loaded → Loading →
        // Loaded, and if the StateFlow conflates Loading away the state
        // collector sees nothing new and times out (beads_adagio-bku).
        viewModel.playlists.test(timeout = 10.seconds) {
            assertEquals(2, awaitItem().size)
            viewModel.createPlaylist("Brand New Mix")
            assertEquals(3, awaitItem().size)
            cancelAndIgnoreRemainingEvents()
        }
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(
                NavidromePlaylistViewModel.LoadState.Loaded,
                awaitSettled(NavidromePlaylistViewModel.LoadState.Loading),
            )
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(3, viewModel.playlists.value.size)
        assertTrue(viewModel.playlists.value.any { it.name == "Brand New Mix" })
    }

    // -------------------------------------------------------------------------
    // renamePlaylist — optimistic update + rollback on error (baw.4.3)
    // -------------------------------------------------------------------------

    @Test
    fun `renamePlaylist updates list immediately (optimistic)`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        val original = viewModel.playlists.value.first()
        server.enqueue(statusOk()) // updatePlaylist response

        // Snapshot long-lived children (the init accounts collector never
        // completes) so we can drain ONLY the coroutine renamePlaylist spawns.
        val preexisting = viewModel.viewModelScope.coroutineContext.job.children.toSet()

        viewModel.renamePlaylist(original, "Renamed Mix")

        // Optimistic update is immediate
        val renamed = viewModel.playlists.value.firstOrNull { it.id == original.id }
        assertEquals("Renamed Mix", renamed?.name)

        // Drain the fire-and-forget updatePlaylist coroutine before the test
        // ends — otherwise it's still on Dispatchers.IO when Main is reset and
        // its resumption poisons a later test (UncaughtExceptionsBeforeTest).
        (viewModel.viewModelScope.coroutineContext.job.children.toSet() - preexisting)
            .forEach { it.join() }
    }

    @Test
    fun `renamePlaylist reverts on API error`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        val original = viewModel.playlists.value.first()
        val originalName = original.name
        // Server returns auth error
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Forbidden"}}}"""),
        )

        viewModel.renamePlaylist(original, "Should Revert")

        // Wait for the error to propagate and revert
        viewModel.playlists.test(timeout = 10.seconds) {
            // Consume items until name reverts
            val states = mutableListOf<List<com.adagiostream.android.service.navidrome.NavidromePlaylist>>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last().any { it.id == original.id && it.name == originalName }) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        val reverted = viewModel.playlists.value.firstOrNull { it.id == original.id }
        assertEquals(
            "Playlist name should revert to '$originalName' after API error",
            originalName,
            reverted?.name,
        )
    }

    // -------------------------------------------------------------------------
    // deletePlaylist — optimistic removal + rollback (baw.4.3)
    // -------------------------------------------------------------------------

    @Test
    fun `deletePlaylist removes playlist immediately (optimistic)`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(2, viewModel.playlists.value.size)
        val toDelete = viewModel.playlists.value.first()
        server.enqueue(statusOk())

        val preexisting = viewModel.viewModelScope.coroutineContext.job.children.toSet()

        viewModel.deletePlaylist(toDelete)

        // Optimistic removal
        assertEquals(1, viewModel.playlists.value.size)
        assertTrue(viewModel.playlists.value.none { it.id == toDelete.id })

        // Drain the fire-and-forget deletePlaylist coroutine (see the rename
        // optimistic test) so it can't poison a later test after resetMain.
        (viewModel.viewModelScope.coroutineContext.job.children.toSet() - preexisting)
            .forEach { it.join() }
    }

    @Test
    fun `deletePlaylist reverts on API error`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.playlistsState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylists()
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading) // Loaded
            cancelAndIgnoreRemainingEvents()
        }

        val originalSize = viewModel.playlists.value.size
        val toDelete = viewModel.playlists.value.first()

        // Server returns an error
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":70,"message":"Not found"}}}"""),
        )

        viewModel.deletePlaylist(toDelete)

        // Wait for revert
        viewModel.playlists.test(timeout = 10.seconds) {
            val states = mutableListOf<List<com.adagiostream.android.service.navidrome.NavidromePlaylist>>()
            repeat(5) {
                states.add(awaitItem())
                if (states.last().size == originalSize) return@test
            }
            cancelAndIgnoreRemainingEvents()
        }

        assertEquals(
            "Playlist list should revert to original size after API error",
            originalSize,
            viewModel.playlists.value.size,
        )
    }

    // -------------------------------------------------------------------------
    // addTrackToPlaylist / edits — errors reach the user (beads_adagio-n0jg, -5piu, -mod1)
    // -------------------------------------------------------------------------

    private fun failed(code: Int, message: String) = mockOk(
        """{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":$code,"message":${kotlinx.serialization.json.JsonPrimitive(message)}}}}""",
    )

    private fun assertNoAddressOrLogin(message: String?) {
        assertTrue(
            "must not leak the address or login: $message",
            listOf(server.hostName, "alice", "sesame", "music.example.com", "10.0.0.7", "@").none { message.orEmpty().contains(it) },
        )
    }

    private suspend fun loadList() {
        server.enqueue(mockOk(PLAYLISTS_OK_FIXTURE))
        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        server.takeRequest(5, TimeUnit.SECONDS)
    }

    @Test
    fun `addTrackToPlaylist sends the song and reports success`() = runTest {
        setSubsonicAccount()
        server.enqueue(statusOk())

        assertEquals(true, viewModel.addTrackToPlaylist("pl1", "t1").await())

        val url = server.takeRequest(5, TimeUnit.SECONDS)!!.url
        assertTrue(url.encodedPath.contains("updatePlaylist"))
        assertEquals("pl1", url.queryParameter("playlistId"))
        assertEquals("t1", url.queryParameter("songIdToAdd"))
        assertEquals(null, viewModel.playlistEditError.value)
    }

    @Test
    fun `addTrackToPlaylist failure shows a message without the address or login`() = runTest {
        setSubsonicAccount()
        server.enqueue(failed(40, "Forbidden"))

        assertEquals("a failed add must not report success", false, viewModel.addTrackToPlaylist("pl1", "t1").await())

        val message = viewModel.playlistEditError.value
        assertEquals("Authentication failed. Check your username and password in Settings → Accounts.", message)
        assertNoAddressOrLogin(message)
        viewModel.clearPlaylistEditError()
        assertEquals(null, viewModel.playlistEditError.value)
    }

    @Test
    fun `addTrackToPlaylist reloads the open playlist after a successful add, like iOS`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(statusOk())
        server.enqueue(mockOk(PLAYLIST_WITH_DUPLICATE_FIXTURE)) // the playlist now holds 3 songs

        assertEquals(true, viewModel.addTrackToPlaylist("p1", "s1").await())

        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath.contains("updatePlaylist"))
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath.contains("getPlaylist"))
        assertEquals(3, viewModel.playlistTracks.value.size)
    }

    @Test
    fun `addTrackToPlaylist with no enabled account says so instead of reporting success`() = runTest {
        assertEquals(false, viewModel.addTrackToPlaylist("pl1", "t1").await())

        assertEquals("Failed to add track to playlist.", viewModel.playlistEditError.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `createPlaylist with a song creates the playlist with the song in it, like iOS`() = runTest {
        setSubsonicAccount()
        server.enqueue(statusOk())
        server.enqueue(mockOk(PLAYLISTS_AFTER_CREATE_FIXTURE))

        assertEquals(true, viewModel.createPlaylist("Brand New Mix", listOf("t1")).await())

        val url = server.takeRequest(5, TimeUnit.SECONDS)!!.url
        assertTrue(url.encodedPath.contains("createPlaylist"))
        assertEquals("Brand New Mix", url.queryParameter("name"))
        assertEquals(listOf("t1"), url.queryParameterValues("songId"))
        viewModel.playlists.first { it.size == 3 }
    }

    @Test
    fun `createPlaylist failure with a login in the server text shows iOS's message`() = runTest {
        setSubsonicAccount()
        server.enqueue(failed(50, "Not allowed for http://alice:sesame@music.example.com/rest/x?u=alice&p=sesame"))

        assertEquals(false, viewModel.createPlaylist("Mix").await())

        assertEquals("Failed to create playlist.", viewModel.playlistEditError.value)
        assertNoAddressOrLogin(viewModel.playlistEditError.value)
    }

    @Test
    fun `server text with u= and p= params is never shown`() = runTest {
        setSubsonicAccount()
        loadList()
        server.enqueue(failed(0, "bad request u=alice&p=sesame"))

        assertEquals(false, viewModel.deletePlaylist(viewModel.playlists.value.first()).await())

        assertEquals("Failed to delete playlist.", viewModel.playlistEditError.value)
        assertNoAddressOrLogin(viewModel.playlistEditError.value)
    }

    @Test
    fun `server text with a bare host or address is never shown`() = runTest {
        setSubsonicAccount()
        server.enqueue(failed(0, "cannot reach music.example.com"))
        viewModel.addTrackToPlaylist("pl1", "t1").await()
        assertEquals("Failed to add track to playlist.", viewModel.playlistEditError.value)

        server.enqueue(failed(0, "db at 10.0.0.7:5432 is down"))
        viewModel.addTrackToPlaylist("pl1", "t1").await()
        assertEquals("Failed to add track to playlist.", viewModel.playlistEditError.value)
        assertNoAddressOrLogin(viewModel.playlistEditError.value)
    }

    @Test
    fun `plain server text is shown with the code, like iOS`() = runTest {
        setSubsonicAccount()
        loadList()
        server.enqueue(failed(70, "Playlist not found"))

        assertEquals(false, viewModel.deletePlaylist(viewModel.playlists.value.first()).await())

        assertEquals("Subsonic error 70: Playlist not found", viewModel.playlistEditError.value)
        assertEquals("the delete is put back", 2, viewModel.playlists.value.size)
    }

    @Test
    fun `renamePlaylist failure with HTTP 500 reverts and says so`() = runTest {
        setSubsonicAccount()
        loadList()
        val original = viewModel.playlists.value.first()
        server.enqueue(MockResponse.Builder().code(500).build())

        // Two inline readers log what they see change, in the order the changes were made: the revert must
        // come first, or the screen shows the error beside the wrong name.
        val events = mutableListOf<String>()
        val errorReader = backgroundScope.launch(Dispatchers.Unconfined) {
            viewModel.playlistEditError.first { it != null }
            events += "error"
        }

        // Waits for the optimistic name, then for the revert, so it cannot miss a revert that lands early.
        val revertReader = backgroundScope.launch(Dispatchers.Unconfined) {
            fun nameShown(list: List<NavidromePlaylist>) = list.first { it.id == original.id }.name
            viewModel.playlists.first { nameShown(it) == "Should Revert" }
            viewModel.playlists.first { nameShown(it) == original.name }
            events += "revert"
        }

        val rename = viewModel.renamePlaylist(original, "Should Revert")
        assertEquals(false, rename.await())
        errorReader.join()
        revertReader.join()
        assertEquals("Server error (HTTP 500). Try again later.", viewModel.playlistEditError.value)
        assertEquals(listOf("revert", "error"), events)
        assertEquals(original.name, viewModel.playlists.value.first { it.id == original.id }.name)
    }

    /**
     * A tiny server holding one playlist (P1 from the PR #107 review). updatePlaylist applies
     * songIndexToRemove and songIdToAdd; the first [lostAnswers] of them lose the answer after the change
     * was made. With [holdNextReload] set, the next getPlaylist answer is what the server held when it was
     * asked, sent only once the latch opens ([reloadHeld] opens when it has been asked).
     */
    private inner class PlaylistServer(var songs: MutableList<String>, var lostAnswers: Int, var reloadFails: Boolean = false) :
        mockwebserver3.Dispatcher() {
        val removedIndexes = mutableListOf<Int>()
        @Volatile var holdNextReload: java.util.concurrent.CountDownLatch? = null
        val reloadHeld = java.util.concurrent.CountDownLatch(1)
        /** Other playlists by id ("p1" is [songs]). */
        val others = mutableMapOf<String, MutableList<String>>()
        @Volatile var holdNextUpdate: java.util.concurrent.CountDownLatch? = null
        val updateHeld = java.util.concurrent.CountDownLatch(1)
        /** Navidrome's `serverVersion` in every answer; null: no `type`/`serverVersion` (not Navidrome). */
        @Volatile var navidromeVersion: String? = null
        /** Songs in [songs] that getPlaylist leaves out (missing files, libraries the user can't see). */
        val hidden = mutableSetOf<String>()
        /** Navidrome 0.64 and older count [hidden] songs in songIndexToRemove; 0.65 counts only the ones it shows. */
        @Volatile var countsHidden = false
        /** Navidrome 0.55-0.60: any update drops every [hidden] song. */
        @Volatile var dropsHidden = false
        /** getPlaylists answers with an error, or leaves p1 out. */
        @Volatile var listFails = false
        @Volatile var listOmitsP1 = false
        private fun listFor(id: String?) = if (id == "p1") songs else others.getValue(id!!)
        /** "" sends `type` navidrome with no `serverVersion`. */
        private val navidrome get() = navidromeVersion?.let {
            ""","type":"navidrome"""" + if (it.isEmpty()) "" else ""","serverVersion":"$it""""
        } ?: ""
        override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
            val url = request.url
            return when {
                url.encodedPath.contains("updatePlaylist") -> {
                    val list = listFor(url.queryParameter("playlistId"))
                    url.queryParameterValues("songIdToAdd").forEach { list += it!! }
                    url.queryParameterValues("songIndexToRemove").forEach { i ->
                        removedIndexes += i!!.toInt()
                        val shown = list.indices.filter { countsHidden || list[it] !in hidden }
                        list.removeAt(shown[i.toInt()])
                    }
                    if (dropsHidden) list.removeAll { it in hidden }
                    holdNextUpdate?.let { latch ->
                        holdNextUpdate = null
                        updateHeld.countDown()
                        latch.await(10, TimeUnit.SECONDS)
                    }
                    if (lostAnswers-- > 0) {
                        MockResponse.Builder().onResponseStart(mockwebserver3.SocketEffect.ShutdownConnection).build()
                    } else statusOk()
                }
                // getPlaylists' songCount is the stored count: it still counts the hidden songs.
                url.encodedPath.contains("getPlaylists") -> when {
                    listFails -> MockResponse.Builder().code(500).build()
                    listOmitsP1 -> mockOk("""{"subsonic-response":{"status":"ok","version":"1.16.1"$navidrome,"playlists":{}}}""")
                    else -> mockOk(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1"$navidrome,"playlists":{"playlist":[""" +
                            """{"id":"p1","name":"My Mix","songCount":${synchronized(this) { songs.size }}}]}}}""",
                    )
                }
                url.encodedPath.contains("getPlaylist") -> {
                    val id = url.queryParameter("id")
                    val snapshot = synchronized(this) { listFor(id).filterNot { it in hidden } }
                    holdNextReload?.let { latch ->
                        holdNextReload = null
                        reloadHeld.countDown()
                        latch.await(10, TimeUnit.SECONDS)
                    }
                    if (reloadFails) MockResponse.Builder().code(500).build() else mockOk(playlistJson(snapshot, id!!, navidrome))
                }
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    private fun playlistJson(songs: List<String>, id: String = "p1", navidrome: String = "") = """{"subsonic-response":{"status":"ok","version":"1.16.1"$navidrome,"playlist":{"id":"$id","name":"My Mix","songCount":${songs.size},"entry":[""" +
        songs.joinToString(",") { """{"id":"$it","albumId":"al1","artistId":"ar1","title":"$it","artist":"X","duration":100}""" } + "]}}}"

    /** A ViewModel whose client never retries, so a lost answer stays lost (OkHttp would resend it otherwise). */
    private fun noRetryViewModel(): NavidromePlaylistViewModel {
        val client = okhttp3.OkHttpClient.Builder().retryOnConnectionFailure(false).readTimeout(5, TimeUnit.SECONDS).build()
        return NavidromePlaylistViewModel(
            accountRepository = fakeAccountRepository,
            navidromeApiFactory = NavidromeApiFactory { host, user, pass -> NavidromeApi(client = client, host = host, username = user, password = pass) },
            musicPlaybackCoordinator = MusicPlaybackCoordinator(MusicQueueManager(), fakeTrackPlayer),
            persistenceService = fakePersistenceService,
            libraryRepository = fakeLibraryRepository,
        ).also { mainDispatcherRule.track(it, it.editJob) }
    }

    @Test
    fun `a remove whose answer is lost after the server applied it never lets the next remove hit the wrong song`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 1)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 4))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B") // B: the server removes it, the answer is lost
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }
        assertEquals("the screen shows what the server holds", listOf("A", "C", "D"), vm.playlistTracks.value.map { it.id })

        val c = vm.playlistTracks.value.indexOfFirst { it.id == "C" }
        vm.removeTrackAt(vm.selectedPlaylist.value!!, c, "C")
        vm.playlistTracks.first { it.size == 2 }
        vm.isRemovingTrack.first { !it }

        assertEquals("the second remove must target C", listOf("A", "D"), fake.songs)
        assertEquals(listOf("A", "D"), vm.playlistTracks.value.map { it.id })
    }

    @Test
    fun `a late reload from an earlier add never brings back a removed song`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 4))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val release = java.util.concurrent.CountDownLatch(1)
        fake.holdNextReload = release

        try {
            val add = vm.addTrackToPlaylist("p1", "X") // its reload answer, [A,B,C,D,X], stalls
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fake.reloadHeld.await(5, TimeUnit.SECONDS) }
            vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B") // B
            vm.playlistTracks.first { l -> l.map { it.id } == listOf("A", "C", "D", "X") }
            vm.isRemovingTrack.first { !it }

            release.countDown() // the add's stale reload lands now
            assertEquals(true, add.await())
            assertEquals("a stale reload must not replace a newer one", listOf("A", "C", "D", "X"), vm.playlistTracks.value.map { it.id })
        } finally {
            release.countDown()
        }

        val c = vm.playlistTracks.value.indexOfFirst { it.id == "C" }
        vm.removeTrackAt(vm.selectedPlaylist.value!!, c, "C")
        vm.playlistTracks.first { it.size == 3 }
        vm.isRemovingTrack.first { !it }
        assertEquals("the second remove must target C", listOf("A", "D", "X"), fake.songs)
    }

    @Test
    fun `a reload for a playlist that is no longer open never fills the open one`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 0)
        fake.others["p2"] = mutableListOf("E", "F", "G")
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 4))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val release = java.util.concurrent.CountDownLatch(1)
        fake.holdNextUpdate = release

        try {
            vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B") // B of p1; the answer stalls
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fake.updateHeld.await(5, TimeUnit.SECONDS) }
            vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p2", name = "Other", songCount = 3))
            vm.playlistTracks.first { l -> l.map { it.id } == listOf("E", "F", "G") }
            release.countDown() // p1's remove answers, and its reload would follow
            vm.isRemovingTrack.first { !it }
        } finally {
            release.countDown()
        }

        assertEquals("p2", vm.selectedPlaylist.value?.id)
        assertEquals(listOf("E", "F", "G"), vm.playlistTracks.value.map { it.id })
    }

    private suspend fun openOnFake(vm: NavidromePlaylistViewModel) {
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 4))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
    }

    @Test
    fun `a playlist edited elsewhere between load and remove still loses only the tapped song`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.removeAt(1) } // another client removes B; this screen still shows it

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 2, "C") // C is row 2 here, 1 on the server
        vm.playlistTracks.first { l -> l.map { it.id } == listOf("A", "D") }
        vm.isRemovingTrack.first { !it }

        assertEquals("C, not D, must go", listOf("A", "D"), fake.songs)
        assertEquals(null, vm.playlistEditError.value)
    }

    @Test
    fun `a tapped song already gone from the server is not removed, and the playlist is reloaded`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.remove("C") }

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 2, "C")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }

        assertEquals("The playlist changed. It has been reloaded.", vm.playlistEditError.value)
        assertEquals("nothing may be removed", emptyList<Int>(), fake.removedIndexes)
        assertEquals(listOf("A", "B", "D"), vm.playlistTracks.value.map { it.id })
    }

    @Test
    fun `a tapped song that moved and is in the playlist twice is not removed`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "A"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.add(0, "Z") } // [Z, A, B, A]: row 2 (A) is now B on the server

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 2, "A")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }

        assertEquals("The playlist changed. It has been reloaded.", vm.playlistEditError.value)
        assertEquals(listOf("Z", "A", "B", "A"), fake.songs)
        assertEquals(listOf("Z", "A", "B", "A"), vm.playlistTracks.value.map { it.id })
    }

    @Test
    fun `a song once on screen and twice on the server is not removed`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.add("B") } // [A, B, C, B]: which B was meant is unknown

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B")

        assertNothingRemoved(fake, vm, listOf("A", "B", "C", "B"))
    }

    @Test
    fun `the check compares the server with the rows the screen drew, not a newer list`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "X", "A"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        // The screen drew [X, A, A] and the tap was its row 2; the ViewModel's list (and the
        // server) are already [A, X, A]. A is in it twice and the rows moved: nothing may go.
        vm.removeTrackAt(vm.selectedPlaylist.value!!, 2, "A", drawn = listOf("X", "A", "A"))

        assertNothingRemoved(fake, vm, listOf("A", "X", "A"))
    }

    @Test
    fun `a tap whose row the screen did not draw sends nothing and reloads`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "C", drawn = listOf("A", "B", "C"))

        assertNothingRemoved(fake, vm, listOf("A", "B", "C"))
    }

    @Test
    fun `Navidrome 0_64 with a hidden song in the playlist removes nothing and says why`() = runTest {
        // Server [A, M, C, D] with M missing: the screen shows [A, C, D]; sending row 1 (C) would delete M.
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "0.64.2 (6a2f3c1)"
        fake.hidden += "M"
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "C")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }

        assertEquals(
            "This playlist has songs the server can't play, so songs can't be removed here. Remove them on the server first.",
            vm.playlistEditError.value,
        )
        assertEquals("nothing may be removed", emptyList<Int>(), fake.removedIndexes)
        assertEquals(listOf("A", "M", "C", "D"), fake.songs)
        assertEquals(listOf("A", "C", "D"), vm.playlistTracks.value.map { it.id })
    }

    @Test
    fun `Navidrome 0_64 with nothing hidden still removes the tapped song`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C"), lostAnswers = 0)
        fake.navidromeVersion = "0.64.2 (6a2f3c1)"
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B")
        vm.playlistTracks.first { l -> l.map { it.id } == listOf("A", "C") }
        vm.isRemovingTrack.first { !it }

        assertEquals(listOf("A", "C"), fake.songs)
        assertEquals(null, vm.playlistEditError.value)
    }

    @Test
    fun `Navidrome 0_65 counts only the songs it shows, so a hidden song does not block a remove`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "0.65.0 (1b9e0d4)"
        fake.hidden += "M"
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "C")
        vm.playlistTracks.first { l -> l.map { it.id } == listOf("A", "D") }
        vm.isRemovingTrack.first { !it }

        assertEquals(listOf("A", "M", "D"), fake.songs)
        assertEquals(null, vm.playlistEditError.value)
    }

    @Test
    fun `only Navidrome before 0_65 or an unreadable version gets the hidden-song check`() {
        assertTrue(navidromeHidesSongsFromIndex("0.64.2 (6a2f3c1)"))
        assertTrue(navidromeHidesSongsFromIndex("0.9.0"))
        assertTrue(navidromeHidesSongsFromIndex("dev"))
        assertEquals(false, navidromeHidesSongsFromIndex("0.65.0 (1b9e0d4)"))
        assertEquals(false, navidromeHidesSongsFromIndex("0.66.1-SNAPSHOT"))
        assertEquals(false, navidromeHidesSongsFromIndex("1.0.0"))
        assertEquals(false, navidromeHidesSongsFromIndex("0.65.1"))
        // A 0.65.0 snapshot may predate the fix (navidrome PR #6468), and "" is Navidrome sending no version.
        assertTrue(navidromeHidesSongsFromIndex("0.65.0-SNAPSHOT (abc1234)"))
        assertTrue(navidromeHidesSongsFromIndex(""))
    }

    /** Opens p1 on [fake] (one hidden song M) and taps C; returns the ViewModel once the remove settled. */
    private suspend fun removeCWithHiddenM(fake: PlaylistServer): NavidromePlaylistViewModel {
        fake.hidden += "M"
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "C")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }
        return vm
    }

    private fun assertBlockedByHiddenSong(fake: PlaylistServer, vm: NavidromePlaylistViewModel) {
        assertEquals(PLAYLIST_HIDDEN_SONGS_MESSAGE, vm.playlistEditError.value)
        assertEquals("nothing may be removed", emptyList<Int>(), fake.removedIndexes)
        assertEquals(listOf("A", "M", "C", "D"), fake.songs)
    }

    @Test
    fun `Navidrome that sends no serverVersion counts as old, so a hidden song blocks the remove`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = ""
        fake.countsHidden = true
        assertBlockedByHiddenSong(fake, removeCWithHiddenM(fake))
    }

    @Test
    fun `Navidrome dev builds get the hidden-song check`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "dev"
        fake.countsHidden = true
        assertBlockedByHiddenSong(fake, removeCWithHiddenM(fake))
    }

    @Test
    fun `Navidrome 0_58, which drops every hidden song on an update, removes nothing`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "0.58.0 (1a2b3c4)"
        fake.dropsHidden = true
        assertBlockedByHiddenSong(fake, removeCWithHiddenM(fake))
    }

    @Test
    fun `a playlist missing from getPlaylists says the playlist changed, and removes nothing`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "0.64.2 (6a2f3c1)"
        fake.listOmitsP1 = true
        val vm = removeCWithHiddenM(fake)

        assertEquals("The playlist changed. It has been reloaded.", vm.playlistEditError.value)
        assertEquals(emptyList<Int>(), fake.removedIndexes)
    }

    @Test
    fun `a failed getPlaylists check removes nothing and says why`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "M", "C", "D"), lostAnswers = 0)
        fake.navidromeVersion = "0.64.2 (6a2f3c1)"
        fake.listFails = true
        val vm = removeCWithHiddenM(fake)

        assertEquals("Server error (HTTP 500). Try again later.", vm.playlistEditError.value)
        assertEquals(emptyList<Int>(), fake.removedIndexes)
        assertEquals(listOf("A", "C", "D"), vm.playlistTracks.value.map { it.id })
    }

    private suspend fun assertNothingRemoved(fake: PlaylistServer, vm: NavidromePlaylistViewModel, server: List<String>) {
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }
        assertEquals("The playlist changed. It has been reloaded.", vm.playlistEditError.value)
        assertEquals("nothing may be removed", emptyList<Int>(), fake.removedIndexes)
        assertEquals(server, fake.songs)
        assertEquals(server, vm.playlistTracks.value.map { it.id })
    }

    @Test
    fun `a tapped copy already gone never removes the other copy further down`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "A"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.removeAt(0) } // the server lost the first A: [B, C, A]

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 0, "A")

        assertNothingRemoved(fake, vm, listOf("B", "C", "A"))
    }

    @Test
    fun `a tapped copy already gone never removes the copy that moved into its place`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "A", "B"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        synchronized(fake) { fake.songs.removeAt(0) } // [A, B]: the A at row 0 is the screen's second A

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 0, "A")

        assertNothingRemoved(fake, vm, listOf("A", "B"))
    }

    @Test
    fun `a failed check before sending sends nothing`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 0)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        openOnFake(vm)
        fake.reloadFails = true

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }

        assertEquals("Server error (HTTP 500). Try again later.", vm.playlistEditError.value)
        assertEquals(emptyList<Int>(), fake.removedIndexes)
        assertEquals(listOf("A", "B", "C", "D"), fake.songs)
    }

    @Test
    fun `a failed remove whose reload also fails leaves no stale list to remove from by index`() = runTest {
        val fake = PlaylistServer(mutableListOf("A", "B", "C", "D"), lostAnswers = 1)
        server.dispatcher = fake
        setSubsonicAccount()
        val vm = noRetryViewModel()
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 4))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        fake.reloadFails = true

        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B")
        vm.playlistEditError.first { it != null }
        vm.isRemovingTrack.first { !it }

        assertEquals(emptyList<String>(), vm.playlistTracks.value.map { it.id })
        assertTrue(vm.playlistDetailState.value is NavidromePlaylistViewModel.LoadState.Error)
        vm.removeTrackAt(vm.selectedPlaylist.value!!, 1, "B") // nothing left to remove by index
        assertEquals("nothing reached the server", emptyList<Int>(), fake.removedIndexes)
    }

    @Test
    fun `removeTrackAt failure with an empty server text shows iOS's message`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE)) // the server's list, checked before sending
        server.enqueue(failed(0, ""))
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE)) // reload

        viewModel.removeTrackAt(viewModel.selectedPlaylist.value!!, 0, "s1")
        val message = viewModel.playlistEditError.first { it != null }

        assertEquals("Failed to remove track.", message)
        viewModel.isRemovingTrack.first { !it }
        assertEquals(2, viewModel.playlistTracks.value.size)
    }

    @Test
    fun `a plain IOException shows the fallback, never its text`() = runTest {
        val throwing = io.mockk.mockk<NavidromeApi> {
            io.mockk.coEvery { updatePlaylist(any(), any(), any(), any()) } throws
                java.io.IOException("failed to connect to http://alice:sesame@music.example.com/rest?u=alice&p=sesame")
        }
        val vm = NavidromePlaylistViewModel(
            accountRepository = fakeAccountRepository,
            navidromeApiFactory = NavidromeApiFactory { _, _, _ -> throwing },
            musicPlaybackCoordinator = MusicPlaybackCoordinator(MusicQueueManager(), fakeTrackPlayer),
            persistenceService = fakePersistenceService,
            libraryRepository = fakeLibraryRepository,
        ).also { mainDispatcherRule.track(it, it.editJob) }
        setSubsonicAccount()

        assertEquals(false, vm.addTrackToPlaylist("pl1", "t1").await())

        assertEquals("Failed to add track to playlist.", vm.playlistEditError.value)
    }

    // -------------------------------------------------------------------------
    // Server playlists: review notes of PR #107 (beads_adagio-qvab)
    // -------------------------------------------------------------------------

    @Test
    fun `server text naming a user, the account's login or an encoded address is never shown`() = runTest {
        setSubsonicAccount()
        for (text in listOf("User bob is not authorized", "Playlist belongs to Alice", "cannot reach http%3A%2F%2Fnas%3A4533")) {
            server.enqueue(failed(50, text))
            viewModel.addTrackToPlaylist("pl1", "t1").await()
            assertEquals(text, "Failed to add track to playlist.", viewModel.playlistEditError.value)
            viewModel.clearPlaylistEditError()
        }
    }

    @Test
    fun `a load error never shows the account's login either`() = runTest {
        setSubsonicAccount()
        server.enqueue(failed(50, "Playlists of alice are locked"))

        viewModel.loadPlaylists()
        val state = viewModel.playlistsState.first { it is NavidromePlaylistViewModel.LoadState.Error }

        assertNoAddressOrLogin((state as NavidromePlaylistViewModel.LoadState.Error).message)
    }

    @Test
    fun `an error that lands after an account switch is not shown under the new account`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                release.await(5, TimeUnit.SECONDS)
                return failed(50, "Playlist of alice is locked")
            }
        }
        setSubsonicAccount() // alice
        val add = viewModel.addTrackToPlaylist("pl1", "t1")
        fakeAccountsFlow.value = listOf(
            Account(
                id = "other",
                name = "Other",
                type = AccountType.Subsonic(host = server.url("/").toString().trimEnd('/'), username = "bob", password = "hunter2"),
            ),
        )
        release.countDown()

        assertEquals(false, add.await())
        assertEquals("alice's error (and alice's name) never reaches bob's screen", null, viewModel.playlistEditError.value)
    }

    @Test
    fun `a failed refresh keeps the list on screen and says why`() = runTest {
        setSubsonicAccount()
        loadList()
        server.enqueue(MockResponse.Builder().code(500).build())

        viewModel.loadPlaylists()
        val message = viewModel.playlistEditError.first { it != null }

        assertEquals("Server error (HTTP 500). Try again later.", message)
        assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, viewModel.playlistsState.value)
        assertEquals(2, viewModel.playlists.value.size)
    }

    @Test
    fun `switching accounts drops the old account's playlists, even when the new one fails to load`() = runTest {
        setSubsonicAccount() // alice
        loadList()
        openPlaylist()
        fakeAccountsFlow.value = listOf(
            Account(
                id = "other",
                name = "Other",
                type = AccountType.Subsonic(host = server.url("/").toString().trimEnd('/'), username = "bob", password = "hunter2"),
            ),
        )
        server.enqueue(MockResponse.Builder().code(500).build())

        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it is NavidromePlaylistViewModel.LoadState.Error }

        assertEquals("alice's playlists must not show under bob", emptyList<String>(), viewModel.playlists.value.map { it.id })
        assertEquals(null, viewModel.selectedPlaylist.value)
        assertEquals(emptyList<String>(), viewModel.playlistTracks.value.map { it.id })
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistDetailState.value)
    }

    private fun account(user: String, enabled: Boolean = true) = Account(
        id = "acct-$user",
        name = user,
        isEnabled = enabled,
        type = AccountType.Subsonic(host = server.url("/").toString().trimEnd('/'), username = user, password = "pw-$user"),
    )

    @Test
    fun `the same account emitted again changes nothing`() = runTest {
        setSubsonicAccount()
        loadList()
        openPlaylist()
        val apiBefore = viewModel.api.value

        fakeAccountsFlow.value = fakeAccountsFlow.value.toList() // an unrelated account change re-emits the list

        assertTrue(apiBefore === viewModel.api.value)
        assertEquals(2, viewModel.playlists.value.size)
        assertEquals("p1", viewModel.selectedPlaylist.value?.id)
        assertEquals(false, viewModel.leaveDetail.value)
    }

    @Test
    fun `turning the account off clears everything`() = runTest {
        setSubsonicAccount()
        loadList()
        openPlaylist()
        server.enqueue(failed(70, "Playlist not found"))
        viewModel.addTrackToPlaylist("p9", "t1").await()

        fakeAccountsFlow.value = listOf(account("alice", enabled = false))

        assertEquals(null, viewModel.api.value)
        assertEquals(emptyList<String>(), viewModel.playlists.value.map { it.id })
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistsState.value)
        assertEquals(null, viewModel.selectedPlaylist.value)
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistDetailState.value)
        assertEquals(null, viewModel.playlistEditError.value)
        assertEquals(true, viewModel.leaveDetail.value)
    }

    /** One server for two accounts: getPlaylists answers per user; [hold] stalls the first held call. */
    private fun twoAccountServer(hold: java.util.concurrent.CountDownLatch, held: (mockwebserver3.RecordedRequest) -> Boolean, heldAnswer: () -> MockResponse) =
        object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                if (held(request)) {
                    hold.await(5, TimeUnit.SECONDS)
                    return heldAnswer()
                }
                val url = request.url
                return when {
                    url.encodedPath.contains("getPlaylists") && url.queryParameter("u") == "bob" -> mockOk(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","playlists":{"playlist":[""" +
                            """{"id":"p1","name":"Bob Mix","songCount":1},{"id":"p9","name":"Bob Two","songCount":1}]}}}""",
                    )
                    url.encodedPath.contains("getPlaylists") -> mockOk(PLAYLISTS_OK_FIXTURE)
                    url.encodedPath.contains("getPlaylist") -> mockOk(PLAYLIST_DETAIL_FIXTURE)
                    else -> statusOk()
                }
            }
        }

    @Test
    fun `a list load in flight for the old account is dropped`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = twoAccountServer(release, { it.url.queryParameter("u") == "alice" }) { mockOk(PLAYLISTS_OK_FIXTURE) }
        fakeAccountsFlow.value = listOf(account("alice"))
        val load = viewModel.loadPlaylists()!!

        fakeAccountsFlow.value = listOf(account("bob"))
        release.countDown()
        load.join()

        assertEquals(emptyList<String>(), viewModel.playlists.value.map { it.id })
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistsState.value)
    }

    @Test
    fun `edits from the old account that finish after a switch never touch the new one`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = twoAccountServer(
            release,
            { it.url.queryParameter("u") == "alice" && (it.url.encodedPath.contains("deletePlaylist") || it.url.queryParameter("name") != null) },
        ) { failed(70, "Playlist not found") }
        fakeAccountsFlow.value = listOf(account("alice"))
        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val (aliceP1, aliceP2) = viewModel.playlists.value
        val delete = viewModel.deletePlaylist(aliceP2)
        val rename = viewModel.renamePlaylist(aliceP1, "Renamed")

        fakeAccountsFlow.value = listOf(account("bob"))
        viewModel.loadPlaylists()
        viewModel.playlists.first { l -> l.map { it.id } == listOf("p1", "p9") }
        release.countDown()
        assertEquals(false, delete.await())
        assertEquals(false, rename.await())

        assertEquals(listOf("Bob Mix", "Bob Two"), viewModel.playlists.value.map { it.name })
        assertEquals(null, viewModel.playlistEditError.value)
    }

    @Test
    fun `edits from the old account that succeed after a switch leave the new list alone`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = twoAccountServer(
            release,
            { it.url.queryParameter("u") == "alice" && (it.url.encodedPath.contains("deletePlaylist") || it.url.queryParameter("name") != null) },
        ) { statusOk() }
        fakeAccountsFlow.value = listOf(account("alice"))
        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val (aliceP1, aliceP2) = viewModel.playlists.value
        val delete = viewModel.deletePlaylist(aliceP1)
        val rename = viewModel.renamePlaylist(aliceP2.copy(id = "p1"), "Renamed") // both users have a p1

        fakeAccountsFlow.value = listOf(account("bob"))
        viewModel.loadPlaylists()
        viewModel.playlists.first { l -> l.map { it.id } == listOf("p1", "p9") }
        release.countDown()
        assertEquals(true, delete.await())
        assertEquals(true, rename.await())

        assertEquals(listOf("Bob Mix", "Bob Two"), viewModel.playlists.value.map { it.name })
        assertEquals(null, viewModel.deletedPlaylistId.value)
        assertEquals(false, viewModel.isDeletingPlaylist.value)
    }

    @Test
    fun `a star from the old account that fails after a switch reverts and reports nothing`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = twoAccountServer(release, { it.url.encodedPath.contains("star") }) { failed(70, "Song not found") }
        fakeAccountsFlow.value = listOf(account("alice"))
        viewModel.api.first { it != null }
        viewModel.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 2))
        viewModel.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val preexisting = viewModel.viewModelScope.coroutineContext.job.children.toSet()
        viewModel.toggleStar(viewModel.playlistTracks.value.first())
        val star = viewModel.viewModelScope.coroutineContext.job.children.toSet() - preexisting

        fakeAccountsFlow.value = listOf(account("bob"))
        release.countDown()
        assertEquals(1, star.size)
        star.forEach { it.join() }

        assertEquals(null, viewModel.starError.value)
        assertEquals(emptyList<String>(), viewModel.playlistTracks.value.map { it.id })
    }

    @Test
    fun `a create from the old account that finishes after a switch never leaves the new list Loading`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = twoAccountServer(release, { it.url.encodedPath.contains("createPlaylist") }) { statusOk() }
        fakeAccountsFlow.value = listOf(account("alice"))
        viewModel.api.first { it != null }
        val create = viewModel.createPlaylist("Road Trip")

        fakeAccountsFlow.value = listOf(account("bob"))
        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        release.countDown()
        assertEquals(true, create.await())

        assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, viewModel.playlistsState.value)
        assertEquals(listOf("Bob Mix", "Bob Two"), viewModel.playlists.value.map { it.name })
    }

    private fun savedStateViewModel(handle: androidx.lifecycle.SavedStateHandle) = NavidromePlaylistViewModel(
        accountRepository = fakeAccountRepository,
        navidromeApiFactory = NavidromeApiFactory { host, user, pass -> NavidromeApi(client = testHttpClient(), host = host, username = user, password = pass) },
        musicPlaybackCoordinator = MusicPlaybackCoordinator(MusicQueueManager(), fakeTrackPlayer),
        persistenceService = fakePersistenceService,
        libraryRepository = fakeLibraryRepository,
        savedStateHandle = handle,
    ).also { mainDispatcherRule.track(it, it.editJob) }

    @Test
    fun `restored for another account, the detail screen leaves and loads nothing`() = runTest {
        setSubsonicAccount() // test-subsonic
        val vm = savedStateViewModel(androidx.lifecycle.SavedStateHandle(mapOf(PLAYLIST_ACCOUNT_KEY to "acct-other")))
        vm.api.first { it != null }

        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "", songCount = 0))

        assertEquals(true, vm.leaveDetail.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `only a hash of the account is saved for a restore, never its server or user name`() = runTest {
        val handle = androidx.lifecycle.SavedStateHandle()
        setSubsonicAccount()
        val vm = savedStateViewModel(handle)
        vm.api.first { it != null }

        assertEquals(false, vm.leaveDetail.value)
        assertEquals(setOf(PLAYLIST_ACCOUNT_KEY), handle.keys())
        val saved = handle.get<String>(PLAYLIST_ACCOUNT_KEY)!!
        assertTrue("a SHA-256 hex: $saved", Regex("[0-9a-f]{64}").matches(saved))
        assertEquals(playlistAccountKey(fakeAccountsFlow.value.single()), saved)
        val restored = savedStateViewModel(handle)
        restored.api.first { it != null }
        assertEquals("the same account restores normally", false, restored.leaveDetail.value)
    }

    @Test
    fun `restored after the same account was edited to another server or user, the screen leaves`() = runTest {
        setSubsonicAccount() // test-subsonic, alice, on the test server
        val sameId = fakeAccountsFlow.value.single()
        for (before in listOf(
            sameId.copy(type = AccountType.Subsonic(host = "https://old.example.test", username = "alice", password = "sesame")),
            sameId.copy(type = AccountType.Subsonic(host = server.url("/").toString().trimEnd('/'), username = "carol", password = "sesame")),
        )) {
            val vm = savedStateViewModel(androidx.lifecycle.SavedStateHandle(mapOf(PLAYLIST_ACCOUNT_KEY to playlistAccountKey(before))))
            vm.api.first { it != null }
            vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "", songCount = 0))

            assertEquals("edited host or user name", true, vm.leaveDetail.value)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `restored with no account, a different account turned on makes the screen leave`() = runTest {
        val handle = androidx.lifecycle.SavedStateHandle(mapOf(PLAYLIST_ACCOUNT_KEY to playlistAccountKey(account("alice"))))
        val vm = savedStateViewModel(handle)

        fakeAccountsFlow.value = listOf(account("bob"))
        vm.api.first { it != null }

        assertEquals(true, vm.leaveDetail.value)
        assertEquals(playlistAccountKey(account("bob")), handle.get<String>(PLAYLIST_ACCOUNT_KEY))
    }

    @Test
    fun `restored with no account, the same account turned back on loads normally`() = runTest {
        val handle = androidx.lifecycle.SavedStateHandle(mapOf(PLAYLIST_ACCOUNT_KEY to playlistAccountKey(account("alice"))))
        val vm = savedStateViewModel(handle)
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))

        fakeAccountsFlow.value = listOf(account("alice"))
        vm.api.first { it != null }
        vm.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "", songCount = 0))
        vm.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }

        assertEquals(false, vm.leaveDetail.value)
    }

    @Test
    fun `the saved key follows every account change`() = runTest {
        val handle = androidx.lifecycle.SavedStateHandle()
        fakeAccountsFlow.value = listOf(account("alice"))
        val vm = savedStateViewModel(handle)
        vm.api.first { it != null }

        fakeAccountsFlow.value = listOf(account("bob"))
        vm.api.first { it != null }

        assertEquals(playlistAccountKey(account("bob")), handle.get<String>(PLAYLIST_ACCOUNT_KEY))
    }

    @Test
    fun `after a switch the detail screen leaves and never loads the old id on the new account`() = runTest {
        setSubsonicAccount()
        openPlaylist()

        fakeAccountsFlow.value = listOf(account("bob"))
        val before = server.requestCount
        viewModel.loadPlaylistDetail(com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "", songCount = 0))

        assertEquals(true, viewModel.leaveDetail.value)
        assertEquals("no request with the old id", before, server.requestCount)
        assertEquals(NavidromePlaylistViewModel.LoadState.Idle, viewModel.playlistDetailState.value)
    }

    @Test
    fun `a star error never shows server text holding the login`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(failed(50, "Stars of alice are locked"))

        viewModel.toggleStar(viewModel.playlistTracks.value.first())
        val message = viewModel.starError.first { it != null }

        assertNoAddressOrLogin(message)
    }

    @Test
    fun `two failed edits show both errors, one after the other`() = runTest {
        setSubsonicAccount()
        server.enqueue(failed(70, "Playlist not found"))
        server.enqueue(failed(40, "Forbidden"))

        viewModel.addTrackToPlaylist("pl1", "t1").await()
        viewModel.addTrackToPlaylist("pl2", "t1").await()

        assertEquals("Subsonic error 70: Playlist not found", viewModel.playlistEditError.value)
        viewModel.clearPlaylistEditError()
        assertEquals("Authentication failed. Check your username and password in Settings → Accounts.", viewModel.playlistEditError.value)
        viewModel.clearPlaylistEditError()
        assertEquals(null, viewModel.playlistEditError.value)
    }

    @Test
    fun `a failed delete puts back only its own playlist, not one deleted since`() = runTest {
        val yAsked = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = when {
                request.url.encodedPath.contains("getPlaylists") -> mockOk(PLAYLISTS_OK_FIXTURE)
                request.url.queryParameter("id") == "p2" -> statusOk().also { yAsked.countDown() }
                else -> failed(70, "Playlist not found").also { yAsked.await(5, TimeUnit.SECONDS) }
            }
        }
        setSubsonicAccount()
        viewModel.loadPlaylists()
        viewModel.playlistsState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        val (x, y) = viewModel.playlists.value

        val deleteX = viewModel.deletePlaylist(x)
        val deleteY = viewModel.deletePlaylist(y)

        assertEquals(false, deleteX.await())
        assertEquals(true, deleteY.await())
        assertEquals(listOf("p1"), viewModel.playlists.value.map { it.id })
        assertEquals(NavidromePlaylistViewModel.LoadState.Loaded, viewModel.playlistsState.value)
    }

    /**
     * p1 on a server that holds rename answers until [release] opens; the rename fails when [renameFails].
     * updatePlaylist with songIdToAdd adds the song.
     */
    private fun renameServer(release: java.util.concurrent.CountDownLatch, renameFails: Boolean) = object : mockwebserver3.Dispatcher() {
        val songs = mutableListOf("A", "B")
        override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
            val url = request.url
            return when {
                url.queryParameter("name") != null -> {
                    release.await(5, TimeUnit.SECONDS)
                    if (renameFails) failed(70, "Playlist not found") else statusOk()
                }
                url.encodedPath.contains("updatePlaylist") -> {
                    synchronized(this) { url.queryParameterValues("songIdToAdd").forEach { songs += it!! } }
                    statusOk()
                }
                url.encodedPath.contains("getPlaylist") -> mockOk(playlistJson(synchronized(this) { songs.toList() }))
                else -> MockResponse.Builder().code(404).build()
            }
        }
    }

    @Test
    fun `a failed rename puts back only the name, keeping a newer reload`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = renameServer(release, renameFails = true)
        setSubsonicAccount()
        openOnFake(viewModel)

        viewModel.renamePlaylist(viewModel.selectedPlaylist.value!!, "Renamed")
        viewModel.addTrackToPlaylist("p1", "C").await() // its reload counts 3 songs
        release.countDown()
        viewModel.playlistEditError.first { it != null }

        assertEquals("My Mix", viewModel.selectedPlaylist.value?.name)
        assertEquals("the reload's count stays", 3, viewModel.selectedPlaylist.value?.songCount)
    }

    @Test
    fun `a rename that lands after a reload keeps the new name`() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = renameServer(release, renameFails = false)
        setSubsonicAccount()
        openOnFake(viewModel)

        viewModel.renamePlaylist(viewModel.selectedPlaylist.value!!, "Renamed")
        viewModel.addTrackToPlaylist("p1", "C").await() // its reload still has the old name
        release.countDown()

        viewModel.selectedPlaylist.first { it?.name == "Renamed" }
        assertEquals(3, viewModel.selectedPlaylist.value?.songCount)
    }

    @Test
    fun `deleting shows busy, then records the deleted playlist so the screen can leave`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(mockSlow("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))

        val delete = viewModel.deletePlaylist(viewModel.selectedPlaylist.value!!)
        assertTrue(viewModel.isDeletingPlaylist.value)
        assertEquals(null, viewModel.deletedPlaylistId.value)

        assertEquals(true, delete.await())
        assertEquals(false, viewModel.isDeletingPlaylist.value)
        assertEquals("p1", viewModel.deletedPlaylistId.value)
    }

    @Test
    fun `a failed delete leaves the screen where it is`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(failed(70, "Playlist not found"))

        assertEquals(false, viewModel.deletePlaylist(viewModel.selectedPlaylist.value!!).await())

        assertEquals(false, viewModel.isDeletingPlaylist.value)
        assertEquals(null, viewModel.deletedPlaylistId.value)
    }

    @Test
    fun `a delete still finishes when the screen's ViewModel goes away`() = runTest {
        setSubsonicAccount()
        loadList()
        server.enqueue(mockSlow("""{"subsonic-response":{"status":"ok","version":"1.16.1"}}"""))

        val delete = viewModel.deletePlaylist(viewModel.playlists.value.first())
        viewModel.viewModelScope.coroutineContext.job.cancel() // Back: the nav entry is cleared

        assertEquals(true, delete.await())
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS)!!.url.encodedPath.contains("deletePlaylist"))
    }

    @Test
    fun `reloading a shown list refreshes it without going back to Loading`() = runTest {
        setSubsonicAccount()
        loadList()
        val states = mutableListOf<NavidromePlaylistViewModel.LoadState>()
        val watcher = kotlinx.coroutines.CoroutineScope(mainDispatcherRule.dispatcher).launch {
            viewModel.playlistsState.collect { states += it }
        }
        server.enqueue(mockOk("""{"subsonic-response":{"status":"ok","version":"1.16.1","playlists":{"playlist":[{"id":"p2","name":"Workout Jams","songCount":25}]}}}"""))

        viewModel.loadPlaylists() // the list screen shows again after a delete on the detail screen
        viewModel.playlists.first { it.size == 1 }
        watcher.cancel()

        assertEquals(listOf(NavidromePlaylistViewModel.LoadState.Loaded), states.distinct())
    }

    // -------------------------------------------------------------------------
    // Track star toggle (beads_adagio-4ik; iOS PlaylistBrowseView TrackRowView)
    // -------------------------------------------------------------------------

    @Test
    fun `toggleStar flips the playlist track optimistically and calls star`() = runTest {
        setSubsonicAccount()
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))
        viewModel.playlistDetailState.test(timeout = 10.seconds) {
            assertEquals(NavidromePlaylistViewModel.LoadState.Idle, awaitItem())
            viewModel.loadPlaylistDetail(
                com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 2),
            )
            awaitSettled(NavidromePlaylistViewModel.LoadState.Loading)
            cancelAndIgnoreRemainingEvents()
        }
        server.takeRequest(5, TimeUnit.SECONDS) // getPlaylist
        server.enqueue(statusOk())

        viewModel.toggleStar(viewModel.playlistTracks.value.first())

        assertEquals(true, viewModel.playlistTracks.value.first().starred)
        assertEquals(false, viewModel.playlistTracks.value.last().starred)
        val request = server.takeRequest()
        assertEquals("/rest/star.view", request.url.encodedPath)
        assertEquals("s1", request.url.queryParameter("id"))
        io.mockk.coVerify(timeout = 5000) {
            fakeLibraryRepository.setStarred(any(), com.adagiostream.android.service.navidrome.StarTarget.SONG, "s1", true)
        }
    }

    @Test
    fun `a star recorded on another screen updates the playlist track`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        assertEquals(false, viewModel.playlistTracks.value.last().starred)

        val id = viewModel.playlistTracks.value.last().id
        val scope = "${server.url("/").toString().trimEnd('/')}|alice"
        starChangesFlow.emit(com.adagiostream.android.service.library.StarChange("other|bob", com.adagiostream.android.service.navidrome.StarTarget.SONG, id, true))
        starChangesFlow.emit(com.adagiostream.android.service.library.StarChange(scope, com.adagiostream.android.service.navidrome.StarTarget.ALBUM, id, true))
        assertEquals(false, viewModel.playlistTracks.value.last().starred) // other account, wrong kind
        starChangesFlow.emit(com.adagiostream.android.service.library.StarChange(scope, com.adagiostream.android.service.navidrome.StarTarget.SONG, id, true))

        assertEquals(true, viewModel.playlistTracks.value.last().starred)
    }

    private suspend fun openPlaylist() {
        server.enqueue(mockOk(PLAYLIST_DETAIL_FIXTURE))
        viewModel.loadPlaylistDetail(
            com.adagiostream.android.service.navidrome.NavidromePlaylist(id = "p1", name = "My Mix", songCount = 2),
        )
        viewModel.playlistDetailState.first { it == NavidromePlaylistViewModel.LoadState.Loaded }
        server.takeRequest(5, TimeUnit.SECONDS) // getPlaylist
    }

    @Test
    fun `toggleStar reverts the playlist track and surfaces the API error on failure`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        server.enqueue(
            mockOk("""{"subsonic-response":{"status":"failed","version":"1.16.1","error":{"code":40,"message":"Forbidden"}}}"""),
        )

        viewModel.toggleStar(viewModel.playlistTracks.value.first())
        assertEquals(true, viewModel.playlistTracks.value.first().starred) // optimistic
        viewModel.starError.first { it != null }

        assertEquals("Authentication failed. Check your username and password in Settings → Accounts.", viewModel.starError.value)
        assertEquals(false, viewModel.playlistTracks.value.first().starred) // reverted
        viewModel.clearStarError()
        assertEquals(null, viewModel.starError.value)
    }

    @Test
    fun `toggleStar offline tells the user and fires no request`() = runTest {
        setSubsonicAccount()
        openPlaylist()
        settingsFlow.value = AppSettings(offlineMode = true)
        val before = server.requestCount

        viewModel.toggleStar(viewModel.playlistTracks.value.first())

        assertEquals("You're offline. Turn off Offline Mode to change stars.", viewModel.starError.value)
        assertEquals(false, viewModel.playlistTracks.value.first().starred)
        assertEquals(before, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // Fixtures
    // -------------------------------------------------------------------------

    companion object {
        private const val PLAYLISTS_OK_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlists": {
                  "playlist": [
                    {"id":"p1","name":"My Mix","songCount":10,"coverArt":"pl-p1"},
                    {"id":"p2","name":"Workout Jams","songCount":25}
                  ]
                }
              }
            }
        """

        private const val PLAYLISTS_EMPTY_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlists": {}
              }
            }
        """

        private const val PLAYLISTS_AFTER_CREATE_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlists": {
                  "playlist": [
                    {"id":"p1","name":"My Mix","songCount":10},
                    {"id":"p2","name":"Workout Jams","songCount":25},
                    {"id":"p3","name":"Brand New Mix","songCount":0}
                  ]
                }
              }
            }
        """

        // Duplicate-track fixtures (baw.9.2) — same song ("s1") at index 0 and 2.
        private const val PLAYLIST_WITH_DUPLICATE_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlist": {
                  "id": "p1",
                  "name": "My Mix",
                  "songCount": 3,
                  "entry": [
                    {"id":"s1","albumId":"al1","artistId":"ar1","title":"Comfortably Numb","artist":"Pink Floyd","track":1,"duration":382},
                    {"id":"s2","albumId":"al1","artistId":"ar1","title":"Wish You Were Here","artist":"Pink Floyd","track":2,"duration":315},
                    {"id":"s1","albumId":"al1","artistId":"ar1","title":"Comfortably Numb","artist":"Pink Floyd","track":1,"duration":382}
                  ]
                }
              }
            }
        """

        private const val PLAYLIST_AFTER_REMOVE_DUPLICATE_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlist": {
                  "id": "p1",
                  "name": "My Mix",
                  "songCount": 2,
                  "entry": [
                    {"id":"s1","albumId":"al1","artistId":"ar1","title":"Comfortably Numb","artist":"Pink Floyd","track":1,"duration":382},
                    {"id":"s2","albumId":"al1","artistId":"ar1","title":"Wish You Were Here","artist":"Pink Floyd","track":2,"duration":315}
                  ]
                }
              }
            }
        """

        private const val PLAYLIST_DETAIL_FIXTURE = """
            {
              "subsonic-response": {
                "status": "ok",
                "version": "1.16.1",
                "playlist": {
                  "id": "p1",
                  "name": "My Mix",
                  "songCount": 2,
                  "entry": [
                    {"id":"s1","albumId":"al1","artistId":"ar1","title":"Comfortably Numb","artist":"Pink Floyd","track":1,"duration":382},
                    {"id":"s2","albumId":"al1","artistId":"ar1","title":"Wish You Were Here","artist":"Pink Floyd","track":2,"duration":315}
                  ]
                }
              }
            }
        """
    }
}
