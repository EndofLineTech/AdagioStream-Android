package com.adagiostream.android.service.player

import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.download.DownloadLocator
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Wiring tests for the library playback engine (baw.3.2 / baw.3.3 / baw.3.5 / baw.3.8 / baw.5.1).
 *
 * The coordinator is the unit-testable seam between [MusicQueueManager] and the
 * native player: a [FakeLibraryTrackPlayer] records what would be played, and a
 * real (network-free) [NavidromeApi] exercises actual stream/cover-art URL
 * building. This is how the queue-advance, auto-advance, repeat-one, manual
 * next/previous and shuffle/repeat routing get verified without a device.
 *
 * Scrobble tests (baw.5.1) use a MockK [NavidromeApi] with an [UnconfinedTestDispatcher]
 * injected into [MusicPlaybackCoordinator.scope] so fire-and-forget coroutines run
 * eagerly and can be verified synchronously.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MusicPlaybackCoordinatorTest {

    /** Records the source of each playLibraryTrack call + whether stop() was hit. */
    private class FakeLibraryTrackPlayer : LibraryTrackPlayer {
        val played = mutableListOf<Triple<String, PlaybackSource.Library, Long>>()
        var stopCount = 0
        var lastLibrarySourceUpdate: PlaybackSource.Library? = null

        override fun playLibraryTrack(streamUrl: String, source: PlaybackSource.Library, startPositionMs: Long) {
            played += Triple(streamUrl, source, startPositionMs)
        }

        override fun stop() {
            stopCount++
        }

        override fun updateLibrarySource(source: PlaybackSource.Library) {
            lastLibrarySourceUpdate = source
        }

        val lastSource: PlaybackSource.Library? get() = played.lastOrNull()?.second
        val lastTrackId: String? get() = lastSource?.currentTrack?.id
        val lastStreamUrl: String? get() = played.lastOrNull()?.first
        val lastStartPositionMs: Long? get() = played.lastOrNull()?.third
    }

    private lateinit var queue: MusicQueueManager
    private lateinit var fakePlayer: FakeLibraryTrackPlayer
    private lateinit var coordinator: MusicPlaybackCoordinator
    private lateinit var api: NavidromeApi

    /**
     * Unconfined dispatcher so coroutines launched in [MusicPlaybackCoordinator.scope]
     * run eagerly (synchronously) during tests — no need for [advanceUntilIdle].
     */
    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    @Before
    fun setUp() {
        queue = MusicQueueManager()
        fakePlayer = FakeLibraryTrackPlayer()
        coordinator = MusicPlaybackCoordinator(queue, fakePlayer)
        // Inject a test-controlled scope so fire-and-forget coroutines run eagerly.
        coordinator.scope = testScope
        api = NavidromeApi(
            client = OkHttpClient(),
            host = "https://music.example.com",
            username = "alice",
            password = "sesame",
        )
    }

    /**
     * Builds a [NavidromeApi] mock that:
     *  - returns a valid stream URL from [streamUrl] so [playCurrent] doesn't short-circuit
     *  - returns null from [getCoverArtUrl] (artwork not needed for scrobble tests)
     *  - accepts [scrobble] calls without error
     */
    private fun makeMockApi(): NavidromeApi {
        val mock = mockk<NavidromeApi>()
        every { mock.streamUrl(any(), any(), any()) } returns
            "https://music.example.com/rest/stream.view?id=x".toHttpUrl()
        every { mock.getCoverArtUrl(any(), any()) } returns null
        coEvery { mock.scrobble(any(), any()) } just Runs
        return mock
    }

    private fun tracks(count: Int): List<Track> = TestFixtures.makeTracks(count)

    // ---- playAlbum (baw.3.2 / baw.3.8) -----------------------------------

    @Test
    fun `playAlbum loads the whole album and starts from the tapped index`() {
        val list = tracks(5)
        coordinator.playAlbum(list, startIndex = 2, api = api)

        assertEquals(list, queue.queue)
        assertEquals(2, queue.currentIndex)
        assertEquals("track-2", fakePlayer.lastTrackId)
        // The source carries the full queue so the session player can build next/prev.
        assertEquals(5, fakePlayer.lastSource!!.queue.size)
        assertEquals(2, fakePlayer.lastSource!!.index)
    }

    @Test
    fun `playAlbum builds an authenticated stream url for the started track`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)

        val url = fakePlayer.lastStreamUrl!!.toHttpUrl()
        assertEquals("/rest/stream.view", url.encodedPath)
        assertEquals("track-0", url.queryParameter("id"))
        assertEquals("alice", url.queryParameter("u"))
        assertTrue("stream url must carry an auth token", url.queryParameter("t") != null)
    }

    @Test
    fun `playAlbum with no startPositionMs plays from the beginning`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)

        assertEquals(0L, fakePlayer.lastStartPositionMs)
    }

    @Test
    fun `playAlbum forwards startPositionMs to the player for resume-at-position`() {
        // baw.10: onPlaybackResumption rebuilds a paused library track via
        // playAlbum with a saved position — verify it reaches the player so
        // VLCPlayerWrapper can apply it as a start-time media option.
        coordinator.playAlbum(tracks(3), startIndex = 1, api = api, startPositionMs = 45_000L)

        assertEquals("track-1", fakePlayer.lastTrackId)
        assertEquals(45_000L, fakePlayer.lastStartPositionMs)
    }

    @Test
    fun `onTrackEnded auto-advance never carries over a stale startPositionMs`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api, startPositionMs = 45_000L)

        coordinator.onTrackEnded()

        // The NEXT track (auto-advance) must start at 0, not repeat the resumed offset.
        assertEquals(0L, fakePlayer.lastStartPositionMs)
    }

    @Test
    fun `playAlbum resolves an authenticated cover-art url for the now-playing track`() {
        coordinator.playAlbum(tracks(1), startIndex = 0, api = api)

        val artwork = coordinator.nowPlayingArtworkUrl.value
        assertTrue("artwork should resolve from track.coverArt", artwork != null)
        val url = artwork!!.toHttpUrl()
        assertEquals("/rest/getCoverArt.view", url.encodedPath)
        assertEquals("cover-1", url.queryParameter("id"))
    }

    @Test
    fun `now-playing artwork is null when the track has no cover art`() {
        val noArt = listOf(TestFixtures.makeTrack(id = "n1", coverArt = null))
        coordinator.playAlbum(noArt, startIndex = 0, api = api)

        assertNull(coordinator.nowPlayingArtworkUrl.value)
    }

    // ---- auto-advance (baw.3.3) ------------------------------------------

    @Test
    fun `onTrackEnded advances to the next queued track`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)

        coordinator.onTrackEnded()

        assertEquals(1, queue.currentIndex)
        assertEquals("track-1", fakePlayer.lastTrackId)
    }

    @Test
    fun `onTrackEnded at the end with repeat off stops playback`() {
        coordinator.playAlbum(tracks(2), startIndex = 1, api = api) // start on last
        val playsBefore = fakePlayer.played.size

        coordinator.onTrackEnded()

        assertEquals(0, fakePlayer.played.size - playsBefore) // no new track played
        assertEquals(1, fakePlayer.stopCount)
        assertNull(coordinator.nowPlayingArtworkUrl.value)
    }

    @Test
    fun `onTrackEnded with repeat all wraps to the first track`() {
        coordinator.playAlbum(tracks(2), startIndex = 1, api = api)
        coordinator.setRepeatMode(RepeatMode.All)

        coordinator.onTrackEnded()

        assertEquals(0, queue.currentIndex)
        assertEquals("track-0", fakePlayer.lastTrackId)
        assertEquals(0, fakePlayer.stopCount)
    }

    @Test
    fun `onTrackEnded with repeat one restarts the same track`() {
        coordinator.playAlbum(tracks(3), startIndex = 1, api = api)
        coordinator.setRepeatMode(RepeatMode.One)
        val playsBefore = fakePlayer.played.size

        coordinator.onTrackEnded()

        // Same index replayed, queue not advanced.
        assertEquals(1, queue.currentIndex)
        assertEquals("track-1", fakePlayer.lastTrackId)
        assertEquals(1, fakePlayer.played.size - playsBefore)
        assertEquals(0, fakePlayer.stopCount)
    }

    // ---- manual navigation (baw.3.4) -------------------------------------

    @Test
    fun `next plays the following track`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)

        coordinator.next()

        assertEquals(1, queue.currentIndex)
        assertEquals("track-1", fakePlayer.lastTrackId)
    }

    @Test
    fun `previous restarts the current track at the start of the queue`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)
        val playsBefore = fakePlayer.played.size

        coordinator.previous()

        // At index 0 with repeat off, previous restarts the current track.
        assertEquals(0, queue.currentIndex)
        assertEquals("track-0", fakePlayer.lastTrackId)
        assertEquals(1, fakePlayer.played.size - playsBefore)
    }

    @Test
    fun `previous steps back to the prior track mid-queue`() {
        coordinator.playAlbum(tracks(3), startIndex = 2, api = api)

        coordinator.previous()

        assertEquals(1, queue.currentIndex)
        assertEquals("track-1", fakePlayer.lastTrackId)
    }

    @Test
    fun `playIndex jumps straight to the given queue position`() {
        coordinator.playAlbum(tracks(5), startIndex = 0, api = api)

        coordinator.playIndex(3)

        assertEquals(3, queue.currentIndex)
        assertEquals("track-3", fakePlayer.lastTrackId)
    }

    @Test
    fun `playIndex under shuffle keeps the shuffle order and history (ir7_11)`() {
        // iOS PlaybackQueue.jump parity: tapping a track already in the queue moves
        // the shuffle cursor; it must not reshuffle (which would wipe history).
        queue.random = kotlin.random.Random(3)
        coordinator.setShuffle(true)
        coordinator.playAlbum(tracks(6), startIndex = 0, api = api)
        coordinator.next()
        val order = queue.playOrder()

        coordinator.playIndex(order[4])

        assertEquals(order, queue.playOrder())
        assertEquals(order[4], queue.currentIndex)
        assertEquals("track-${order[4]}", fakePlayer.lastTrackId)
        coordinator.previous()
        assertEquals("previous follows the preserved order", order[3], queue.currentIndex)
    }

    @Test
    fun `playIndex out of range is a no-op`() {
        coordinator.playAlbum(tracks(3), startIndex = 0, api = api)
        val playsBefore = fakePlayer.played.size

        coordinator.playIndex(99)

        assertEquals(0, fakePlayer.played.size - playsBefore)
        assertEquals(0, queue.currentIndex)
    }

    @Test
    fun `next and previous are no-ops on an empty queue`() {
        coordinator.next()
        coordinator.previous()

        assertTrue(fakePlayer.played.isEmpty())
    }

    // ---- shuffle / repeat passthrough (baw.3.5) --------------------------

    @Test
    fun `setShuffle toggles the queue shuffle flag`() {
        coordinator.playAlbum(tracks(5), startIndex = 0, api = api)

        coordinator.setShuffle(true)
        assertTrue(queue.shuffleEnabled)

        coordinator.setShuffle(false)
        assertTrue(!queue.shuffleEnabled)
    }

    @Test
    fun `setRepeatMode updates the queue repeat mode`() {
        coordinator.setRepeatMode(RepeatMode.All)
        assertEquals(RepeatMode.All, queue.repeatMode)
    }

    /**
     * baw.13 MINOR-3: shuffle/repeat are exposed as StateFlows so observers
     * (the custom-button layout combine) see every toggle, not just the ones
     * that happen to coincide with a channel/track/source change on the
     * tapping controller. Post-merge these same flows also feed the Up Next
     * drag-handle gate via NowPlayingViewModel (baw.16).
     */
    @Test
    fun `shuffleEnabledFlow emits on every setShuffle call`() {
        assertEquals(false, coordinator.shuffleEnabledFlow.value)

        coordinator.setShuffle(true)
        assertEquals(true, coordinator.shuffleEnabledFlow.value)

        coordinator.setShuffle(false)
        assertEquals(false, coordinator.shuffleEnabledFlow.value)
    }

    @Test
    fun `repeatModeFlow emits on every setRepeatMode call`() {
        assertEquals(RepeatMode.Off, coordinator.repeatModeFlow.value)

        coordinator.setRepeatMode(RepeatMode.All)
        assertEquals(RepeatMode.All, coordinator.repeatModeFlow.value)

        coordinator.setRepeatMode(RepeatMode.One)
        assertEquals(RepeatMode.One, coordinator.repeatModeFlow.value)
    }

    @Test
    fun `shuffleEnabled and repeatMode plain properties delegate to the flows`() {
        coordinator.setShuffle(true)
        coordinator.setRepeatMode(RepeatMode.All)

        assertEquals(coordinator.shuffleEnabledFlow.value, coordinator.shuffleEnabled)
        assertEquals(coordinator.repeatModeFlow.value, coordinator.repeatMode)
    }

    // ---- moveQueueItem — Up Next reorder (baw.9.3) ------------------------

    @Test
    fun `moveQueueItem reorders the queue and refreshes the player's snapshot without restarting playback`() {
        coordinator.playAlbum(tracks(5), startIndex = 0, api = api)
        val playsBefore = fakePlayer.played.size

        coordinator.moveQueueItem(from = 4, to = 0)

        // Playback was not restarted.
        assertEquals(0, fakePlayer.played.size - playsBefore)
        // Queue itself reordered.
        assertEquals("track-4", queue.queue[0].id)
        // Player's snapshot was refreshed to match.
        assertTrue(fakePlayer.lastLibrarySourceUpdate != null)
        assertEquals(queue.queue, fakePlayer.lastLibrarySourceUpdate!!.queue)
        assertEquals(queue.currentIndex, fakePlayer.lastLibrarySourceUpdate!!.index)
    }

    // ---- persist shuffle + repeat (baw.9.4) --------------------------------

    /** Simulates a persisted-settings store — no real file I/O. */
    private fun fakePersistence(initial: AppSettings): PersistenceService {
        var stored = initial
        val ps = mockk<PersistenceService>()
        every { ps.loadSettingsSync() } answers { stored }
        every { ps.settings } returns kotlinx.coroutines.flow.MutableStateFlow(initial)
        coEvery { ps.loadSettings() } coAnswers { stored }
        coEvery { ps.updateSettings(any()) } coAnswers {
            stored = firstArg<(AppSettings) -> AppSettings>().invoke(stored)
            stored
        }
        return ps
    }

    @Test
    fun `restores shuffle and repeat from persisted settings on construction`() {
        val persisted = AppSettings(shuffleEnabled = true, repeatMode = RepeatMode.All)
        val ps = fakePersistence(persisted)

        val restoredCoordinator = MusicPlaybackCoordinator(
            MusicQueueManager(),
            fakePlayer,
            persistenceService = ps,
        )

        assertEquals(true, restoredCoordinator.shuffleEnabled)
        assertEquals(RepeatMode.All, restoredCoordinator.repeatMode)
        // The flows must be SEEDED with the restored values too (merge baw.13 +
        // baw.9.4) — the customButtonJob combine and NowPlayingViewModel read
        // these before any setter runs.
        assertEquals(true, restoredCoordinator.shuffleEnabledFlow.value)
        assertEquals(RepeatMode.All, restoredCoordinator.repeatModeFlow.value)
    }

    @Test
    fun `setShuffle and setRepeatMode survive a simulated restart`() {
        // First "session": persistence starts empty (defaults), user turns shuffle
        // on and sets repeat-one; those writes land in the fake store.
        val ps = fakePersistence(AppSettings())
        val firstSessionQueue = MusicQueueManager()
        val firstSession = MusicPlaybackCoordinator(firstSessionQueue, fakePlayer, persistenceService = ps)
        firstSession.scope = testScope

        firstSession.setShuffle(true)
        firstSession.setRepeatMode(RepeatMode.One)

        // "Restart": a brand-new coordinator (and queue) reads from the SAME
        // persisted store and must come back with the saved values.
        val restarted = MusicPlaybackCoordinator(MusicQueueManager(), fakePlayer, persistenceService = ps)

        assertEquals(true, restarted.shuffleEnabled)
        assertEquals(RepeatMode.One, restarted.repeatMode)
    }

    @Test
    fun `setShuffle is a no-op persistence-wise without a PersistenceService`() {
        // Default (no persistenceService) coordinator — must not throw.
        coordinator.setShuffle(true)
        coordinator.setRepeatMode(RepeatMode.All)
        assertTrue(queue.shuffleEnabled)
        assertEquals(RepeatMode.All, queue.repeatMode)
    }

    // ---- scrobble (baw.5.1) ----------------------------------------------

    @Test
    fun `scrobble fires now-playing on track start`() {
        val mockApi = makeMockApi()
        coordinator.playAlbum(tracks(1), startIndex = 0, api = mockApi)

        // submission=false = now-playing notification fired when playAlbum starts.
        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = false) }
    }

    @Test
    fun `scrobble fires submission exactly once at threshold`() {
        val mockApi = makeMockApi()
        coordinator.playAlbum(tracks(1), startIndex = 0, api = mockApi)

        // TestFixtures.makeTracks(1) → track-0 with duration=180 s.
        // 50% threshold = 90 s.
        coordinator.reportPlaybackProgress(89L)  // just under → no submission
        coordinator.reportPlaybackProgress(90L)  // exactly at 50% → fires!
        coordinator.reportPlaybackProgress(150L) // past threshold → guard prevents second fire

        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = true) }
    }

    // ---- local-first playback (baw.6.3) ----------------------------------

    @Test
    fun `playCurrent loads the local file uri when the track is downloaded`() {
        // Locator reports track-0 as downloaded to disk.
        val locator = DownloadLocator { id ->
            if (id == "track-0") "/data/music/downloads/track-0.mp3" else null
        }
        val localCoordinator = MusicPlaybackCoordinator(queue, fakePlayer, locator)
        localCoordinator.scope = testScope

        localCoordinator.playAlbum(tracks(2), startIndex = 0, api = api)

        val url = fakePlayer.lastStreamUrl!!
        assertTrue("expected a file:// uri but was $url", url.startsWith("file:"))
        assertTrue(url.endsWith("track-0.mp3"))
    }

    @Test
    fun `playCurrent streams when the track is not downloaded`() {
        val locator = DownloadLocator { null }
        val localCoordinator = MusicPlaybackCoordinator(queue, fakePlayer, locator)
        localCoordinator.scope = testScope

        localCoordinator.playAlbum(tracks(1), startIndex = 0, api = api)

        val url = fakePlayer.lastStreamUrl!!
        assertTrue(url.contains("/rest/stream.view"))
    }

    @Test
    fun `scrobble does not fire when no library session is active`() {
        val mockApi = makeMockApi()
        // No playAlbum call → api field is null → reportPlaybackProgress is a no-op.
        coordinator.reportPlaybackProgress(300L)

        coVerify(exactly = 0) { mockApi.scrobble(any(), any()) }
    }

    // ---- offline mode gating (baw.12 / baw.17) -----------------------------

    /** [makeMockApi] variant with a resolvable cover-art URL for artwork-gating tests. */
    private fun makeMockApiWithArt(): NavidromeApi = makeMockApi().also { mock ->
        every { mock.getCoverArtUrl(any(), any()) } returns
            "https://music.example.com/rest/getCoverArt.view?id=c1".toHttpUrl()
    }

    @Test
    fun `offline mode does not gate scrobbles or the artwork url`() {
        // baw.20: matches iOS — offline mode is browse-only, so a streamed track
        // still gets its cover art, now-playing and submission scrobble.
        val ps = fakePersistence(AppSettings(offlineMode = true))
        val offline = MusicPlaybackCoordinator(queue, fakePlayer, persistenceService = ps)
        offline.scope = testScope
        val mockApi = makeMockApiWithArt()

        offline.playAlbum(tracks(1), startIndex = 0, api = mockApi)

        assertEquals("track-0", fakePlayer.lastTrackId)
        assertEquals(
            "https://music.example.com/rest/getCoverArt.view?id=c1",
            offline.nowPlayingArtworkUrl.value,
        )
        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = false) }
        offline.reportPlaybackProgress(90L) // 50% of the 180s fixture track
        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = true) }
    }

    @Test
    fun `scrobbles and artwork fire normally when offline mode is off`() {
        val ps = fakePersistence(AppSettings(offlineMode = false))
        val online = MusicPlaybackCoordinator(queue, fakePlayer, persistenceService = ps)
        online.scope = testScope
        val mockApi = makeMockApiWithArt()

        online.playAlbum(tracks(1), startIndex = 0, api = mockApi)

        assertEquals(
            "https://music.example.com/rest/getCoverArt.view?id=c1",
            online.nowPlayingArtworkUrl.value,
        )
        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = false) }

        online.reportPlaybackProgress(90L)
        coVerify(exactly = 1) { mockApi.scrobble("track-0", submission = true) }
    }

    @Test
    fun `playAlbum with null api plays downloaded tracks from local files`() {
        // baw.17: a fully-downloaded offline session needs no configured account.
        val locator = DownloadLocator { id ->
            if (id == "track-0") "/data/music/downloads/track-0.mp3" else null
        }
        val local = MusicPlaybackCoordinator(queue, fakePlayer, locator)
        local.scope = testScope

        local.playAlbum(tracks(1), startIndex = 0, api = null)

        val url = fakePlayer.lastStreamUrl!!
        assertTrue("expected a file:// uri but was $url", url.startsWith("file:"))
        assertNull(local.nowPlayingArtworkUrl.value)
    }

    // ---- baw.19: offline mode does NOT gate the stream-URL fallback -------
    //
    // Ported from iOS's AudioPlayerService.resolvePlaybackURL(trackID:api:),
    // which never reads AppSettings.offlineMode — it only checks DownloadManager
    // for a local file and otherwise always builds the network stream URL.
    // offlineMode on iOS is a browse-only restriction (MusicLibraryView), not a
    // playback kill-switch, so an account-backed session must keep streaming an
    // undownloaded track even while offline mode is on (mid-queue or toggled on
    // mid-stream — the coordinator can't tell the difference, and iOS doesn't
    // either).

    @Test
    fun `offline mode does not stop an undownloaded track from streaming when an account is configured`() {
        val ps = fakePersistence(AppSettings(offlineMode = true))
        val locator = DownloadLocator { null } // nothing downloaded
        val offline = MusicPlaybackCoordinator(queue, fakePlayer, locator, persistenceService = ps)
        offline.scope = testScope
        val mockApi = makeMockApi()

        offline.playAlbum(tracks(1), startIndex = 0, api = mockApi)

        // Matches iOS: no gating on the stream URL itself.
        val url = fakePlayer.lastStreamUrl!!
        assertTrue("expected a network stream url but was $url", url.contains("/rest/stream.view"))
        assertEquals(0, fakePlayer.stopCount)
    }

    @Test
    fun `unresolvable track clears now-playing state and stops instead of lingering`() {
        // baw.19 step 3: no local file AND no api (e.g. a fully-downloaded/no-account
        // session hitting a track it never downloaded) must fall through to the
        // same cleanup as queue exhaustion — not a silent no-op that leaves stale
        // artwork/album metadata on the media notification.
        val locator = DownloadLocator { null }
        val local = MusicPlaybackCoordinator(queue, fakePlayer, locator)
        local.scope = testScope

        local.playAlbum(tracks(1), startIndex = 0, api = null, albumTitle = "Some Album")

        assertNull(local.nowPlayingArtworkUrl.value)
        assertNull(local.nowPlayingAlbumTitle.value)
        assertEquals(1, fakePlayer.stopCount)
        assertTrue("no track should have started playing", fakePlayer.played.isEmpty())
    }
}
