package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AudiobookFilePlayer
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Audiobook playback engine tests (beads_adagio-59p.1.5). Deterministic: a
 * fake [AudiobookFilePlayer] renders nothing, the API is a MockK stub, the
 * clock is a mutable variable, and the ~20s sync throttle is driven by calling
 * [AudiobookPlaybackCoordinator.onTick] directly — no wall-clock sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AudiobookPlaybackCoordinatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Records play/seek/rate/stop calls and serves a settable file position. */
    private class FakeAudiobookFilePlayer : AudiobookFilePlayer {
        data class Play(val url: String, val source: PlaybackSource.Audiobook, val startPositionMs: Long, val rate: Float)

        val played = mutableListOf<Play>()
        val seeks = mutableListOf<Long>()
        val rates = mutableListOf<Float>()
        var stopCount = 0
        var pauseCount = 0
        var positionMs = 0L
        var lastSourceUpdate: PlaybackSource.Audiobook? = null
        val calls = mutableListOf<String>() // play/pause order


        override fun playAudiobookFile(streamUrl: String, source: PlaybackSource.Audiobook, startPositionMs: Long, rate: Float) {
            played += Play(streamUrl, source, startPositionMs, rate)
            calls += "play"
            positionMs = startPositionMs
        }

        override fun updateAudiobookSource(source: PlaybackSource.Audiobook) {
            lastSourceUpdate = source
        }

        override fun seekToPositionMs(positionMs: Long) {
            seeks += positionMs
            this.positionMs = positionMs
        }

        override fun currentPositionMs(): Long = positionMs

        override fun setRate(rate: Float) {
            rates += rate
        }

        override fun stop() {
            stopCount++
        }

        val pausedItemIds = mutableListOf<String>()

        override fun pauseAudiobook(libraryItemId: String) {
            pauseCount++
            pausedItemIds += libraryItemId
            calls += "pause"
        }

        val lastPlay: Play? get() = played.lastOrNull()
    }

    // Three files: [0, 100), [100, 250), [250, 400); chapters [0,90), [90,260), [260,400).
    private fun track(index: Int, startOffset: Double, duration: Double) = AbsAudioTrack(
        index = index, startOffset = startOffset, duration = duration,
        title = "file$index", contentUrl = "/hls/file$index.m4b",
    )

    private val audioTracks = listOf(track(0, 0.0, 100.0), track(1, 100.0, 150.0), track(2, 250.0, 150.0))
    private val chapters = listOf(
        AbsChapter(0, "Chapter 0", 0.0, 90.0),
        AbsChapter(1, "Chapter 1", 90.0, 260.0),
        AbsChapter(2, "Chapter 2", 260.0, 400.0),
    )

    private fun session(id: String = "sess1", currentTime: Double? = 0.0) = AbsPlaybackSession(
        id = id,
        playMethod = 0,
        currentTime = currentTime,
        duration = 400.0,
        chapters = chapters,
        audioTracks = audioTracks,
        displayTitle = "My Book",
        mediaMetadata = AbsMetadata(title = "My Book", authorName = "Author"),
    )

    private val account = Account(
        id = "acct1",
        name = "ABS",
        type = AccountType.Audiobookshelf(
            host = "https://abs.example",
            username = "u",
            accessToken = "at",
            refreshToken = "rt",
        ),
    )

    private lateinit var player: FakeAudiobookFilePlayer
    private lateinit var api: AudiobookshelfApi
    private lateinit var queue: ABSProgressSyncQueue
    private lateinit var playerState: MutableStateFlow<PlaybackState>
    private lateinit var sourceFlow: MutableStateFlow<PlaybackSource?>
    private var nowMs = 0L

    /** Wall-clock jump the monotonic clock (elapsedRealtime in prod) does NOT see. */
    private var wallJumpMs = 0L

    private val testScope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        player = FakeAudiobookFilePlayer()
        queue = ABSProgressSyncQueue(File(tmp.root, "queue.json"))
        playerState = MutableStateFlow(PlaybackState.Playing)
        sourceFlow = MutableStateFlow(null)
        nowMs = 0L
        wallJumpMs = 0L
        api = mockk()
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session()
        coEvery { api.syncSession(any(), any(), any(), any()) } returns Unit
        coEvery { api.closeSession(any()) } returns Unit
        coEvery { api.batchUpdateProgress(any()) } returns Unit
        every { api.resolveContentUrl(any()) } answers {
            ("https://abs.example" + firstArg<String>() + "?token=x").toHttpUrl()
        }
        every { api.coverUrl(any(), any(), any()) } returns "https://abs.example/cover".toHttpUrl()
    }

    private fun coordinator(
        offlineBooks: OfflineAudiobookSource? = null,
        persistenceService: PersistenceService? = null,
    ) = AudiobookPlaybackCoordinator(
        player = player,
        queue = queue,
        apiFactory = { _, _, _, _, _ -> api },
        persistenceService = persistenceService,
        playerState = playerState,
        playbackSource = sourceFlow,
        offlineBooks = offlineBooks,
        scope = testScope,
        clock = { nowMs },
        elapsedClock = { nowMs - wallJumpMs },
    )

    /** A persistence stub returning fixed [settings] — for the auto-delete gate. */
    private fun fakePersistence(settings: AppSettings): PersistenceService {
        val ps = mockk<PersistenceService>()
        coEvery { ps.loadSettings() } returns settings
        every { ps.loadSettingsSync() } returns settings
        every { ps.settings } returns MutableStateFlow(settings)
        every { ps.deviceId() } returns "test-device"
        return ps
    }

    // ---- resume precedence (pure) -----------------------------------------

    @Test
    fun `resumePosition applies strict four-level precedence`() {
        val resume = AudiobookPlaybackCoordinator.Companion::resumePosition
        assertEquals(0.0, resume(null, null, null, null), 1e-9)
        assertEquals(4.0, resume(null, null, null, 4.0), 1e-9)
        assertEquals(3.0, resume(null, null, 3.0, 4.0), 1e-9)
        assertEquals(2.0, resume(null, 2.0, 3.0, 4.0), 1e-9)
        assertEquals(1.0, resume(1.0, 2.0, 3.0, 4.0), 1e-9)
    }

    // ---- resume precedence (integration) ----------------------------------

    @Test
    fun `explicit override wins and lands in the right file`() = runTest {
        coordinator().playAudiobook(account, "book1", resumeOverride = 120.0)
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file1.m4b"))
        assertEquals(20_000L, play.startPositionMs) // 120s global = 20s into file 1
    }

    @Test
    fun `pending offline queue position beats the session currentTime`() = runTest {
        // Flush fails (batch endpoint down) so the queued position survives.
        coEvery { api.batchUpdateProgress(any()) } throws AudiobookshelfApiException.ServerError(503)
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L))
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = 50.0)

        coordinator().playAudiobook(account, "book1")
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file1.m4b"))
        assertEquals(100_000L, play.startPositionMs) // 200s global = 100s into file 1
    }

    @Test
    fun `session currentTime is used when nothing is queued`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = 50.0)
        coordinator().playAudiobook(account, "book1")
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file0.m4b"))
        assertEquals(50_000L, play.startPositionMs)
    }

    @Test
    fun `queued progress is flushed before the session opens`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L))
        coordinator().playAudiobook(account, "book1")
        // Successful flush cleared the queue, so resume fell through to the
        // session currentTime (0.0) — never rewound, the server got 200 first.
        coVerify(exactly = 1) { api.batchUpdateProgress(any()) }
        assertTrue(queue.isEmpty)
        assertEquals(0L, player.lastPlay!!.startPositionMs)
    }

    // ---- sync throttle + timeListened accounting ---------------------------

    @Test
    fun `no sync before 20s, sync fires at 20s with listened delta`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")

        nowMs = 10_000; player.positionMs = 10_000
        c.onTick()
        coVerify(exactly = 0) { api.syncSession(any(), any(), any(), any()) }

        nowMs = 20_000; player.positionMs = 20_000
        c.onTick()
        coVerify(exactly = 1) {
            api.syncSession("sess1", currentTime = 20.0, timeListened = 20.0, duration = 400.0)
        }
    }

    @Test
    fun `forced sync on pause resets the throttle timer`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")

        // Pause at t=10s — forced sync (10s listened).
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 10.0, timeListened = 10.0, duration = 400.0) }

        // Resume; 15s after the forced sync — still throttled.
        playerState.value = PlaybackState.Playing
        nowMs = 25_000; player.positionMs = 25_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession(any(), any(), any(), any()) }

        // 20s after the forced sync — next periodic sync, delta since pause.
        nowMs = 30_000; player.positionMs = 30_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 30.0, timeListened = 20.0, duration = 400.0) }
    }

    @Test
    fun `backward seek forces a sync with zero timeListened`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 50.0)
        player.positionMs = 50_000

        c.seekTo(5.0)
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 5.0, timeListened = 0.0, duration = 400.0) }
    }

    // ---- seek --------------------------------------------------------------

    @Test
    fun `seek within the current file seeks the player in place`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.seekTo(60.0)
        assertEquals(listOf(60_000L), player.seeks)
        assertEquals(1, player.played.size) // no reload
    }

    @Test
    fun `seek across a file boundary loads the target file at its offset`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.seekTo(300.0)
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file2.m4b"))
        assertEquals(50_000L, play.startPositionMs)
        // Position was 0 at seek time — the jumped span is NOT listened time.
        coVerify { api.syncSession("sess1", currentTime = 300.0, timeListened = 0.0, duration = 400.0) }
    }

    @Test
    fun `93r seeking to a fractional chapter start shows that chapter while paused`() = runTest {
        // File 1 starts at 100.0: 100.1 - 100.0 = 0.0999..., which truncates to 99ms
        // and reads back as 100.099 — before the chapter start.
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session().copy(
            chapters = listOf(AbsChapter(0, "Chapter 0", 0.0, 100.1), AbsChapter(1, "Chapter 1", 100.1, 400.0)),
        )
        playerState.value = PlaybackState.Paused
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 120.0)
        c.seekTo(100.1)
        assertEquals(1, c.currentChapter()!!.id)
        c.onTick() // the paused tick must not flip the caption back
        assertEquals("Chapter 1", c.nowPlaying.value!!.chapterTitle)
    }

    // ---- chapter skip ------------------------------------------------------

    @Test
    fun `next and previous route through the chapter timeline with the 3s rule`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 95.0)
        player.positionMs = 0 // 95s global → file0? no: 95 → file0 covers [0,100): offset 95s
        player.positionMs = 95_000

        c.nextChapter() // from 95 → chapter 2 start (260) — crosses into file2
        assertTrue(player.lastPlay!!.url.contains("/hls/file2.m4b"))
        assertEquals(10_000L, player.lastPlay!!.startPositionMs)

        // >3s into chapter 2 → previous restarts chapter 2 (260).
        player.positionMs = 20_000 // 270s global
        c.previousChapter()
        assertEquals(10_000L, player.lastPlay!!.startPositionMs) // 260 → 10s into file2

        // Within 3s of chapter 2's start → previous jumps to chapter 1 (90).
        player.positionMs = 11_000 // 261s global
        c.previousChapter()
        assertTrue(player.lastPlay!!.url.contains("/hls/file0.m4b"))
        assertEquals(90_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `chapters getter is sorted by start even when the session lists them out of order`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns
            session().copy(chapters = listOf(chapters[2], chapters[0], chapters[1]))
        val c = coordinator()
        assertTrue(c.chapters.isEmpty()) // idle
        c.playAudiobook(account, "book1")
        assertEquals(chapters, c.chapters)
    }

    // ---- file chaining -----------------------------------------------------

    @Test
    fun `end of file syncs the boundary and chains the next file`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 100_000

        c.onFileEnded()
        coVerify { api.syncSession("sess1", currentTime = 100.0, timeListened = 100.0, duration = 400.0) }
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file1.m4b"))
        assertEquals(0L, play.startPositionMs)
        assertEquals(0, player.stopCount)
    }

    @Test
    fun `end of the last file finishes the book and closes the session`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 390.0)
        player.positionMs = 150_000 // end of file2

        c.onFileEnded()
        coVerify { api.syncSession("sess1", currentTime = 400.0, timeListened = any(), duration = 400.0) }
        coVerify(exactly = 1) { api.closeSession("sess1") }
        assertTrue(player.stopCount > 0)
    }

    // ---- SessionNotFound → reopen -----------------------------------------

    @Test
    fun `SessionNotFound reopens the session and retries the sync at the current position`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returnsMany
            listOf(session("sess1"), session("sess2"))
        coEvery { api.syncSession("sess1", any(), any(), any()) } throws AudiobookshelfApiException.SessionNotFound
        coEvery { api.syncSession("sess2", any(), any(), any()) } returns Unit

        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000

        c.seekTo(30.0) // forced sync → 404 → reopen → retry
        coVerify(exactly = 2) { api.openPlaybackSession(any(), any(), any(), any()) }
        coVerify(exactly = 1) { api.syncSession("sess2", currentTime = 30.0, timeListened = any(), duration = 400.0) }
        assertTrue(queue.isEmpty) // handled live, nothing queued
    }

    // ---- offline fallback --------------------------------------------------

    @Test
    fun `an unreachable server sends the update to the offline queue`() = runTest {
        coEvery { api.syncSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000

        c.seekTo(30.0)
        assertEquals(30.0, queue.pendingPosition("book1")!!, 1e-9)
    }

    // ---- cross-source takeover (review B1) --------------------------------

    @Test
    fun `music takeover finalizes the book once at its last observed position`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 5_000; player.positionMs = 42_000
        c.onTick() // last observed audiobook position = 42s

        // Music starts: the wrapper swaps straight to a Library source without
        // ever emitting Idle.
        sourceFlow.value = PlaybackSource.Library(listOf(TestFixtures.makeTrack()), 0)
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
        coVerify(exactly = 1) { api.closeSession("sess1") }
        assertNull(c.nowPlaying.value)

        // The music track's position advances — the coordinator must NEVER
        // read it as audiobook progress again.
        nowMs = 60_000; player.positionMs = 90_000
        c.onTick()
        c.onTick()
        coVerify(exactly = 1) { api.syncSession(any(), any(), any(), any()) }
    }

    // ---- forward seek accounting (review B2) ------------------------------

    @Test
    fun `forward seek reports only pre-seek listened time, never the skipped span`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 10_000 // 10s actually listened

        c.seekTo(300.0) // scrub far forward
        coVerify(exactly = 1) {
            api.syncSession("sess1", currentTime = 300.0, timeListened = 10.0, duration = 400.0)
        }
    }

    // ---- offline playback from a downloaded book (bead .1.6) ---------------

    /** Serves one downloaded book; records manifest position writes. */
    private class FakeOfflineSource(
        private val book: OfflineAudiobook? = null,
        private val episode: OfflineAudiobook? = null,
    ) : OfflineAudiobookSource {
        val savedPositions = mutableListOf<Pair<String, Double>>()
        val savedEpisodePositions = mutableListOf<Triple<String, String, Double>>()
        val deletedEpisodes = mutableListOf<Pair<String, String>>()
        override suspend fun completeBook(libraryItemId: String): OfflineAudiobook? = book
        override suspend fun completeEpisode(showLibraryItemId: String, episodeId: String): OfflineAudiobook? = episode
        override suspend fun savePosition(libraryItemId: String, episodeId: String?, seconds: Double) {
            if (episodeId == null) savedPositions += libraryItemId to seconds
            else savedEpisodePositions += Triple(libraryItemId, episodeId, seconds)
        }
        override suspend fun deleteEpisode(showLibraryItemId: String, episodeId: String) {
            deletedEpisodes += showLibraryItemId to episodeId
        }
    }

    /** Same three-file shape as the streaming session, but with file:// URLs. */
    private fun offlineBook(currentTime: Double = 0.0) = OfflineAudiobook(
        libraryItemId = "book1",
        title = "My Book",
        author = "Author",
        coverPath = "/dl/abs_book1_cover.webp",
        currentTime = currentTime,
        timeline = AudiobookTimeline(
            listOf(
                AbsAudioTrack(0, 0.0, 100.0, null, "file:///dl/f0.m4b"),
                AbsAudioTrack(1, 100.0, 150.0, null, "file:///dl/f1.m4b"),
                AbsAudioTrack(2, 250.0, 150.0, null, "file:///dl/f2.m4b"),
            ),
            chapters,
        ),
    )

    @Test
    fun `online sync updates the manifest position cache`() = runTest {
        // Review B1: hours of ONLINE listening must keep the download
        // manifest's resume position fresh — reboot + airplane mode would
        // otherwise resume at the stale download-time position.
        val offline = FakeOfflineSource(offlineBook())
        val c = coordinator(offline)
        c.playAudiobook(account, "book1") // streaming session opens fine

        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // periodic ONLINE sync
        coVerify(exactly = 1) { api.syncSession(any(), any(), any(), any()) }
        assertTrue(offline.savedPositions.contains("book1" to 20.0))
    }

    @Test
    fun `session open failure falls back to the complete local copy`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val offline = FakeOfflineSource(offlineBook(currentTime = 50.0))
        coordinator(offline).playAudiobook(account, "book1")

        val play = player.lastPlay!!
        assertEquals("file:///dl/f0.m4b", play.url)
        assertEquals(50_000L, play.startPositionMs) // manifest-cached resume
        assertEquals("My Book", play.source.bookTitle)
        assertEquals(400.0, play.source.totalDurationSeconds, 1e-9)
    }

    @Test
    fun `no session and no complete download does not start playback`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        coordinator(FakeOfflineSource(null)).playAudiobook(account, "book1")
        assertNull(player.lastPlay)
    }

    @Test
    fun `offline resume - pending queue position beats the manifest cache`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        coEvery { api.batchUpdateProgress(any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L))

        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0))).playAudiobook(account, "book1")

        val play = player.lastPlay!!
        assertEquals("file:///dl/f1.m4b", play.url) // 200s global = file 1
        assertEquals(100_000L, play.startPositionMs)
    }

    @Test
    fun `offline progress goes only to the queue and the manifest cache`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val offline = FakeOfflineSource(offlineBook())
        val c = coordinator(offline)
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000

        c.seekTo(30.0)
        coVerify(exactly = 0) { api.syncSession(any(), any(), any(), any()) }
        assertEquals(30.0, queue.pendingPosition("book1")!!, 1e-9)
        assertTrue(offline.savedPositions.contains("book1" to 30.0))
    }

    @Test
    fun `offline seek crosses file boundaries through the manifest timeline`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val c = coordinator(FakeOfflineSource(offlineBook()))
        c.playAudiobook(account, "book1")
        c.seekTo(300.0)

        val play = player.lastPlay!!
        assertEquals("file:///dl/f2.m4b", play.url)
        assertEquals(50_000L, play.startPositionMs)
    }

    // ---- stop / finalize ---------------------------------------------------

    @Test
    fun `stop syncs the last observed position and closes the session`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 5_000; player.positionMs = 42_000
        c.onTick() // records lastObservedGlobal = 42

        c.stop()
        coVerify { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
        coVerify(exactly = 1) { api.closeSession("sess1") }
        assertTrue(player.stopCount > 0)
        assertNull(c.nowPlaying.value)
    }

    // ---- speed -------------------------------------------------------------

    @Test
    fun `speed is applied to the player, clamped, and passed to every file load`() = runTest {
        val c = coordinator()
        c.setSpeed(1.5f)
        assertEquals(listOf(1.5f), player.rates)

        c.setSpeed(99f)
        assertEquals(3.0f, c.speed, 0f)

        c.setSpeed(1.5f)
        c.playAudiobook(account, "book1")
        assertEquals(1.5f, player.lastPlay!!.rate, 0f)
    }

    @Test
    fun `cycleSpeed walks the steps and wraps`() = runTest {
        val c = coordinator()
        assertEquals(1.0f, c.speed, 0f)
        c.cycleSpeed()
        assertEquals(1.25f, c.speed, 0f)
        c.setSpeed(3.0f)
        c.cycleSpeed()
        assertEquals(0.75f, c.speed, 0f) // wraps past the top step
    }

    // ---- metadata ----------------------------------------------------------

    @Test
    fun `the published source carries book title, chapter and total duration`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 95.0)
        val source = player.lastPlay!!.source
        assertEquals("My Book", source.bookTitle)
        assertEquals("Author", source.author)
        assertEquals("Chapter 1", source.chapterTitle)
        assertEquals(400.0, source.totalDurationSeconds, 1e-9)
        assertEquals("book1", source.libraryItemId)
    }

    @Test
    fun `crossing a chapter boundary republishes the source with the new chapter`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 95_000 // crossed from Chapter 0 into Chapter 1
        c.onTick()
        assertEquals("Chapter 1", player.lastSourceUpdate!!.chapterTitle)
    }

    // ---- podcast episodes (beads_adagio-59p.2.2) ---------------------------

    private val jan = "Thu, 01 Jan 2026 00:00:00 GMT"
    private val feb = "Sun, 01 Feb 2026 00:00:00 GMT"

    private val ep1 = AbsEpisode(id = "ep1", title = "Episode One", pubDate = jan)
    private val ep2 = AbsEpisode(id = "ep2", title = "Episode Two", pubDate = feb)

    private fun podcastContext() = PodcastPlaybackContext(
        libraryItemId = "show1",
        showTitle = "The Show",
        episodes = listOf(ep1, ep2),
        order = PodcastEpisodeOrder.NEWEST_FIRST,
    )

    /** One 1800s file; chapters deliberately non-empty to prove the episode
     *  timeline discards them. */
    private fun episodeSession(id: String, currentTime: Double? = 0.0) = AbsPlaybackSession(
        id = id,
        playMethod = 0,
        currentTime = currentTime,
        duration = 1800.0,
        chapters = chapters,
        audioTracks = listOf(track(0, 0.0, 1800.0)),
        displayTitle = "Episode One",
        mediaMetadata = AbsMetadata(title = "The Show", author = "Host"),
    )

    private fun stubEpisodeSessions() {
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } returns episodeSession("esess1")
        coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } returns episodeSession("esess2")
        coEvery { api.getEpisodeProgress(any(), any()) } returns null
    }

    @Test
    fun `playPodcastEpisode opens the episode session with episode metadata and no chapters`() = runTest {
        stubEpisodeSessions()
        coordinator().playPodcastEpisode(account, "show1", "ep1", podcastContext())

        coVerify(exactly = 1) { api.openPlaybackSession("show1", "ep1", any(), any()) }
        val source = player.lastPlay!!.source
        assertEquals("Episode One", source.bookTitle) // Media3 title = episode title
        assertEquals("The Show", source.author) // artist/subtitle = show title
        assertEquals("show1", source.libraryItemId) // artwork = show cover
        assertNull(source.chapterTitle) // episode sessions carry no chapters
        assertEquals(1800.0, source.totalDurationSeconds, 1e-9)
    }

    @Test
    fun `episode sync failure queues an update carrying the episodeId`() = runTest {
        stubEpisodeSessions()
        coEvery { api.syncSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 30_000
        c.seekTo(30.0)

        val queued = queue.snapshot().single()
        assertEquals("show1", queued.libraryItemId)
        assertEquals("ep1", queued.episodeId)
        assertEquals(30.0, queued.currentTime, 1e-9)
        // Strictly keyed (itemId, episodeId) — never collapsed onto the show key.
        assertEquals(30.0, queue.pendingPosition("show1", "ep1")!!, 1e-9)
        assertNull(queue.pendingPosition("show1"))

        // The batch flush body carries the episodeId through to the server.
        coEvery { api.syncSession(any(), any(), any(), any()) } returns Unit
        queue.flush(api)
        coVerify(exactly = 1) {
            api.batchUpdateProgress(match { it.single().episodeId == "ep1" })
        }
    }

    @Test
    fun `episode resume uses the pending queue position keyed to that episode`() = runTest {
        stubEpisodeSessions()
        coEvery { api.batchUpdateProgress(any()) } throws AudiobookshelfApiException.ServerError(503)
        queue.enqueue(
            AbsProgressUpdate.of("show1", episodeId = "ep1", currentTime = 900.0, duration = 1800.0, lastUpdate = 1L),
        )
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } returns
            episodeSession("esess1", currentTime = 50.0)

        coordinator().playPodcastEpisode(account, "show1", "ep1", podcastContext())
        assertEquals(900_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `a pending position for a DIFFERENT episode of the show never applies`() = runTest {
        stubEpisodeSessions()
        coEvery { api.batchUpdateProgress(any()) } throws AudiobookshelfApiException.ServerError(503)
        queue.enqueue(
            AbsProgressUpdate.of("show1", episodeId = "ep2", currentTime = 900.0, duration = 1800.0, lastUpdate = 1L),
        )
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } returns
            episodeSession("esess1", currentTime = 50.0)

        coordinator().playPodcastEpisode(account, "show1", "ep1", podcastContext())
        assertEquals(50_000L, player.lastPlay!!.startPositionMs) // fell through to session time
    }

    @Test
    fun `end of an episode auto-plays the next unplayed episode from the carried context`() = runTest {
        stubEpisodeSessions()
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000

        c.onFileEnded()

        // Selector hydrated the candidate, then chained into ep2 — no show refetch.
        coVerify(exactly = 1) { api.getEpisodeProgress("show1", "ep2") }
        coVerify(exactly = 1) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        coVerify(exactly = 0) { api.getItem(any()) }
        assertEquals(2, player.played.size)
        assertEquals("Episode Two", player.played[1].source.bookTitle) // title from the carried context
        // The finished episode's session was finalized before the next opened.
        coVerify(exactly = 1) { api.closeSession("esess1") }
    }

    @Test
    fun `end of the last unplayed episode stops instead of replaying older ones`() = runTest {
        stubEpisodeSessions()
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep2", podcastContext())
        player.positionMs = 1_800_000

        c.onFileEnded() // ep2 is the newest — nextUnplayed can only stop

        coVerify(exactly = 0) { api.openPlaybackSession("show1", "ep1", any(), any()) }
        assertTrue(player.stopCount > 0)
        coVerify(exactly = 1) { api.closeSession("esess2") }
    }

    // ---- offline episode download + auto-delete (bead .2.3) ----------------

    /** One 1800s single-file episode with a file:// URL (no chapters). */
    private fun offlineEpisode(currentTime: Double = 0.0) = OfflineAudiobook(
        libraryItemId = "show1", // plays under the SHOW id, not the composite record id
        title = "Episode One",
        author = "The Show",
        coverPath = "/dl/episode_show1_ep1_cover.webp",
        currentTime = currentTime,
        timeline = AudiobookTimeline(
            listOf(AbsAudioTrack(0, 0.0, 1800.0, null, "file:///dl/ep1.m4b")),
            emptyList(),
        ),
    )

    @Test
    fun `shouldAutoDeleteEpisode fires only on natural finish AND setting on`() {
        val gate = AudiobookPlaybackCoordinator.Companion::shouldAutoDeleteEpisode
        assertTrue(gate(true, true))
        assertEquals(false, gate(true, false)) // setting off
        assertEquals(false, gate(false, true)) // not a natural finish
        assertEquals(false, gate(false, false))
    }

    @Test
    fun `session open failure falls back to the complete local episode keyed by episode`() = runTest {
        stubEpisodeSessions()
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        coEvery { api.batchUpdateProgress(any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        val offline = FakeOfflineSource(episode = offlineEpisode(currentTime = 300.0))
        val c = coordinator(offline)
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())

        val play = player.lastPlay!!
        assertEquals("file:///dl/ep1.m4b", play.url)
        assertEquals(300_000L, play.startPositionMs) // manifest-cached resume
        assertEquals("Episode One", play.source.bookTitle)
        assertEquals("show1", play.source.libraryItemId)

        // Offline progress is keyed to (show, episode), never the bare show key.
        player.positionMs = 30_000
        c.seekTo(30.0)
        val queued = queue.snapshot().single()
        assertEquals("show1", queued.libraryItemId)
        assertEquals("ep1", queued.episodeId)
        assertTrue(offline.savedEpisodePositions.any { it.first == "show1" && it.second == "ep1" })
    }

    @Test
    fun `no session and no downloaded episode does not start playback`() = runTest {
        stubEpisodeSessions()
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))

        coordinator(FakeOfflineSource(episode = null)).playPodcastEpisode(account, "show1", "ep1", podcastContext())
        assertNull(player.lastPlay)
    }

    @Test
    fun `natural episode finish deletes the download when auto-delete is on`() = runTest {
        stubEpisodeSessions()
        val offline = FakeOfflineSource()
        val ps = fakePersistence(
            AppSettings(
                autoDeleteEpisodeAfterPlayed = true,
                podcastEpisodeEndBehavior = PodcastEpisodeEndBehavior.STOP,
            ),
        )
        val c = coordinator(offline, ps)
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000

        c.onFileEnded() // natural finish

        assertEquals(listOf("show1" to "ep1"), offline.deletedEpisodes)
    }

    @Test
    fun `natural episode finish does not delete when auto-delete is off`() = runTest {
        stubEpisodeSessions()
        val offline = FakeOfflineSource()
        val ps = fakePersistence(
            AppSettings(
                autoDeleteEpisodeAfterPlayed = false,
                podcastEpisodeEndBehavior = PodcastEpisodeEndBehavior.STOP,
            ),
        )
        val c = coordinator(offline, ps)
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000

        c.onFileEnded()

        assertTrue(offline.deletedEpisodes.isEmpty())
    }

    @Test
    fun `stopping an episode never auto-deletes even with the setting on`() = runTest {
        stubEpisodeSessions()
        val offline = FakeOfflineSource()
        val ps = fakePersistence(AppSettings(autoDeleteEpisodeAfterPlayed = true))
        val c = coordinator(offline, ps)
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())

        c.stop() // user stop — not the file-ended path

        assertTrue(offline.deletedEpisodes.isEmpty())
    }

    @Test
    fun `a finished next candidate is skipped during auto-play selection`() = runTest {
        stubEpisodeSessions()
        coEvery { api.getEpisodeProgress("show1", "ep2") } returns AbsMediaProgress(isFinished = true)
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000

        c.onFileEnded() // only newer candidate is finished → stop

        coVerify(exactly = 0) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        assertTrue(player.stopCount > 0)
    }

    @Test
    fun `end of a book never consults the episode selector`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 390.0)
        player.positionMs = 150_000 // end of the last file

        c.onFileEnded()

        coVerify(exactly = 0) { api.getEpisodeProgress(any(), any()) }
        coVerify(exactly = 1) { api.openPlaybackSession(any(), any(), any(), any()) } // no chained session
        assertTrue(player.stopCount > 0)
    }

    @Test
    fun `Stop during the selection network window cancels the auto-advance`() = runTest {
        stubEpisodeSessions()
        // Gate the candidate lookup so the selector parks mid-network while the
        // test drives a Stop — UnconfinedTestDispatcher parks at the suspend
        // point and hands control back here.
        val gate = CompletableDeferred<Unit>()
        coEvery { api.getEpisodeProgress("show1", "ep2") } coAnswers {
            gate.await()
            null
        }

        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000
        c.onFileEnded() // selector now suspended on the gate

        c.stop() // user stops mid-selection: episodeId -> null, active -> false
        gate.complete(Unit) // release the lookup; the guard must bail now

        coVerify(exactly = 0) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        assertNull(c.nowPlaying.value) // no resurrection
    }

    @Test
    fun `tapping a different episode during selection is not overridden by auto-advance`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.getEpisodeProgress("show1", "ep2") } coAnswers {
            gate.await()
            null
        }

        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000
        c.onFileEnded() // selector suspended on the gate

        // User taps ep2 directly while the old episode's selector is parked.
        c.playPodcastEpisode(account, "show1", "ep2", podcastContext())
        gate.complete(Unit) // release the ep1 selector — its guard must bail

        // ep2 opened exactly once (the user's tap), NOT again from auto-advance.
        coVerify(exactly = 1) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        assertEquals("Episode Two", c.nowPlaying.value?.bookTitle)
    }

    @Test
    fun `playPodcastEpisode without a context fetches the show once for auto-play`() = runTest {
        stubEpisodeSessions()
        coEvery { api.getItem("show1") } returns AbsLibraryItem(
            id = "show1",
            media = AbsMedia(
                metadata = AbsMetadata(title = "The Show"),
                episodes = listOf(ep1, ep2),
            ),
        )

        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1") // shelf/recent tap: no list in hand
        coVerify(exactly = 1) { api.getItem("show1") }
        assertEquals("The Show", player.lastPlay!!.source.author)

        player.positionMs = 1_800_000
        c.onFileEnded() // context was built from the fetch — auto-advance works
        coVerify(exactly = 1) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        coVerify(exactly = 1) { api.getItem("show1") } // and never refetched
    }

    // ---- sleep timer (beads_adagio-ir7.15.4) --------------------------------

    @Test
    fun `minutes timer pauses after N minutes via the production ticker on virtual time`() {
        val ts = TestScope(StandardTestDispatcher())
        val c = AudiobookPlaybackCoordinator(
            player = player, queue = queue, apiFactory = { _, _, _, _, _ -> api },
            playerState = playerState, playbackSource = sourceFlow,
            scope = ts, clock = { ts.testScheduler.currentTime }, elapsedClock = { ts.testScheduler.currentTime },
        )
        ts.launch { c.playAudiobook(account, "book1") }
        ts.runCurrent()
        c.startSleepTimer(minutes = 5)

        ts.advanceTimeBy(5 * 60_000L - 1_000L)
        ts.runCurrent()
        assertEquals(0, player.pauseCount)
        assertEquals(SleepTimer.Countdown(1_000, 5), c.sleepTimer.value)

        ts.advanceTimeBy(1_000L)
        ts.runCurrent()
        assertEquals(1, player.pauseCount)
        assertEquals(listOf("book1"), player.pausedItemIds) // the wrapper drops a pause for any other book
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
        assertEquals(0, player.stopCount) // pause, never stop
        c.stop() // ends the infinite ticker so the scope can be dropped
        ts.runCurrent()
    }

    @Test
    fun `minutes timer does not count time spent paused`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 60_000; c.onTick()
        playerState.value = PlaybackState.Paused
        nowMs = 3_600_000; c.onTick() // an hour paused
        playerState.value = PlaybackState.Playing
        nowMs = 3_601_000; c.onTick()
        assertEquals(SleepTimer.Countdown(4 * 60_000L - 1_000L, 5), c.sleepTimer.value)
        assertEquals(0, player.pauseCount)
    }

    @Test
    fun `a fired timer pauses and the pause sync records the position`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; player.positionMs = 80_000
        c.onTick()
        assertEquals(1, player.pauseCount)
        // The wrapper's pause surfaces as Playing -> Paused, which forces a sync.
        playerState.value = PlaybackState.Paused
        coVerify { api.syncSession("sess1", currentTime = 80.0, timeListened = any(), duration = 400.0) }
        coVerify(exactly = 0) { api.closeSession(any()) } // session kept for resume
    }

    @Test
    fun `end of chapter fires when the position crosses the current chapter end`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 80.0) // chapter 0 ends at 90
        c.startSleepTimerEndOfChapter()
        assertEquals(SleepTimer.EndOfChapter(90.0), c.sleepTimer.value)
        nowMs = 1_000; player.positionMs = 89_000; c.onTick()
        assertEquals(0, player.pauseCount)
        nowMs = 2_000; player.positionMs = 90_500; c.onTick()
        assertEquals(1, player.pauseCount)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `end of chapter follows a chapter skip to the new chapter`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 10.0)
        c.startSleepTimerEndOfChapter()
        c.nextChapter() // -> chapter 1 [90, 260)
        assertEquals(SleepTimer.EndOfChapter(260.0), c.sleepTimer.value)
    }

    @Test
    fun `end of chapter is ignored for a book without chapters`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns
            session().copy(chapters = emptyList())
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimerEndOfChapter()
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `manual stop cancels the timer`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 10)
        c.stop()
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `switching to library cancels the timer`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 10)
        sourceFlow.value = PlaybackSource.Library(listOf(TestFixtures.makeTrack()), 0)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `switching to radio cancels the timer`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 10)
        sourceFlow.value = PlaybackSource.Radio(TestFixtures.makeChannel())
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `manual pause does not cancel the timer`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 10)
        playerState.value = PlaybackState.Paused
        nowMs = 5_000; c.onTick()
        assertEquals(SleepTimer.Countdown(600_000, 10), c.sleepTimer.value)
    }

    @Test
    fun `Off cancels the timer and nothing fires`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        c.cancelSleepTimer()
        nowMs = 600_000; c.onTick()
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
        assertEquals(0, player.pauseCount)
    }

    @Test
    fun `a timer cannot be started with no active book`() {
        val c = coordinator()
        c.startSleepTimer(minutes = 5)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    // ---- sleep timer review fixes (H1, L1, L2, nits) -------------------------

    /** One chapter per file: chapter ends == file boundaries (100, 250). */
    private fun chapterPerFileSession() = session().copy(
        chapters = listOf(
            AbsChapter(0, "Chapter 0", 0.0, 100.0),
            AbsChapter(1, "Chapter 1", 100.0, 250.0),
            AbsChapter(2, "Chapter 2", 250.0, 400.0),
        ),
    )

    @Test
    fun `H1 end of chapter at a file boundary waits for the next file to play, then pauses`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns chapterPerFileSession()
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 95.0)
        c.startSleepTimerEndOfChapter()
        assertEquals(SleepTimer.EndOfChapter(100.0), c.sleepTimer.value)
        nowMs = 1_000; player.positionMs = 99_600; c.onTick()
        assertEquals(0, player.pauseCount)

        // File 0 ends; file 1 is opening — the wrapper reports Buffering and the
        // pending start (0 in file 1 = global 100 = the chapter end).
        c.onFileEnded()
        playerState.value = PlaybackState.Buffering
        nowMs = 2_000; c.onTick()
        assertEquals(SleepTimer.EndOfChapter(100.0), c.sleepTimer.value) // still armed
        assertEquals(0, player.pauseCount) // a pause now would be a no-op in the wrapper

        playerState.value = PlaybackState.Playing
        nowMs = 3_000; player.positionMs = 400; c.onTick()
        assertEquals(1, player.pauseCount)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `a fire whose pause did not take effect is re-issued once the player plays`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; c.onTick()
        assertEquals(1, player.pauseCount)
        // The posted pause lost the race with a file boundary: no Paused event,
        // the next file opens and plays.
        playerState.value = PlaybackState.Buffering
        nowMs = 301_000; c.onTick()
        assertEquals(1, player.pauseCount)
        playerState.value = PlaybackState.Playing
        nowMs = 302_000; c.onTick()
        assertEquals(2, player.pauseCount)
        // Now it took: Paused. A later user resume is never re-paused.
        playerState.value = PlaybackState.Paused
        playerState.value = PlaybackState.Playing
        nowMs = 303_000; c.onTick()
        assertEquals(2, player.pauseCount)
    }

    @Test
    fun `L-b an Error clears a pending fire so a deliberate play from Error is not re-paused`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; c.onTick()
        assertEquals(1, player.pauseCount)
        playerState.value = PlaybackState.Error("boom")
        playerState.value = PlaybackState.Playing // user hit play from Error
        nowMs = 301_000; c.onTick()
        assertEquals(1, player.pauseCount)
    }

    // L-a: the wrapper's sleep hold is released by every playAudiobookFile, so an
    // auto-advance racing the fire must re-arm it after the next file's load.
    @Test
    fun `L-a an auto-advance after the fire re-issues the pause behind the new file load`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; c.onTick()
        assertEquals(1, player.pauseCount)
        val loads = player.played.size
        c.onFileEnded() // EndReached was already queued behind the fire
        assertEquals(loads + 1, player.played.size)
        assertEquals(2, player.pauseCount)
        assertEquals(listOf("play", "pause"), player.calls.takeLast(2)) // pause re-armed AFTER the load
    }

    // L1: a pending fire must survive into the podcast end path — playPodcastEpisode's
    // finalize would clear it and the next episode would play past the timer.
    @Test
    fun `L1 a podcast episode ending after the fire stops instead of auto-playing the next`() = runTest {
        stubEpisodeSessions()
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; c.onTick()
        assertEquals(1, player.pauseCount)
        player.positionMs = 1_800_000

        c.onFileEnded() // the posted pause landed on an ended player — no Paused event

        coVerify(exactly = 0) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        assertEquals(1, player.played.size)
        assertTrue(player.stopCount > 0)
    }

    @Test
    fun `an auto-advance with no pending fire does not pause`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.onFileEnded()
        assertEquals(0, player.pauseCount)
    }

    @Test
    fun `Off cancels a pending fire`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        nowMs = 300_000; c.onTick()
        playerState.value = PlaybackState.Buffering
        c.cancelSleepTimer()
        playerState.value = PlaybackState.Playing
        nowMs = 301_000; c.onTick()
        assertEquals(1, player.pauseCount)
    }

    @Test
    fun `L1 a seek after the timer fired does not revive it`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 80.0)
        c.startSleepTimerEndOfChapter()
        nowMs = 1_000; player.positionMs = 90_500; c.onTick()
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
        c.seekTo(10.0)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }

    @Test
    fun `L2 countdown uses the monotonic clock - a wall clock jump does not fire it`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.startSleepTimer(minutes = 5)
        wallJumpMs = 3_600_000; nowMs = 3_601_000 // wall clock jumps an hour (NTP / user change)
        c.onTick()
        assertEquals(SleepTimer.Countdown(299_000, 5), c.sleepTimer.value)
        assertEquals(0, player.pauseCount)
        wallJumpMs = 3_602_000; c.onTick() // a negative step never adds time back
        assertEquals(SleepTimer.Countdown(299_000, 5), c.sleepTimer.value)
    }

    @Test
    fun `a seek into a gap with no chapter cancels end of chapter instead of firing at once`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session().copy(
            chapters = listOf(AbsChapter(0, "Chapter 0", 0.0, 90.0), AbsChapter(1, "Chapter 1", 120.0, 400.0)),
        )
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 10.0)
        c.startSleepTimerEndOfChapter()
        c.seekTo(100.0)
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
        nowMs = 1_000; c.onTick()
        assertEquals(0, player.pauseCount)
    }

    @Test
    fun `end of chapter cannot be started in a gap between chapters`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session().copy(
            chapters = listOf(AbsChapter(0, "Chapter 0", 0.0, 90.0), AbsChapter(1, "Chapter 1", 120.0, 400.0)),
        )
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 100.0)
        c.startSleepTimerEndOfChapter()
        assertEquals(SleepTimer.Off, c.sleepTimer.value)
    }
}
