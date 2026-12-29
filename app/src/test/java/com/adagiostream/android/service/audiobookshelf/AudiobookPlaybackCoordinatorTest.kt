package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.di.AudiobookshelfModule
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import kotlinx.coroutines.awaitCancellation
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext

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
        data class Play(
            val url: String, val source: PlaybackSource.Audiobook, val startPositionMs: Long, val rate: Float,
            val renewUrl: Boolean = false, val paused: Boolean = false,
        )

        val played = mutableListOf<Play>()
        val seeks = mutableListOf<Long>()
        val rates = mutableListOf<Float>()
        var stopCount = 0
        var pauseCount = 0
        var positionMs = 0L
        var lastSourceUpdate: PlaybackSource.Audiobook? = null
        /** How often the listener played something or stopped. */
        var choices = 0
        /** The pause that holds, 0 = none. */
        var pause = 0
        val calls = mutableListOf<String>() // play/pause order
        var onMain = false
        val offMain = mutableListOf<String>()
        private fun touched(what: String) { if (!onMain) offMain += what }

        lateinit var sourceFlow: MutableStateFlow<PlaybackSource?>

        override fun playAudiobookFile(
            streamUrl: String, source: PlaybackSource.Audiobook, startPositionMs: Long, rate: Float, renewUrl: Boolean, paused: Boolean,
        ) {
            sourceFlow.value = source
            touched("play")
            played += Play(streamUrl, source, startPositionMs, rate, renewUrl, paused)
            calls += "play"
            positionMs = startPositionMs
        }

        override fun updateAudiobookSource(source: PlaybackSource.Audiobook) {
            touched("update")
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
            touched("stop")
            stopCount++
        }

        var reopensCancelled = 0
        override fun cancelReopen() {
            touched("cancel reopen")
            reopensCancelled++
        }

        var reopensAllowed = 0
        override fun allowReopen() {
            touched("allow reopen")
            reopensAllowed++
        }

        var gaveUp: String? = null
        override fun giveUpNext(message: String) {
            touched("give up")
            gaveUp = message
        }

        val retargets = mutableListOf<Double?>()

        override fun retargetSleepTimer(chapterEnd: Double?) {
            touched("retarget")
            retargets += chapterEnd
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
    private var inCall = false
    private val opens = mutableListOf<Pair<AudiobookshelfAuth.Tokens?, (AudiobookshelfAuth.Tokens?) -> Unit>>()
    private val stored = mutableListOf<AudiobookshelfAuth.Tokens?>()
    private var stored0: Account? = null
    private var storedFor: String? = null

    private val testScope = TestScope(UnconfinedTestDispatcher())

    @Before
    fun setUp() {
        inCall = false
        player = FakeAudiobookFilePlayer()
        queue = ABSProgressSyncQueue(File(tmp.root, "queue.json").apply { delete() }) // some tests set up more than once
        playerState = MutableStateFlow(PlaybackState.Playing)
        sourceFlow = MutableStateFlow(null)
        player.sourceFlow = sourceFlow
        nowMs = 0L
        api = mockk()
        every { api.auth } returns mockk(relaxed = true)
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session()
        coEvery { api.syncSession(any(), any(), any(), any()) } returns Unit
        coEvery { api.closeSession(any()) } returns Unit
        coEvery { api.batchUpdateProgress(any()) } returns Unit
        coEvery { api.getItem(any()) } answers { AbsLibraryItem(id = firstArg()) }
        coEvery { api.hasItem(any()) } returns true
        coEvery { api.getProgress(any(), any()) } returns null
        every { api.resolveContentUrl(any()) } answers {
            ("https://abs.example" + firstArg<String>() + "?token=x").toHttpUrl()
        }
        every { api.coverUrl(any(), any(), any()) } returns "https://abs.example/cover".toHttpUrl()
    }

    private fun coordinator(
        offlineBooks: OfflineAudiobookSource? = null,
        persistenceService: PersistenceService? = null,
        scope: CoroutineScope = testScope,
        mainDispatcher: CoroutineDispatcher = main,
        accounts: List<Account> = listOf(account),
    ) = AudiobookPlaybackCoordinator(
        player = player,
        queue = queue,
        apiFactory = { _, _, _, tokens, onChanged ->
            opens += tokens to onChanged
            api
        },
        onTokensRotated = { account, tokens ->
            stored += tokens
            storedFor = (account.type as AccountType.Audiobookshelf).refreshToken
        },
        currentAccount = { stored0 ?: it },
        accounts = { accounts },
        persistenceService = persistenceService,
        playerState = playerState,
        playbackSource = sourceFlow,
        listenerChoices = { player.choices },
        listenerPause = { player.pause },
        offlineBooks = offlineBooks,
        scope = scope,
        mainDispatcher = mainDispatcher,
        clock = { nowMs },
        isInCall = { inCall },
    )

    /** What Main does before it gets to the next dispatch. */
    private var beforeMain = {}

    /** Stands for the Main thread: runs at once, and tells [player] so. */
    private val main = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            beforeMain()
            val before = player.onMain
            player.onMain = true
            try { block.run() } finally { player.onMain = before }
        }
    }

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
        assertEquals(0.0, resume(null, null, null, null, 100.0), 1e-9)
        assertEquals(4.0, resume(null, null, null, 4.0, 100.0), 1e-9)
        assertEquals(3.0, resume(null, null, 3.0, 4.0, 100.0), 1e-9)
        assertEquals(2.0, resume(null, 2.0, 3.0, 4.0, 100.0), 1e-9)
        assertEquals(1.0, resume(1.0, 2.0, 3.0, 4.0, 100.0), 1e-9)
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
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = 50.0)

        coordinator().playAudiobook(account, "book1")
        val play = player.lastPlay!!
        assertTrue(play.url.contains("/hls/file1.m4b"))
        assertEquals(100_000L, play.startPositionMs) // 200s global = 100s into file 1
    }

    @Test
    fun `a place left from an earlier run older than the server's progress is dropped and resume takes the server's`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        coEvery { api.getProgress("book1", null) } returns AbsMediaProgress(currentTime = 50.0, lastUpdate = 2L)
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = 50.0)

        coordinator().playAudiobook(account, "book1")
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
        assertTrue(queue.isEmpty)
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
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
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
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

    // ---- timeListened is real time (parity-eic, beads_adagio-tsh5) ---------

    @Test
    fun `at 2x, 60s of book in 30s reports 30s listened`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.setSpeed(2f)

        nowMs = 30_000; player.positionMs = 60_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 60.0, timeListened = 30.0, duration = 400.0) }
    }

    @Test
    fun `timeListened never exceeds the wall clock since the last sync`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")

        // Speed raised just before the sync: 40s of book in 20s at "1x" would say 40.
        nowMs = 20_000; player.positionMs = 40_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 40.0, timeListened = 20.0, duration = 400.0) }
    }

    @Test
    fun `a pause doesn't count as listened`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused // forced sync, 10s

        // Paused 10 minutes, then 20s more listening.
        nowMs = 610_000
        playerState.value = PlaybackState.Playing
        nowMs = 630_000; player.positionMs = 30_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 30.0, timeListened = 20.0, duration = 400.0) }
    }

    @Test
    fun `at 2x a forward seek reports only real time before it`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.setSpeed(2f)
        nowMs = 10_000; player.positionMs = 20_000 // 20s of book in 10s

        c.seekTo(300.0)
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 300.0, timeListened = 10.0, duration = 400.0) }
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
        nowMs = 100_000; player.positionMs = 100_000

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
        assertEquals(30.0, queue.pendingPosition(account, "book1")!!, 1e-9)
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
        nowMs = 10_000; player.positionMs = 10_000 // 10s actually listened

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
        /** The account of each saved place. */
        val savers = mutableListOf<String>()
        /** The account of each offline lookup: each account plays its own copy (beads_adagio-aqd3). */
        val lookups = mutableListOf<String>()
        override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? = book.also { lookups += accountId }
        override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String): OfflineAudiobook? =
            episode.also { lookups += accountId }
        /** The user of each saved place (beads_adagio-y99u). */
        val saverUsers = mutableListOf<String?>()
        override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {
            savers += accountId
            saverUsers += user
            if (episodeId == null) savedPositions += libraryItemId to seconds
            else savedEpisodePositions += Triple(libraryItemId, episodeId, seconds)
        }
        /** The account each delete was asked for: only that account's download may go (beads_adagio-j7t6). */
        val deleters = mutableListOf<String>()
        override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) {
            deleters += accountId
            deletedEpisodes += showLibraryItemId to episodeId
        }
        var forgotten = 0
        override suspend fun forgetPlaces() {
            forgotten++
            savedPositions.clear()
            savedEpisodePositions.clear()
        }
    }

    /** Same three-file shape as the streaming session, but with file:// URLs. */
    private fun offlineBook(currentTime: Double = 0.0, owner: String = account.id, placeAt: Long? = null) = OfflineAudiobook(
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
        accountId = owner,
        placeAt = placeAt,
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
        assertEquals(account.id, play.source.accountId)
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
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)

        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0))).playAudiobook(account, "book1")

        val play = player.lastPlay!!
        assertEquals("file:///dl/f1.m4b", play.url) // 200s global = file 1
        assertEquals(100_000L, play.startPositionMs)
    }

    // ---- offline open: the newest place by time (parity-txt, beads_adagio-az14) ----

    private fun unreachable() {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        coEvery { api.batchUpdateProgress(any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
    }

    @Test
    fun `offline open - a newer list place beats the download's older place`() = runTest {
        unreachable()
        val list = AbsMediaProgress(currentTime = 300.0, lastUpdate = 2_000L) // heard on another device
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0, placeAt = 1_000L))).playAudiobook(account, "book1", listPlace = list)

        assertEquals("file:///dl/f2.m4b", player.lastPlay!!.url) // 300s global = file 2
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `offline open - a newer queued place beats an older list place`() = runTest {
        unreachable()
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 3_000L), account)
        val list = AbsMediaProgress(currentTime = 300.0, lastUpdate = 2_000L)
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0, placeAt = 1_000L))).playAudiobook(account, "book1", listPlace = list)

        assertEquals("file:///dl/f1.m4b", player.lastPlay!!.url) // 200s, the queued place
        assertEquals(100_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `offline open - a newer list place beats an older queued place`() = runTest {
        unreachable()
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1_000L), account)
        val list = AbsMediaProgress(currentTime = 300.0, lastUpdate = 2_000L)
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0))).playAudiobook(account, "book1", listPlace = list)

        assertEquals(50_000L, player.lastPlay!!.startPositionMs) // 300s = file 2 at 50s
        assertEquals("file:///dl/f2.m4b", player.lastPlay!!.url)
    }

    @Test
    fun `offline open - a list place with no time keeps the download's place`() = runTest {
        unreachable()
        val list = AbsMediaProgress(currentTime = 300.0, lastUpdate = null)
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0, placeAt = 1_000L))).playAudiobook(account, "book1", listPlace = list)

        assertEquals("file:///dl/f0.m4b", player.lastPlay!!.url)
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `offline open - a local place with no time still wins`() = runTest {
        unreachable()
        val list = AbsMediaProgress(currentTime = 300.0, lastUpdate = 2_000L)
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0, placeAt = null))).playAudiobook(account, "book1", listPlace = list)

        assertEquals("file:///dl/f0.m4b", player.lastPlay!!.url)
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `offline open - a finished list place keeps today's rules`() = runTest {
        unreachable()
        val list = AbsMediaProgress(currentTime = 399.0, isFinished = true, lastUpdate = 2_000L)
        coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0, placeAt = 1_000L))).playAudiobook(account, "book1", listPlace = list)

        assertEquals("file:///dl/f0.m4b", player.lastPlay!!.url)
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `offline open - a newer list place beats the download's older episode place`() = runTest {
        stubEpisodeSessions()
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        coEvery { api.batchUpdateProgress(any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        val list = AbsMediaProgress(currentTime = 1_000.0, lastUpdate = 2_000L)
        val offline = FakeOfflineSource(episode = offlineEpisode(currentTime = 300.0).copy(placeAt = 1_000L))
        coordinator(offline).playPodcastEpisode(account, "show1", "ep1", podcastContext(), listPlace = list)

        assertEquals(1_000_000L, player.lastPlay!!.startPositionMs)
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
        assertEquals(30.0, queue.pendingPosition(account, "book1")!!, 1e-9)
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

    // ---- place order (beads_adagio-utgc) -----------------------------------

    /** Places the server was sent, in the order the sends ended; the one sent at [slow] waits for [gate]. */
    private fun slowSyncAt(slow: Double, gate: CompletableDeferred<Unit>): Pair<List<Double>, List<Double>> {
        val started = mutableListOf<Double>()
        val ended = mutableListOf<Double>()
        coEvery { api.syncSession(any(), any(), any(), any()) } coAnswers {
            val place = arg<Double>(1)
            started += place
            if (place == slow) gate.await()
            ended += place
        }
        return started to ended
    }

    @Test
    fun `a seek sync waits for the pause sync still on its way, so the server ends at the new place`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val (started, ended) = slowSyncAt(10.0, gate)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused // sends 10, slowly
        c.seekTo(50.0)
        assertEquals("one at a time", listOf(10.0), started)
        gate.complete(Unit)
        assertEquals(listOf(10.0, 50.0), ended)
    }

    @Test
    fun `a newer place replaces an older one still waiting to be sent`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val (_, ended) = slowSyncAt(10.0, gate)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused
        c.seekTo(50.0)
        c.seekTo(300.0) // another file
        gate.complete(Unit)
        assertEquals(listOf(10.0, 300.0), ended)
    }

    @Test
    fun `the final sync on stop goes out after a sync still on its way`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val (_, ended) = slowSyncAt(10.0, gate)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused
        c.seekTo(300.0)
        c.stop()
        gate.complete(Unit)
        assertEquals(300.0, ended.last(), 0.0)
        coVerify(exactly = 1) { api.closeSession("sess1") }
    }

    @Test
    fun `the downloaded copy ends at the newest place even when an older write is slow`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val saved = mutableListOf<Double>()
        val offline = object : OfflineAudiobookSource {
            override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? = offlineBook()
            override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String): OfflineAudiobook? = null
            override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {
                if (seconds == 10.0) gate.await()
                saved += seconds
            }
            override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) = Unit
            override suspend fun forgetPlaces() = Unit
        }
        val c = coordinator(offline)
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused
        c.seekTo(50.0)
        gate.complete(Unit)
        assertEquals(50.0, saved.last(), 0.0)
    }

    @Test
    fun `a slow older sync never leaves its place on the server after switching to another book`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = mutableListOf<Double>() // book1's places, as the server takes them
        coEvery { api.syncSession("sess1", any(), any(), any()) } coAnswers {
            val place = arg<Double>(1)
            if (place == 20.0) gate.await()
            server += place
        }
        coEvery { api.batchUpdateProgress(any()) } coAnswers {
            firstArg<List<AbsProgressUpdate>>().filter { it.libraryItemId == "book1" }.forEach { server += it.currentTime }
        }
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // sends 20, slowly
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick() // no sync yet, but 50 is where book1 is left
        c.playAudiobook(account, "book2") // sends 50 at once
        gate.complete(Unit)
        assertEquals(50.0, server.last(), 0.0)
    }

    @Test
    fun `a place waiting behind a stuck send is in the queue file before its turn, and sent once`() = runTest {
        val gate = CompletableDeferred<Unit>()
        slowSyncAt(10.0, gate)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused // 10, stuck
        c.seekTo(50.0) // waits its turn
        val afterRestart = ABSProgressSyncQueue(File(tmp.root, "queue.json"))
        assertEquals(50.0, afterRestart.pendingPosition(account, "book1")!!, 0.0)
        gate.complete(Unit)
        assertTrue(queue.isEmpty)
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 50.0, timeListened = any(), duration = any()) }
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
    }

    @Test
    fun `a slow sync for one episode neither holds up nor drops the next episode's`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        var ep1Syncs = 0
        coEvery { api.syncSession("esess1", any(), any(), any()) } coAnswers { if (ep1Syncs++ == 0) gate.await() }
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // ep1's, stuck
        c.playPodcastEpisode(account, "show1", "ep2", podcastContext())
        nowMs = 40_000; player.positionMs = 30_000
        c.onTick()
        coVerify(exactly = 1) { api.syncSession("esess2", currentTime = 30.0, timeListened = any(), duration = 1800.0) }
        gate.complete(Unit)
        coVerify(atLeast = 1) { api.syncSession("esess1", currentTime = 20.0, timeListened = any(), duration = 1800.0) }
    }

    @Test
    fun `a failed send still queues its place when a newer one waits behind it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.syncSession(any(), any(), any(), any()) } coAnswers {
            if (arg<Double>(1) == 10.0) { gate.await(); throw IOException("offline") }
        }
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused
        c.seekTo(50.0)
        gate.complete(Unit)
        coVerify(exactly = 1) { api.syncSession("sess1", currentTime = 50.0, timeListened = any(), duration = 400.0) }
        assertNull("the newer place is on the server", queue.pendingPosition(account, "book1"))
    }

    @Test
    fun `a successful older send keeps a newer queued place whose send fails`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.syncSession(any(), any(), any(), any()) } coAnswers {
            if (arg<Double>(1) == 10.0) gate.await() else throw IOException("offline")
        }
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 10_000; player.positionMs = 10_000
        playerState.value = PlaybackState.Paused // 10, slow but it lands
        c.seekTo(50.0) // waits, then fails
        gate.complete(Unit)
        assertEquals(50.0, queue.pendingPosition(account, "book1")!!, 0.0)
    }

    // ---- place order after a switch (beads_adagio-kpl5) ---------------------

    /**
     * book1's places as the server takes them, by session sync or batch; the sync of [slow] waits for [gate]. Its
     * progress has the time of the last one: a session sync's is the server's own clock as it lands, just after
     * [nowMs]; a batch keeps the place's (beads_adagio-u5bp).
     */
    /** [lost]: the slow sync lands on the server, but its answer never comes back. */
    private fun book1Server(slow: Double, gate: CompletableDeferred<Unit>, lost: Boolean = false): List<Double> {
        val server = mutableListOf<Double>()
        var stamp: Long? = null
        coEvery { api.getProgress("book1", null) } answers {
            stamp?.let { AbsMediaProgress(currentTime = server.last(), lastUpdate = it) }
        }
        coEvery { api.syncSession(match { it != "sess2" }, any(), any(), any()) } coAnswers {
            val place = arg<Double>(1)
            if (place == slow) gate.await()
            server += place
            stamp = nowMs + 1
            if (lost && place == slow) throw AudiobookshelfApiException.Unreachable(IOException("answer lost"))
        }
        coEvery { api.batchUpdateProgress(any()) } coAnswers {
            firstArg<List<AbsProgressUpdate>>().filter { it.libraryItemId == "book1" }.forEach {
                server += it.currentTime
                stamp = it.lastUpdate
            }
        }
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        return server
    }

    @Test
    fun `back to a book whose older sync is still on its way, it resumes from where it was left`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = book1Server(20.0, gate)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // 20, slow
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick()
        c.playAudiobook(account, "book2") // 50 lands at once
        // The server took 20 after 50, but the answer is not back yet.
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session(currentTime = 20.0)
        c.playAudiobook(account, "book1")
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
        gate.complete(Unit)
        assertEquals("$server", 50.0, server.last(), 0.0)
    }

    @Test
    fun `back to a book on one account, it never resumes from another account's place in it`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.syncSession(any(), any(), any(), any()) } coAnswers { if (arg<Double>(1) == 20.0) gate.await() }
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // 20, slow
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session("sess2")
        c.playAudiobook(other, "book1") // the same book on the other account
        c.seekTo(200.0)
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session("sess3", currentTime = 20.0)
        c.playAudiobook(account, "book1") // back, while 20 is still on its way
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
        gate.complete(Unit)
    }

    @Test
    fun `a place read without a session after coming back is sent once the older sync is done`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = book1Server(20.0, gate)
        val c = coordinator(FakeOfflineSource(offlineBook()))
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // 20, slow
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick()
        c.playAudiobook(account, "book2") // 50 at once
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        c.playAudiobook(account, "book1") // back, from the download
        player.positionMs = 80_000
        playerState.value = PlaybackState.Paused // 80, queued only
        gate.complete(Unit) // 20 lands after 50
        assertEquals("$server", 80.0, server.last(), 0.0)
    }

    @Test
    fun `a place read after an older sync whose answer was lost is still sent (buy2)`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = book1Server(20.0, gate, lost = true)
        val c = coordinator(FakeOfflineSource(offlineBook()))
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // 20, slow, and its answer is lost
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick()
        c.playAudiobook(account, "book2") // 50 at once
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        c.playAudiobook(account, "book1") // back, from the download
        player.positionMs = 80_000
        playerState.value = PlaybackState.Paused // 80, queued only
        gate.complete(Unit) // 20 lands after 50, the answer doesn't come back
        assertEquals("$server", 80.0, server.last(), 0.0)
    }

    /** beads_adagio-6ix4 */
    @Test
    fun `the same book on another account still sends the first account's last place`() = runTest {
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session()
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000
        c.onTick()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(other, "book1") }
        player.positionMs = 42_000 // still heard on the first account while the other one opens
        c.onTick()
        gate.complete(Unit)
        coVerify { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
        assertEquals(42.0, c.lastKnownPlace(account, "book1", null)!!, 1e-9)
    }

    /** beads_adagio-6ix4 */
    @Test
    fun `the active item chosen on another account is not the active item`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        val allowed = player.reopensAllowed
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws AudiobookshelfApiException.TimedOut
        c.playAudiobook(account.copy(id = "acct2"), "book1")
        assertEquals(allowed, player.reopensAllowed)
    }

    /** The account edited to another user on the same server: it keeps its ID (beads_adagio-umw9). */
    private val otherUser get() = account.copy(
        type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
    )

    /** beads_adagio-umw9 */
    @Test
    fun `the active item chosen after an edit to another user is not the active item`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        val allowed = player.reopensAllowed
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws AudiobookshelfApiException.TimedOut
        c.playAudiobook(otherUser, "book1")
        assertEquals(allowed, player.reopensAllowed)
        // An address-only edit of the same user still is.
        c.playAudiobook(account.copy(type = (account.type as AccountType.Audiobookshelf).copy(host = "https://abs2.example")), "book1")
        assertEquals(allowed + 1, player.reopensAllowed)
    }

    /** beads_adagio-umw9 */
    @Test
    fun `after an edit to another user, the same book never resumes from the previous user's live place`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.syncSession(any(), any(), any(), any()) } coAnswers { if (arg<Double>(1) == 20.0) gate.await() }
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 20_000; player.positionMs = 20_000
        c.onTick() // 20, slow
        nowMs = 21_000; player.positionMs = 50_000
        c.onTick()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session("sess2", currentTime = 10.0)
        c.playAudiobook(otherUser, "book1") // the other user's own place is 10
        assertEquals(10_000L, player.lastPlay!!.startPositionMs)
        assertEquals(null, c.lastKnownPlace(otherUser, "book1", null))
        gate.complete(Unit)
    }

    /** beads_adagio-umw9 */
    @Test
    fun `the same book after an edit to another user still sends the previous user's last place`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session()
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000
        c.onTick()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(otherUser, "book1") }
        player.positionMs = 42_000 // still heard by the first user while the other one opens
        c.onTick()
        gate.complete(Unit)
        coVerify { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
    }

    // ---- beads_adagio-y99u: a download's saved place is its user's ---------

    private fun offlineAt(currentTime: Double, of: Account?) =
        offlineBook(currentTime).copy(placeUser = of?.let { placeUserOf(queue.userOf(it)) })

    private fun noSession() {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws AudiobookshelfApiException.Unreachable(IOException("no route"))
    }

    /** beads_adagio-y99u */
    @Test
    fun `after an edit to another user, a downloaded book never resumes from the previous user's saved place`() = runTest {
        noSession()
        coordinator(FakeOfflineSource(offlineAt(50.0, of = account))).playAudiobook(otherUser, "book1")
        assertEquals(0L, player.lastPlay!!.startPositionMs)
        assertNull(queue.pendingPosition(otherUser, "book1"))
    }

    /** beads_adagio-y99u */
    @Test
    fun `a downloaded book resumes from its own user's saved place, also after an address-only edit`() = runTest {
        noSession()
        val moved = account.copy(type = (account.type as AccountType.Audiobookshelf).copy(host = "https://abs2.example"))
        coordinator(FakeOfflineSource(offlineAt(50.0, of = account))).playAudiobook(moved, "book1")
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    /** beads_adagio-y99u: one saved before users were kept is the account's current user's. */
    @Test
    fun `a downloaded book's place with no user is the account's current user's`() = runTest {
        noSession()
        coordinator(FakeOfflineSource(offlineAt(50.0, of = null))).playAudiobook(otherUser, "book1")
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    /** beads_adagio-y99u */
    @Test
    fun `a downloaded place is saved as its user's, also by a session still playing after an edit to another user`() = runTest {
        noSession()
        val offline = FakeOfflineSource(offlineBook())
        val c = coordinator(offline)
        c.playAudiobook(account, "book1")
        stored0 = otherUser // the account is edited meanwhile
        player.positionMs = 30_000
        c.seekTo(30.0)
        c.stop()
        assertEquals(listOf(queue.userOf(account)), offline.saverUsers.distinct())
        c.playAudiobook(otherUser, "book1")
        player.positionMs = 40_000
        c.seekTo(40.0)
        c.stop()
        assertEquals(queue.userOf(otherUser), offline.saverUsers.last())
    }

    /** beads_adagio-y99u: the account's copy is the new user's now, and they have not played it. */
    @Test
    fun `an episode finished by the previous user is not auto-deleted once the account is another user's`() = runTest {
        for (then in listOf("next", "same episode", "stop")) {
            setUp()
            stored0 = null
            stubEpisodeSessions()
            var online = false
            coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
                if (online) episodeSession("esess2") else throw IOException("offline")
            }
            val offline = FakeOfflineSource()
            val c = coordinator(offline, fakePersistence(AppSettings(autoDeleteEpisodeAfterPlayed = true)))
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            pass(10_000)
            online = true
            stored0 = otherUser // edited to another user
            when (then) {
                "next" -> c.playPodcastEpisode(otherUser, "show1", "ep2", podcastContext())
                "same episode" -> c.playPodcastEpisode(otherUser, "show1", "ep1", podcastContext())
                "stop" -> c.stop()
            }
            assertEquals(then, emptyList<Any>(), offline.deletedEpisodes)
        }
    }

    @Test
    fun `a pause after coming back waits for the switch's last sync still on its way`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = book1Server(50.0, gate)
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session(currentTime = 50.0)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 5_000; player.positionMs = 50_000
        c.onTick()
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") } // 50 at once, slow
        c.playAudiobook(account, "book1") // back
        nowMs = 6_000; player.positionMs = 60_000
        c.onTick()
        playerState.value = PlaybackState.Paused // 60
        gate.complete(Unit)
        assertEquals("$server", 60.0, server.last(), 0.0)
    }

    @Test
    fun `a second switch away while the first one's last sync is on its way ends at the newer place`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val server = book1Server(50.0, gate)
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session(currentTime = 50.0)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        nowMs = 5_000; player.positionMs = 50_000
        c.onTick()
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") } // 50 at once, slow
        c.playAudiobook(account, "book1") // back
        nowMs = 6_000; player.positionMs = 70_000
        c.onTick()
        c.playAudiobook(account, "book2") // 70 at once
        gate.complete(Unit)
        assertEquals("$server", 70.0, server.last(), 0.0)
    }

    @Test
    fun `a book that is stopped just before it opens stays stopped`() = runTest {
        val c = coordinator()
        beforeMain = { c.stop() }
        c.playAudiobook(account, "book1", resumeOverride = 80.0)
        assertEquals(emptyList<Any>(), player.played)
        var ticks = 0
        beforeMain = { ticks++ }
        testScope.advanceTimeBy(5_000)
        assertEquals(0, ticks)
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
        assertEquals(30.0, queue.pendingPosition(account, "show1", "ep1")!!, 1e-9)
        assertNull(queue.pendingPosition(account, "show1"))

        // The batch flush body carries the episodeId through to the server.
        coEvery { api.syncSession(any(), any(), any(), any()) } returns Unit
        queue.flush(api, account)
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
            account,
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
            account,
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

    // beads_adagio-g9y: the player, and the sleep timer in it, live on Main; [scope] doesn't.
    @Test
    fun `the next episode, the end of the show and a chapter change reach the player on Main`() = runTest {
        stubEpisodeSessions()
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.onMain = true // libVLC's end event
        c.onFileEnded()
        player.onMain = false
        assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
        c.onFileEnded() // ep2 is the last one
        assertTrue(player.stopCount > 0)

        c.playAudiobook(account, "book1", resumeOverride = 80.0)
        player.positionMs = 95_000 // chapter 1
        testScope.advanceTimeBy(1_100)
        assertEquals("Chapter 1", player.lastSourceUpdate?.chapterTitle)
        assertEquals(emptyList<String>(), player.offMain)
    }

    @Test
    fun `an offline book is opened on Main too`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws IOException("no route")
        coordinator(FakeOfflineSource(episode = offlineEpisode())).playPodcastEpisode(account, "show1", "ep1", podcastContext())
        assertEquals(1, player.played.size)
        assertEquals(emptyList<String>(), player.offMain)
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
        accountId = account.id,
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
        assertEquals(listOf(account.id), offline.deleters)
    }

    // beads_adagio-j7t6: the delete is for the account that finished it, also when the next episode is on another one.
    @Test
    fun `a finished episode is deleted for the account that played it, not the next one`() = runTest {
        stubEpisodeSessions()
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        var online = false // the auto-advance to ep2 on this account fails, so the listener picks it on the other
        coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
            if (online) episodeSession("esess2") else throw IOException("offline")
        }
        val offline = FakeOfflineSource()
        val settings = AppSettings(autoDeleteEpisodeAfterPlayed = true)
        val ps = fakePersistence(settings)
        val c = coordinator(offline, ps)
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000
        playerState.value = PlaybackState.Buffering
        c.onFileEnded()
        pass(10_000)
        assertEquals(emptyList<Any>(), offline.deletedEpisodes)
        online = true
        // The delete's settings read finishes only once the next episode has started on the other account: an account
        // read after it would be the next one's.
        val settingsRead = CompletableDeferred<Unit>()
        coEvery { ps.loadSettings() } coAnswers { settingsRead.await(); settings }

        c.playPodcastEpisode(other, "show1", "ep2", podcastContext())
        settingsRead.complete(Unit)

        assertEquals(listOf("show1" to "ep1"), offline.deletedEpisodes)
        assertEquals(listOf(account.id), offline.deleters)
    }

    // beads_adagio-aqd3: the same episode next, on another account, is another download: the played one still goes.
    @Test
    fun `a finished episode is deleted when the same episode starts next on another account`() = runTest {
        stubEpisodeSessions()
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } throws IOException("offline")
        val offline = FakeOfflineSource()
        val c = coordinator(offline, fakePersistence(AppSettings(autoDeleteEpisodeAfterPlayed = true)))
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000
        playerState.value = PlaybackState.Buffering
        c.onFileEnded()
        pass(10_000)
        assertEquals(emptyList<Any>(), offline.deletedEpisodes)

        c.playPodcastEpisode(other, "show1", "ep1", podcastContext())

        assertEquals(listOf("show1" to "ep1"), offline.deletedEpisodes)
        assertEquals(listOf(account.id), offline.deleters)
    }

    @Test
    fun `a finished download is deleted once the next episode starts, not while the listener can still go back`() = runTest {
        for (then in listOf("next", "seek", "again", "another book", "stop")) {
            setUp()
            stubEpisodeSessions()
            var online = false
            coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
                if (online) episodeSession("esess2") else throw IOException("offline")
            }
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
            val offline = FakeOfflineSource()
            val c = coordinator(offline, fakePersistence(AppSettings(autoDeleteEpisodeAfterPlayed = true)))
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            pass(10_000)
            assertEquals("$then: still looking", emptyList<Any>(), offline.deletedEpisodes)
            online = true
            when (then) {
                "next" -> pass(20_000)
                "seek" -> { c.seekTo(600.0); pass(20_000); c.stop() }
                "again" -> c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
                "another book" -> c.playAudiobook(account, "book2")
                "stop" -> c.stop()
            }
            val expected = if (then == "seek" || then == "again") emptyList() else listOf("show1" to "ep1")
            assertEquals(then, expected, offline.deletedEpisodes)
        }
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

    // ---- what the sleep timer needs to know (beads_adagio-g9y) ---------------

    @Test
    fun `end of chapter is the end of the chapter being played, nothing in a gap or without chapters`() = runTest {
        val gap = listOf(AbsChapter(0, "Chapter 0", 0.0, 90.0), AbsChapter(1, "Chapter 1", 120.0, 400.0))
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session().copy(chapters = gap)
        val c = coordinator()
        assertNull(c.chapterEndAhead())
        c.playAudiobook(account, "book1", resumeOverride = 10.0)
        assertEquals(90.0, c.chapterEndAhead()!!, 0.0)
        player.positionMs = 95_000
        assertNull(c.chapterEndAhead())

        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session().copy(chapters = emptyList())
        c.playAudiobook(account, "book1")
        assertNull(c.chapterEndAhead())
    }

    @Test
    fun `opening, seeking and skipping re-target end of chapter, playing on does not`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 10.0)
        assertEquals(listOf<Double?>(90.0), player.retargets)
        c.nextChapter()
        assertEquals(260.0, player.retargets.last())
        c.seekTo(300.0) // another file
        assertEquals(400.0, player.retargets.last())
        val count = player.retargets.size
        c.seekTo(240.0)
        player.positionMs = 149_000; c.onTick()
        c.onFileEnded()
        assertEquals("the chapter goes on in the next file", count + 1, player.retargets.size)
    }

    @Test
    fun `the published source says where its file is and whether it is an episode`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 120.0)
        player.lastPlay!!.source.let {
            assertEquals(100.0, it.fileStartSeconds, 0.0)
            assertEquals(250.0, it.fileEndSeconds, 0.0)
            assertNull(it.episodeId)
        }
        stubEpisodeSessions()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        assertEquals("ep1", player.lastPlay!!.source.episodeId)
    }

    // ---- a play that is no longer wanted when its session has opened ---------

    /** What can happen to the player while a request is under way. */
    private fun supersede(how: String, c: AudiobookPlaybackCoordinator) {
        if (how == "pause") player.pause++ else if (how != "stop") player.choices++
        when (how) {
            "pause" -> playerState.value = PlaybackState.Paused
            "stop" -> c.stop()
            "player stop" -> { sourceFlow.value = null; playerState.value = PlaybackState.Idle }
            "radio" -> sourceFlow.value = PlaybackSource.Radio(TestFixtures.makeChannel())
        }
    }

    @Test
    fun `pause, stop and radio cancel the next episode, during its lookup and while its session opens`() = runTest {
        for (how in listOf("pause", "stop", "player stop", "radio")) for (during in listOf("lookup", "open")) {
            setUp()
            stubEpisodeSessions()
            val gate = CompletableDeferred<Unit>()
            if (during == "lookup") coEvery { api.getEpisodeProgress("show1", "ep2") } coAnswers { gate.await(); null }
            else coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers { gate.await(); episodeSession("esess2") }
            val c = coordinator()
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()

            supersede(how, c)
            gate.complete(Unit)

            assertEquals("$how during $during", 1, player.played.size)
            if (how != "pause") continue
            // Play goes on: the wrapper reports the end again.
            player.pause = 0
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            assertEquals("play after $how during $during", "Episode Two", player.lastPlay!!.source.bookTitle)
        }
    }

    @Test
    fun `pause, stop and radio cancel a chosen book while its session opens, and the old one keeps its progress`() = runTest {
        for (how in listOf("pause", "stop", "player stop", "radio")) {
            setUp()
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
            val c = coordinator()
            c.playAudiobook(account, "book1")
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            supersede(how, c)
            gate.complete(Unit)
            assertEquals(how, 1, player.played.size)
            coVerify { api.closeSession("sess2") }
            if (how != "pause") continue
            player.positionMs = 30_000
            c.syncNow()
            coVerify { api.syncSession("sess1", currentTime = 30.0, timeListened = any(), duration = 400.0) }
            player.pause = 0 // play: the picked one
            c.onListenerPlay()
            assertEquals("book2", player.lastPlay!!.source.libraryItemId)
        }
    }

    @Test
    fun `the last of two chosen books plays, and the old book ending in between stops neither`() = runTest {
        val gates = mapOf("book2" to CompletableDeferred<Unit>(), "book3" to CompletableDeferred())
        for ((id, gate) in gates) coEvery { api.openPlaybackSession(id, any(), any(), any()) } coAnswers { gate.await(); session("s-$id") }
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 390.0)
        for (id in gates.keys) launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, id) }
        c.onFileEnded()
        gates.getValue("book3").complete(Unit)
        gates.getValue("book2").complete(Unit)
        assertEquals(listOf("book1", "book3"), player.played.map { it.source.libraryItemId })
    }

    @Test
    fun `a session reopened for a book that is gone is not used for the next one`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.syncSession("sess1", any(), any(), any()) } throws AudiobookshelfApiException.SessionNotFound
        var opens = 0
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers {
            if (opens++ == 0) session() else { gate.await(); session("reopened") }
        }
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 20_000
        nowMs = 20_000
        c.onTick() // parked: reopening book1
        c.playAudiobook(account, "book2")
        gate.complete(Unit)

        player.positionMs = 50_000
        nowMs = 60_000
        c.onTick()
        coVerify { api.syncSession("sess2", currentTime = 50.0, timeListened = any(), duration = 400.0) }
        coVerify(exactly = 0) { api.syncSession("reopened", any(), any(), any()) }
        coVerify { api.closeSession("reopened") }
    }

    /** parity-t68.14 */
    @Test
    fun `a chosen book counts as opening until it is loaded or has failed`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session() }
        val c = coordinator()
        assertEquals(false, c.isOpening)
        val play = launch { c.playAudiobook(account, "book1") }
        runCurrent()
        assertTrue(c.isOpening)
        gate.complete(Unit)
        play.join()
        assertEquals(false, c.isOpening)
        assertEquals(account.id, player.lastPlay!!.source.accountId)
    }

    // ---- started by the app itself, such as in the car (parity-t68.14) ----

    @Test
    fun `a chosen book the listener gave up on is not opening, one that a pause holds is, for five minutes`() = runTest {
        for (how in listOf("stop", "player stop", "radio", "pause")) for (isReady in listOf(false, true)) {
            setUp()
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session() }
            val c = coordinator()
            val play = launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book1") }
            assertEquals(how, true, c.isOpening)
            assertEquals(how, false, c.isHolding)
            supersede(how, c)
            if (isReady) gate.complete(Unit)
            assertEquals("$how ready=$isReady", how == "pause", c.isHolding)
            assertEquals("$how ready=$isReady", how == "pause", c.isOpening)
            nowMs += 5 * 60_000
            assertEquals("$how ready=$isReady, later", false, c.isOpening || c.isHolding)
            play.cancel()
        }
    }

    private fun stubProgress(finished: Boolean) {
        val progress = AbsMediaProgress(currentTime = 0.0, isFinished = finished)
        coEvery { api.getItem("book1") } returns AbsLibraryItem(id = "book1", userMediaProgress = progress)
        coEvery { api.getEpisodeProgress("show1", any()) } returns progress
        coEvery { api.getItem("show1") } returns AbsLibraryItem(id = "show1")
    }

    @Test
    fun `a book started by itself continues at its place, and gives way to what the listener does`() = runTest {
        for (how in listOf("nothing", "stop", "player stop", "radio", "another book")) {
            setUp()
            stubProgress(finished = false)
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session(currentTime = 120.0) }
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
            val c = coordinator()
            var started: Boolean? = null
            launch(UnconfinedTestDispatcher(testScheduler)) { started = c.resumeUnasked(account, "book1", null) }
            assertEquals(how, true, c.isOpening)
            assertEquals("$how: no choice", false, c.isChoiceOpening())
            if (how == "another book") c.playAudiobook(account, "book2") else if (how != "nothing") supersede(how, c)
            gate.complete(Unit)
            pass(20_000)
            assertEquals(how, how == "nothing", started)
            val expected = when (how) { "nothing" -> listOf("book1"); "another book" -> listOf("book2"); else -> emptyList() }
            assertEquals(how, expected, player.played.map { it.source.libraryItemId })
            if (how == "nothing") assertEquals("120 s is 20 s into the second file", 20_000L, player.lastPlay!!.startPositionMs)
        }
    }

    /** Its caller cancels it for a pause the listener means. */
    @Test
    fun `Bluetooth giving way to the car does not hold a book started by itself`() = runTest {
        stubProgress(finished = false)
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session() }
        val c = coordinator()
        launch(UnconfinedTestDispatcher(testScheduler)) { c.resumeUnasked(account, "book1", null) }
        player.pause++
        gate.complete(Unit)
        assertEquals(1, player.played.size)
    }

    /** beads_adagio-u3ey: in a call, a Play nobody tapped (headset, lock screen, car) asks the server nothing. */
    @Test
    fun `a book started by itself in a call does not open a session`() = runTest {
        inCall = true
        val c = coordinator(FakeOfflineSource(offlineBook()))
        assertEquals(false, c.resumeUnasked(account, "book1", null))
        coVerify(exactly = 0) { api.openPlaybackSession(any(), any(), any(), any()) }
        coVerify(exactly = 0) { api.getItem(any()) }
        assertEquals(0, player.played.size)
    }

    /** beads_adagio-noqh: the in-call check before the start can't see a call that rings during the fetch. */
    @Test
    fun `a book started by itself does not start in a call that began while it was opening`() = runTest {
        for (offline in listOf(false, true)) {
            setUp()
            stubProgress(finished = false)
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers {
                gate.await()
                if (offline) throw IOException("offline") else session()
            }
            val c = coordinator(FakeOfflineSource(offlineBook()))
            var started: Boolean? = null
            launch(UnconfinedTestDispatcher(testScheduler)) { started = c.resumeUnasked(account, "book1", null) }
            inCall = true
            gate.complete(Unit)
            pass(20_000)
            assertEquals("offline=$offline", false, started)
            assertEquals("offline=$offline", 0, player.played.size)
            if (!offline) coVerify(exactly = 1) { api.closeSession(any()) }
        }
    }

    /** parity-t68.66. The server opens a finished item at 0, so its place alone doesn't tell. */
    @Test
    fun `a finished book or episode does not start over by itself, only when it is chosen`() = runTest {
        val over = mapOf<String, () -> Unit>(
            "server says so" to { stubProgress(finished = true) },
            "left at its end" to {
                coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session(currentTime = 395.0)
                coEvery { api.openPlaybackSession("show1", any(), any(), any()) } returns episodeSession("e", currentTime = 1_795.0)
            },
            "end not sent yet" to {
                coEvery { api.batchUpdateProgress(any()) } throws IOException("offline")
                queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 400.0, duration = 400.0, isFinished = true, lastUpdate = 1), account)
                queue.enqueue(AbsProgressUpdate.of("show1", "ep1", currentTime = 1_800.0, duration = 1_800.0, isFinished = true, lastUpdate = 1), account)
            },
            "offline" to { coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws IOException("offline") },
            "can't tell" to {
                coEvery { api.getItem(any()) } throws IOException("offline")
                coEvery { api.hasItem(any()) } throws IOException("offline")
                coEvery { api.getEpisodeProgress(any(), any()) } throws IOException("offline")
            },
        )
        for ((what, arrange) in over) for (episode in listOf(null, "ep1")) {
            setUp()
            stubEpisodeSessions()
            stubProgress(finished = false)
            arrange()
            val id = if (episode == null) "book1" else "show1"
            val c = coordinator(FakeOfflineSource(offlineBook(currentTime = 400.0), offlineEpisode(currentTime = 1_800.0)))
            assertEquals("$what $id", false, c.resumeUnasked(account, id, episode))
            pass(20_000)
            assertEquals("$what $id", 0, player.played.size)
            if (what == "left at its end") coVerify(exactly = 1) { api.closeSession(any()) }

            if (episode == null) c.playAudiobook(account, id) else c.playPodcastEpisode(account, id, episode)
            assertEquals("$what $id, chosen", listOf(0L), player.played.map { it.startPositionMs })
        }
    }

    @Test
    fun `music going on or ending by itself, or a late station, does not cancel a chosen book`() = runTest {
        val changes = mapOf<String, () -> Unit>(
            "next track" to { sourceFlow.value = PlaybackSource.Library(TestFixtures.makeTracks(2), 1) },
            "last track" to { sourceFlow.value = null; playerState.value = PlaybackState.Idle },
            "late station" to { sourceFlow.value = PlaybackSource.Radio(TestFixtures.makeChannel()) },
        )
        for ((what, change) in changes) {
            setUp()
            sourceFlow.value = PlaybackSource.Library(TestFixtures.makeTracks(2), 0)
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session() }
            val c = coordinator()
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book1") }
            change()
            gate.complete(Unit)
            assertEquals(what, 1, player.played.size)
        }
    }

    @Test
    fun `play does not cancel the book that is being opened, with or without a pause before`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
        supersede("pause", c)
        player.pause = 0 // and play
        c.onListenerPlay()
        playerState.value = PlaybackState.Buffering
        c.onFileEnded()
        gate.complete(Unit)
        pass(20_000)
        assertEquals(listOf("show1", "book2"), player.played.map { it.source.libraryItemId })
    }

    @Test
    fun `a book whose session opened during a pause is what play opens, also at the old item's end`() = runTest {
        for (atEnd in listOf(false, true)) {
            setUp()
            stubEpisodeSessions()
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
            val c = coordinator()
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            supersede("pause", c)
            gate.complete(Unit)
            pass(20_000)
            assertEquals("paused", 1, player.played.size)
            player.pause = 0
            if (atEnd) c.onFileEnded()
            c.onListenerPlay()
            pass(20_000)
            assertEquals("at the end: $atEnd", listOf("show1", "book2"), player.played.map { it.source.libraryItemId })
        }
    }

    @Test
    fun `a sync that fails after a switch does not queue the old book with the new one's length`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var syncs = 0
        coEvery { api.syncSession("sess1", any(), any(), any()) } coAnswers {
            if (syncs++ == 0) gate.await()
            throw IOException("gone")
        }
        coEvery { api.batchUpdateProgress(any()) } throws IOException("gone")
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns
            session("sess2").copy(audioTracks = listOf(track(0, 0.0, 40.0)), chapters = emptyList())
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 50_000
        nowMs = 20_000
        c.onTick() // parked
        c.playAudiobook(account, "book2")
        nowMs = 30_000
        gate.complete(Unit)
        val queued = queue.snapshot().single { it.libraryItemId == "book1" }
        assertEquals(50.0, queued.currentTime, 0.0)
        assertEquals(400.0, queued.duration, 0.0)
        assertFalse(queued.isFinished)
    }

    @Test
    fun `a position read for one book never reaches the next, however late its sync runs`() = runTest {
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        val later = TestCoroutineScheduler()
        val c = coordinator(scope = CoroutineScope(StandardTestDispatcher(later)))
        c.playAudiobook(account, "book1")
        player.positionMs = 50_000
        nowMs = 20_000
        c.onTick()
        c.playAudiobook(account, "book2")
        later.runCurrent()
        coVerify(exactly = 0) { api.syncSession("sess2", currentTime = 50.0, timeListened = any(), duration = any()) }
        coVerify { api.syncSession("sess1", currentTime = 50.0, timeListened = any(), duration = 400.0) }
    }

    @Test
    fun `the first book's last place is sent when the next one starts, not only when it is chosen`() = runTest {
        for (closedByServer in listOf(false, true)) {
            setUp()
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
            val c = coordinator()
            c.playAudiobook(account, "book1")
            player.positionMs = 30_000
            c.onTick()
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            coVerify { api.syncSession("sess1", currentTime = 30.0, timeListened = any(), duration = 400.0) }
            coVerify { api.closeSession("sess1") }

            player.positionMs = 42_000 // still heard while book2 opens
            c.onTick()
            if (closedByServer) coEvery { api.syncSession("sess1", any(), any(), any()) } throws AudiobookshelfApiException.SessionNotFound
            gate.complete(Unit)
            if (closedByServer) {
                coVerify { api.batchUpdateProgress(match { it.single().libraryItemId == "book1" && it.single().currentTime == 42.0 }) }
                assertTrue(queue.isEmpty)
            } else {
                coVerify { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
            }
            assertEquals("book2", player.lastPlay!!.source.libraryItemId)
        }
    }

    @Test
    fun `an old book that did not move is sent and closed once`() = runTest {
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.playAudiobook(account, "book2")
        coVerify(exactly = 1) { api.syncSession("sess1", any(), any(), any()) }
        coVerify(exactly = 1) { api.closeSession("sess1") }
    }

    // ---- the next episode can't be opened -----------------------------------

    /** Time goes by, on the clock too. */
    private fun pass(ms: Long) = repeat((ms / 1_000).toInt()) {
        nowMs += 1_000
        testScope.advanceTimeBy(1_000)
    }

    /** Plays ep1 to its end with ep2 failing to open until [works] says so. */
    private suspend fun endWithoutNext(works: () -> Boolean): AudiobookPlaybackCoordinator {
        stubEpisodeSessions()
        coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
            if (works()) episodeSession("esess2") else throw IOException("offline")
        }
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        player.positionMs = 1_800_000
        playerState.value = PlaybackState.Buffering
        c.onFileEnded()
        assertEquals(1, player.played.size)
        return c
    }

    @Test
    fun `an episode that can't be opened is tried again by itself`() = runTest {
        var online = false
        endWithoutNext { online }
        pass(60_000)
        assertEquals(1, player.played.size)
        online = true
        pass(16_000)
        assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
        assertNull(player.gaveUp)
    }

    @Test
    fun `one play tries it again at once`() = runTest {
        var online = false
        val c = endWithoutNext { online }
        online = true
        c.onFileEnded() // what the player's play does here
        assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
        pass(60_000)
        assertEquals("once", 2, player.played.size)
    }

    @Test
    fun `nothing is tried again after a pause or stop`() = runTest {
        for (how in listOf("pause", "stop", "player stop")) {
            setUp()
            var online = false
            val c = endWithoutNext { online }
            supersede(how, c)
            online = true
            pass(60_000)
            assertEquals(how, 1, player.played.size)
        }
    }

    @Test
    fun `after five minutes it gives up and says so, and nothing starts until play`() = runTest {
        var online = false
        val c = endWithoutNext { online }
        pass(5 * 60_000 + 20_000)
        assertEquals("Couldn't open the next item", player.gaveUp)
        coVerify(atMost = 25) { api.openPlaybackSession("show1", "ep2", any(), any()) }
        assertTrue(player.offMain.toString(), player.offMain.isEmpty())
        online = true
        pass(60_000)
        assertEquals(1, player.played.size)
        c.onFileEnded()
        assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
    }

    @Test
    fun `in offline mode a next episode that isn't downloaded or is incomplete stops at once and says why`() = runTest {
        val incomplete = offlineEpisode().copy(timeline = AudiobookTimeline(emptyList(), emptyList()))
        for ((next, why) in listOf(
            null to "This episode isn't downloaded for offline listening.",
            incomplete to "This download is incomplete.",
        )) {
            setUp()
            stubEpisodeSessions()
            val looked = mutableListOf<String>()
            val offline = object : OfflineAudiobookSource {
                override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? = null
                override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String) =
                    next.also { looked += episodeId }
                override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {}
                override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) {}
                override suspend fun forgetPlaces() {}
            }
            val ps = fakePersistence(AppSettings())
            val c = coordinator(offline, ps)
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext()) // streamed: a download ends without a next
            (ps.settings as MutableStateFlow<AppSettings>).value = AppSettings(offlineMode = true)
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            assertEquals(why, player.gaveUp) // at once, in iOS's words
            pass(60_000)
            assertEquals("$why: never tried again", listOf("ep2"), looked)
            coVerify(exactly = 0) { api.openPlaybackSession("show1", "ep2", any(), any()) }
            assertEquals(why, 1, player.played.size)
            assertEquals(why, 1800.0, c.lastKnownPlace(account, "show1", "ep1")!!, 1e-9)
        }
    }

    // parity-nv3 / beads_adagio-99xy: a downloaded episode moves on, as iOS does.
    @Test
    fun `a downloaded episode moves on to the next one, offline and when the server fails`() = runTest {
        val ep2Copy = offlineEpisode().copy(
            title = "Episode Two",
            timeline = AudiobookTimeline(listOf(AbsAudioTrack(0, 0.0, 1800.0, null, "file:///dl/ep2.m4b")), emptyList()),
        )
        for (offlineMode in listOf(true, false)) {
            setUp()
            stubEpisodeSessions()
            if (!offlineMode) coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws IOException("no route")
            val offline = DownloadedEpisodes(mapOf("ep1" to offlineEpisode(), "ep2" to ep2Copy))
            val c = coordinator(offline, fakePersistence(AppSettings(offlineMode = offlineMode)))
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            assertEquals("file:///dl/ep1.m4b", player.lastPlay!!.url)
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            assertEquals("offline=$offlineMode", "file:///dl/ep2.m4b", player.lastPlay!!.url)
            assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
            assertNull(player.gaveUp)
            assertEquals(1800.0, c.lastKnownPlace(account, "show1", "ep1")!!, 1e-9) // the finished one keeps its end
        }
    }

    @Test
    fun `from a download, a next episode that isn't downloaded stops at once offline and is tried again otherwise`() = runTest {
        for (offlineMode in listOf(true, false)) {
            setUp()
            stubEpisodeSessions()
            coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws IOException("no route")
            val c = coordinator(
                DownloadedEpisodes(mapOf("ep1" to offlineEpisode())),
                fakePersistence(AppSettings(offlineMode = offlineMode)),
            )
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            if (offlineMode) {
                assertEquals("This episode isn't downloaded for offline listening.", player.gaveUp)
            } else {
                assertNull(player.gaveUp)
                pass(60_000)
                coVerify(atLeast = 2) { api.openPlaybackSession("show1", "ep2", any(), any()) } // the 5-minute retry
            }
            assertEquals(1, player.played.size)
            assertEquals(1800.0, c.lastKnownPlace(account, "show1", "ep1")!!, 1e-9)
        }
    }

    /** Complete downloads of these episodes only. */
    private class DownloadedEpisodes(private val copies: Map<String, OfflineAudiobook>) : OfflineAudiobookSource {
        override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? = null
        override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String) = copies[episodeId]
        override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {}
        override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) {}
        override suspend fun forgetPlaces() {}
    }

    @Test
    fun `asleep during a try, the phone does not start the next episode hours later`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers { gate.await(); episodeSession("esess2") }
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        c.onFileEnded()
        nowMs += 3 * 3_600_000
        gate.complete(Unit)
        pass(60_000)
        assertEquals(1, player.played.size)
        assertEquals("Couldn't open the next item", player.gaveUp)
    }

    @Test
    fun `a book chosen as an episode ends is what is tried again, never the show's next episode`() = runTest {
        for (chosen in listOf("before the end", "after it")) for (how in listOf("by itself", "play")) {
            setUp()
            stubEpisodeSessions()
            var online = false
            coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
                if (chosen == "after it" && !online) throw IOException("offline") else episodeSession("esess2")
            }
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers {
                gate.await()
                if (online) session("sess2") else throw IOException("offline")
            }
            val c = coordinator()
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            fun end() {
                player.positionMs = 1_800_000
                playerState.value = PlaybackState.Buffering
                c.onFileEnded()
            }
            if (chosen == "after it") end()
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            if (chosen == "before the end") end()
            gate.complete(Unit)
            pass(20_000)
            assertEquals("$chosen, $how", 1, player.played.size)
            online = true
            if (how == "play") {
                c.onFileEnded()
            } else pass(16_000)
            assertEquals("$chosen, $how", listOf("show1", "book2"), player.played.map { it.source.libraryItemId })
            pass(60_000)
            assertEquals("$chosen, $how: once", 2, player.played.size)
        }
    }

    // beads_adagio-6k9a: the listener's own choice stops at once offline, as the next episode does (u6pd).
    @Test
    fun `in offline mode a book chosen at the end that isn't downloaded or is incomplete stops at once and says why`() = runTest {
        val incomplete = offlineBook().copy(libraryItemId = "book2", timeline = AudiobookTimeline(emptyList(), emptyList()))
        for ((copy, why) in listOf(
            null to "This audiobook isn't downloaded for offline listening.",
            incomplete to "This download is incomplete.",
        )) for (chosen in listOf("after the end", "before the end", "held over the end")) {
            setUp()
            stubEpisodeSessions()
            val gate = CompletableDeferred<Unit>()
            if (chosen == "after the end") gate.complete(Unit)
            var looked = 0
            val offline = object : OfflineAudiobookSource {
                override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? {
                    looked++
                    gate.await()
                    return copy
                }
                override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String): OfflineAudiobook? = null
                override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {}
                override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) {}
                override suspend fun forgetPlaces() {}
            }
            val ps = fakePersistence(AppSettings())
            val c = coordinator(offline, ps)
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            (ps.settings as MutableStateFlow<AppSettings>).value = AppSettings(offlineMode = true)
            fun end() {
                player.positionMs = 1_800_000
                playerState.value = PlaybackState.Buffering
                c.onFileEnded()
            }
            if (chosen == "after the end") {
                end()
                player.gaveUp = null // the next episode's own, see the u6pd test
            }
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            if (chosen == "held over the end") {
                player.pause++
                playerState.value = PlaybackState.Paused
                gate.complete(Unit) // fails while paused: held
            }
            if (chosen != "after the end") end()
            gate.complete(Unit)
            val case = "$why, $chosen"
            assertEquals(case, why, player.gaveUp) // at once, in iOS's words
            pass(60_000)
            assertTrue("$case: never tried again, looked $looked", looked <= 2)
            coVerify(exactly = 0) { api.openPlaybackSession("book2", any(), any(), any()) }
            assertEquals(case, 1, player.played.size)
            assertEquals(case, 1800.0, c.lastKnownPlace(account, "show1", "ep1")!!, 1e-9)
        }
    }

    @Test
    fun `the place a stream was cut off at is sent, and is not the end`() = runTest {
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 50_000
        playerState.value = PlaybackState.Error("cut")
        coVerify { api.syncSession("sess1", currentTime = 50.0, timeListened = any(), duration = 400.0) }
        assertEquals("book1", c.nowPlaying.value?.libraryItemId)
    }

    @Test
    fun `an item left at its end starts over, downloaded or streamed`() = runTest {
        for ((resumeAt, start) in listOf(400.0 to 0.0, 391.0 to 0.0, 389.0 to 389.0)) {
            setUp()
            coordinator(offlineBooks = FakeOfflineSource(book = offlineBook(currentTime = resumeAt))).also {
                coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws IOException("offline")
                it.playAudiobook(account, "book1")
                assertEquals("downloaded, from $resumeAt", start, it.globalPositionSeconds(), 0.5)
            }
            setUp()
            coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session().copy(currentTime = resumeAt)
            coordinator().also {
                it.playAudiobook(account, "book1")
                assertEquals("streamed, from $resumeAt", start, it.globalPositionSeconds(), 0.5)
            }
        }
        setUp()
        val c = coordinator()
        c.playAudiobook(account, "book1", resumeOverride = 395.0)
        assertEquals("a chosen place", 395.0, c.globalPositionSeconds(), 0.5)
    }

    @Test
    fun `an end while a book opened does not end that book when another one fails to open`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        coEvery { api.openPlaybackSession("book3", any(), any(), any()) } throws IOException("offline")
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
        c.onFileEnded()
        gate.complete(Unit)
        val played = player.played.size
        c.playAudiobook(account, "book3")
        assertEquals("book2", player.lastPlay!!.source.libraryItemId)
        assertEquals(played, player.played.size)
        assertEquals("book2", c.nowPlaying.value?.libraryItemId)
    }

    @Test
    fun `a seek while the next episode is looked for cancels it`() = runTest {
        for (during in listOf("between tries", "opening")) {
            setUp()
            stubEpisodeSessions()
            val gate = CompletableDeferred<Unit>()
            var tries = 0
            coEvery { api.openPlaybackSession("show1", "ep2", any(), any()) } coAnswers {
                if (during == "between tries" && tries++ == 0) throw IOException("offline")
                gate.await()
                episodeSession("esess2")
            }
            val c = coordinator()
            c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
            player.positionMs = 1_800_000
            playerState.value = PlaybackState.Buffering
            c.onFileEnded()
            c.seekTo(600.0)
            playerState.value = PlaybackState.Playing
            gate.complete(Unit)
            pass(60_000)
            assertEquals(during, 1, player.played.size)
            assertNull(player.gaveUp)
            assertEquals(600.0, c.globalPositionSeconds(), 0.0)
        }
    }

    @Test
    fun `each try signs in with the newest tokens, and a refused old one never signs out`() = runTest {
        endWithoutNext { false }
        val first = opens.size
        opens.last().second(AudiobookshelfAuth.Tokens("at2", "rt2")) // refreshed, then the try failed
        pass(3_000)
        assertEquals(AudiobookshelfAuth.Tokens("at2", "rt2"), opens[first].first)
        opens.last().second(AudiobookshelfAuth.Tokens("at3", "rt3"))
        opens.last().second(AudiobookshelfAuth.Tokens("at4", "rt4"))
        pass(5_000)
        assertEquals(AudiobookshelfAuth.Tokens("at4", "rt4"), opens.last().first)

        // The library refreshed them meanwhile.
        val type = account.type as AccountType.Audiobookshelf
        stored0 = account.copy(type = type.copy(accessToken = "at9", refreshToken = "rt9"))
        pass(9_000)
        assertEquals(AudiobookshelfAuth.Tokens("at9", "rt9"), opens.last().first)
        opens.last().second(AudiobookshelfAuth.Tokens("at10", "rt10"))
        assertEquals("the sign-in it was refreshed from", "rt9", storedFor)

        // Another server under the same account is not this book's.
        stored0 = account.copy(type = type.copy(host = "https://other.example", accessToken = "x", refreshToken = "y"))
        pass(16_000)
        assertFalse(opens.last().first == AudiobookshelfAuth.Tokens("x", "y"))

        opens.last().second(null)
        assertFalse("signed out", null in stored)
    }

    @Test
    fun `a place the server has taken is never followed by an older queued one`() = runTest {
        var offline = true
        val parked = CompletableDeferred<Unit>()
        coEvery { api.syncSession("sess1", any(), any(), any()) } coAnswers {
            if (secondArg<Double>() == 30.0) { parked.await(); throw IOException("late") }
            if (offline) throw IOException("offline")
        }
        coEvery { api.batchUpdateProgress(any()) } throws IOException("offline")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        fun listenTo(seconds: Long) {
            player.positionMs = seconds * 1_000
            nowMs = seconds * 1_000
            c.onTick()
        }
        listenTo(25)
        assertEquals(25.0, queue.snapshot().single().currentTime, 0.0)
        nowMs = 30_000
        player.positionMs = 30_000
        launch(UnconfinedTestDispatcher(testScheduler)) { c.syncNow() } // hangs
        offline = false
        listenTo(50)
        coVerify(exactly = 0) { api.syncSession("sess1", currentTime = 50.0, timeListened = any(), duration = any()) } // its turn comes after 30
        nowMs = 60_000
        parked.complete(Unit)
        assertTrue("failed late: ${queue.snapshot()}", queue.isEmpty)
        offline = true
        listenTo(80)
        assertEquals("newer", 80.0, queue.snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `opening a book on one account doesn't send another account's place, opening one on that account does`() = runTest {
        coEvery { api.syncSession("sess1", any(), any(), any()) } throws IOException("offline")
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("sess2")
        coEvery { api.openPlaybackSession("book3", any(), any(), any()) } returns session("sess3")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 30_000
        c.onTick()

        c.stop()
        c.playAudiobook(account.copy(id = "acct2"), "book2")
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }

        c.playAudiobook(account, "book3")
        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.single().currentTime == 30.0 }) }
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `a book held by a pause starts with play, also over a buffered station, and never later`() = runTest {
        for (wait in listOf(0L, 4 * 60_000L, 6 * 60_000L)) {
            setUp()
            sourceFlow.value = PlaybackSource.Radio(TestFixtures.makeChannel())
            val gate = CompletableDeferred<Unit>()
            coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
            val c = coordinator()
            launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
            player.pause++
            playerState.value = PlaybackState.Paused
            gate.complete(Unit)
            pass(wait)
            assertEquals("paused", 0, player.played.size)
            player.pause = 0
            playerState.value = PlaybackState.CatchingUp
            c.onListenerPlay()
            assertEquals("after $wait ms", if (wait < 5 * 60_000) 1 else 0, player.played.size)
            val played = player.played.size
            pass(60_000)
            playerState.value = PlaybackState.Playing // live again
            assertEquals("later", played, player.played.size)
        }
    }

    @Test
    fun `an expired pick does not follow the old item either`() = runTest {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        val c = coordinator()
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
        supersede("pause", c)
        gate.complete(Unit)
        pass(6 * 60_000)
        player.pause = 0
        c.onFileEnded()
        c.onListenerPlay()
        assertEquals("Episode Two", player.lastPlay!!.source.bookTitle)
    }

    @Test
    fun `play while the session opened during a pause is being closed still starts the book`() = runTest {
        val closing = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } coAnswers { gate.await(); session("sess2") }
        coEvery { api.closeSession("sess2") } coAnswers { closing.await() }
        val c = coordinator()
        c.playAudiobook(account, "book1")
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
        supersede("pause", c)
        gate.complete(Unit)
        player.pause = 0
        c.onListenerPlay()
        playerState.value = PlaybackState.Playing
        assertEquals(listOf("book1", "book2"), player.played.map { it.source.libraryItemId })
        closing.complete(Unit)
        pass(10_000)
        assertEquals("once", 2, player.played.size)
    }

    @Test
    fun `places are kept and sent after the phone's clock was set back`() = runTest {
        var offline = false
        coEvery { api.syncSession("sess1", any(), any(), any()) } coAnswers { if (offline) throw IOException("offline") }
        coEvery { api.batchUpdateProgress(any()) } throws IOException("offline")
        val c = coordinator()
        nowMs = 3_600_000
        c.playAudiobook(account, "book1")
        player.positionMs = 25_000
        c.syncNow()
        offline = true
        nowMs = 1_000
        player.positionMs = 30_000
        c.onTick()
        assertEquals("the server has an older one", 30.0, queue.snapshot().single().currentTime, 0.0)
        nowMs = 500
        player.positionMs = 40_000
        c.syncNow()
        assertEquals("an older one was queued", 40.0, queue.snapshot().single().currentTime, 0.0)
        assertEquals(500L, queue.snapshot().single().lastUpdate)

        queue = ABSProgressSyncQueue(File(tmp.root, "queue.json")) // the app was started again
        nowMs = 100
        val again = coordinator()
        again.playAudiobook(account, "book1")
        player.positionMs = 60_000
        again.syncNow()
        assertEquals("queued before the start", 60.0, queue.snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `a long book cut off minutes before its end is not queued as finished`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns
            session().copy(audioTracks = listOf(track(0, 0.0, 36_000.0)), chapters = emptyList(), duration = 36_000.0)
        coEvery { api.syncSession("sess1", any(), any(), any()) } throws IOException("offline")
        val c = coordinator()
        c.playAudiobook(account, "book1")
        player.positionMs = 35_700_000
        playerState.value = PlaybackState.Error("cut")
        assertEquals(35_700.0, queue.snapshot().single().currentTime, 0.0)
        assertFalse(queue.snapshot().single().isFinished)
        player.positionMs = 35_995_000
        c.syncNow()
        assertTrue("within 10 s", queue.snapshot().single().isFinished)
    }

    @Test
    fun `only the active item chosen again, before its end, may still resume by itself`() = runTest {
        val c = coordinator()
        val context = PodcastPlaybackContext("show", "Show", emptyList(), PodcastEpisodeOrder.NEWEST_FIRST)
        fun counts() = player.reopensAllowed to player.reopensCancelled
        c.playPodcastEpisode(account, "show", "e1", context, resumeOverride = 300.0) // in its last file
        assertEquals("the first", 0 to 1, counts())
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws AudiobookshelfApiException.TimedOut

        c.playPodcastEpisode(account, "show", "e1", context)
        assertEquals("again", 1 to 1, counts())
        c.playPodcastEpisode(account, "show", "e2", context)
        assertEquals("another episode", 1 to 2, counts())
        c.playAudiobook(account, "show")
        assertEquals("another item", 1 to 3, counts())

        val chosen = CompletableDeferred<AbsPlaybackSession>()
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } coAnswers { chosen.await() }
        testScope.launch { c.playPodcastEpisode(account, "show", "e1", context) }
        assertEquals("again", 2 to 3, counts())
        c.onFileEnded() // the episode being opened comes next, so this one stays active
        testScope.launch { c.playPodcastEpisode(account, "show", "e1", context) }
        assertEquals("after its end", 2 to 4, counts())
        c.stop()
    }

    // ---- a choice outlives its screen (beads_adagio-5bmp) and says when it can't open (beads_adagio-hd3) ----

    /** The way a screen chooses: through the launcher, from a scope that ends when the screen closes. */
    private fun chooseOnScreenThenLeave(choose: suspend () -> Unit) = runTest {
        val screen = CoroutineScope(Job() + UnconfinedTestDispatcher(testScheduler))
        screen.launch { choose() }
        screen.cancel() // back, before the book has opened
    }

    @Test
    fun `a book chosen on a screen that is then left still starts`() {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session() }
        val launcher = AudiobookshelfModule.provideAudiobookPlaybackLauncher(coordinator())
        chooseOnScreenThenLeave { launcher.play(account, "book1", null, null) }
        gate.complete(Unit)
        assertEquals("book1", player.lastPlay?.source?.libraryItemId)
    }

    @Test
    fun `an episode chosen on a screen that is then left still starts`() {
        stubEpisodeSessions()
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } coAnswers { gate.await(); episodeSession("esess1") }
        val launcher = AudiobookshelfModule.providePodcastPlaybackLauncher(coordinator())
        chooseOnScreenThenLeave { launcher.play(account, "show1", "ep1", podcastContext(), null) }
        gate.complete(Unit)
        assertEquals("Episode One", player.lastPlay?.source?.bookTitle)
    }

    @Test
    fun `of two books chosen through the launcher, the second plays even when the first opens later`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); session("s1") }
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("s2")
        val launcher = AudiobookshelfModule.provideAudiobookPlaybackLauncher(coordinator())
        launch(UnconfinedTestDispatcher(testScheduler)) { launcher.play(account, "book1", null, null) }
        launch(UnconfinedTestDispatcher(testScheduler)) { launcher.play(account, "book2", null, null) }
        gate.complete(Unit)
        assertEquals(listOf("book2"), player.played.map { it.source.libraryItemId })
    }

    /** What the app shows about the choices [play] makes on [c]. */
    private fun TestScope.shownWhile(c: AudiobookPlaybackCoordinator, play: suspend () -> Unit): List<String> {
        val shown = mutableListOf<String>()
        val watch = launch(UnconfinedTestDispatcher(testScheduler)) { c.openFailures.collect { shown += it } }
        launch(UnconfinedTestDispatcher(testScheduler)) { play() }
        watch.cancel()
        return shown
    }

    @Test
    fun `a chosen book the server won't open says why`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws AudiobookshelfApiException.ServerError(500)
        val c = coordinator()
        assertEquals(listOf("Server error (HTTP 500)."), shownWhile(c) { c.playAudiobook(account, "book1") })
        assertNull(player.lastPlay)
    }

    @Test
    fun `a chosen book that can't be reached says so`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws IOException("no route")
        val c = coordinator()
        assertEquals(listOf("Network error: The request failed."), shownWhile(c) { c.playAudiobook(account, "book1") })
    }

    @Test
    fun `a chosen book or episode with nothing to play says so`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } returns session().copy(audioTracks = emptyList())
        coEvery { api.openPlaybackSession("show1", "ep1", any(), any()) } returns episodeSession("e").copy(audioTracks = emptyList())
        val c = coordinator()
        assertEquals(listOf("This audiobook has no playable files."), shownWhile(c) { c.playAudiobook(account, "book1") })
        assertEquals(listOf("This episode has no playable audio."), shownWhile(c) { c.playPodcastEpisode(account, "show1", "ep1", podcastContext()) })
    }

    @Test
    fun `in offline mode a chosen book or episode that isn't downloaded says so`() = runTest {
        val c = coordinator(persistenceService = fakePersistence(AppSettings(offlineMode = true)))
        assertEquals(listOf("This audiobook isn't downloaded for offline listening."), shownWhile(c) { c.playAudiobook(account, "book1") })
        assertEquals(
            listOf("This episode isn't downloaded for offline listening."),
            shownWhile(c) { c.playPodcastEpisode(account, "show1", "ep1", podcastContext()) },
        )
    }

    @Test
    fun `a book that fails after another was chosen says nothing`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } coAnswers { gate.await(); throw IOException("late") }
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session("s2")
        val c = coordinator()
        val shown = shownWhile(c) {
            coroutineScope {
                launch { c.playAudiobook(account, "book1") }
                launch { c.playAudiobook(account, "book2") }
                gate.complete(Unit)
            }
        }
        assertEquals(emptyList<String>(), shown)
        assertEquals("book2", player.lastPlay?.source?.libraryItemId)
    }

    @Test
    fun `a chosen book whose open path throws neither crashes the app nor stays silent`() = runTest {
        val crashes = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> crashes += e })
        every { api.auth } throws IllegalStateException("broken") // anything on the open path, e.g. a database error
        val c = coordinator(scope = scope)
        val launcher = AudiobookshelfModule.provideAudiobookPlaybackLauncher(c)
        assertEquals(listOf("Unexpected error (IllegalStateException)"), shownWhile(c) { launcher.play(account, "book1", null, null) })
        assertEquals(emptyList<Throwable>(), crashes)
        assertFalse(c.isOpening)
        scope.cancel()
    }

    // ---- beads_adagio-7ro9 -------------------------------------------------

    @Test
    fun `idle and music taking the player end the book on Main only`() = runTest {
        val waiting = ArrayDeque<Runnable>()
        val queuedMain = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        }
        fun runMain() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        val c = coordinator(mainDispatcher = queuedMain)
        val ends = listOf<() -> Unit>(
            { playerState.value = PlaybackState.Idle },
            { sourceFlow.value = PlaybackSource.Library(listOf(TestFixtures.makeTrack()), 0) },
        )
        for (end in ends) {
            playerState.value = PlaybackState.Playing
            testScope.launch { c.playAudiobook(account, "book1") }
            runMain()
            assertTrue(c.nowPlaying.value != null)
            end()
            assertTrue("changed off Main", c.nowPlaying.value != null)
            runMain()
            assertNull(c.nowPlaying.value)
        }
    }

    @Test
    fun `an older place never replaces a newer one the app keeps for a book`() = runTest {
        val c = coordinator()
        val older = queue.nextReadOrder()
        val newer = queue.nextReadOrder()
        c.rememberPlace(account, "book1", null, 50.0, newer)
        c.rememberPlace(account, "book1", null, 20.0, older)
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = null)
        c.playAudiobook(account, "book1")
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    @Test
    fun `a download's saved place is only for the account it belongs to`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        val offline = FakeOfflineSource(offlineBook(currentTime = 50.0)) // account's
        val c = coordinator(offline)
        c.playAudiobook(other, "book1")
        assertEquals(0L, player.lastPlay!!.startPositionMs)
        c.stop()
        assertEquals("acct2", offline.savers.last()) // the download keeps it only when it is acct2's
        c.playAudiobook(account, "book1")
        assertEquals(50_000L, player.lastPlay!!.startPositionMs)
    }

    // beads_adagio-aqd3: offline, each account looks up its own copy, of a book or an episode.
    @Test
    fun `offline playback looks up the playing account's own copy`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        val offline = FakeOfflineSource(offlineBook(), offlineEpisode())
        val c = coordinator(offline)
        c.playAudiobook(other, "book1")
        c.playPodcastEpisode(account, "show1", "ep1", podcastContext())
        c.playPodcastEpisode(other, "show1", "ep1", podcastContext())
        assertEquals(listOf("acct2", account.id, "acct2"), offline.lookups)
    }

    // beads_adagio-cmk6 note 2: another account playing the owner's complete download keeps its own place.
    @Test
    fun `a second account playing another account's download sends its place to its own queue`() = runTest {
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws
            AudiobookshelfApiException.Unreachable(IOException("no route"))
        val other = account.copy(
            id = "acct2",
            type = AccountType.Audiobookshelf(host = "https://abs.example", username = "u2", accessToken = "at2", refreshToken = "rt2"),
        )
        val c = coordinator(FakeOfflineSource(offlineBook(currentTime = 50.0))) // account's download
        c.playAudiobook(other, "book1")
        player.positionMs = 30_000
        c.seekTo(30.0)
        c.stop()
        assertEquals(30.0, queue.pendingPosition(other, "book1")!!, 1e-9)
        assertNull(queue.pendingPosition(account, "book1"))
    }

    // ---- beads_adagio-7xku -------------------------------------------------

    @Test
    fun `a tick's sync still waiting for Main never replaces the place the stop kept`() = runTest {
        val waiting = ArrayDeque<Runnable>()
        val queuedMain = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        }
        fun runMain() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        val server = mutableListOf<Double>()
        coEvery { api.syncSession("sess1", any(), any(), any()) } answers { server += arg<Double>(1) }
        val c = coordinator(mainDispatcher = queuedMain)
        testScope.launch { c.playAudiobook(account, "book1") }
        runMain()
        nowMs = 20_000; player.positionMs = 30_000
        c.onTick() // its sync waits for Main
        player.positionMs = 40_000
        c.onTick() // so does this one: Main hasn't reset the throttle yet
        c.stop() // ends at 40
        runMain()
        assertEquals(listOf(40.0), server)
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = null)
        testScope.launch { c.playAudiobook(account, "book1") }
        runMain()
        assertEquals(40_000L, player.lastPlay!!.startPositionMs)
    }

    // ---- beads_adagio-wrmk -------------------------------------------------

    @Test
    fun `a tick's place that reaches Main after the pause's newer one changes neither the server nor the kept place`() = runTest {
        val waiting = ArrayDeque<Runnable>()
        val queuedMain = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        }
        fun runMain() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        val server = mutableListOf<Double>()
        val listened = mutableListOf<Double>()
        coEvery { api.syncSession("sess1", any(), any(), any()) } answers { server += arg<Double>(1); listened += arg<Double>(2) }
        val c = coordinator(mainDispatcher = queuedMain)
        testScope.launch { c.playAudiobook(account, "book1") }
        runMain()
        nowMs = 20_000; player.positionMs = 30_000
        c.onTick() // reads 30; its sync waits for Main
        val tick = waiting.single().also { waiting.clear() }
        player.positionMs = 40_000
        playerState.value = PlaybackState.Paused // its sync reads 40 and gets Main first
        runMain()
        assertEquals(listOf(40.0), server)
        tick.run() // the same book still plays: only the read order tells 30 is older
        runMain()
        assertEquals(listOf(40.0), server)
        assertEquals(40.0, c.lastKnownPlace(account, "book1", null)!!, 1e-9)
        playerState.value = PlaybackState.Playing
        runMain()
        nowMs = 40_000; player.positionMs = 50_000
        c.onTick()
        runMain()
        assertEquals(listOf(40.0, 50.0), server)
        assertEquals("heard since 40, not since 30", 10.0, listened.last(), 1e-9)
    }

    // ---- beads_adagio-2uv8 -------------------------------------------------

    /** Ticks at 30, pauses at 40, then does [leave] before the next tick: the pause's place must stay. */
    private fun pausedBeforeTheNextTick(leave: suspend (AudiobookPlaybackCoordinator) -> Unit) = runTest {
        val server = mutableListOf<Double>()
        coEvery { api.syncSession("sess1", any(), any(), any()) } answers { server += arg<Double>(1) }
        val c = coordinator()
        c.playAudiobook(account, "book1")
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(id = "sess2")
        nowMs = 20_000; player.positionMs = 30_000
        c.onTick()
        player.positionMs = 40_000
        playerState.value = PlaybackState.Paused
        nowMs = 20_500
        leave(c)
        assertEquals(40.0, server.last(), 1e-9)
        assertEquals(40.0, c.lastKnownPlace(account, "book1", null)!!, 1e-9)
    }

    @Test
    fun `a stop within a second of a pause keeps the pause's place`() = pausedBeforeTheNextTick { it.stop() }

    @Test
    fun `a book switch within a second of a pause keeps the pause's place`() =
        pausedBeforeTheNextTick { it.playAudiobook(account, "book2") }

    @Test
    fun `reopening the same book within a second of a pause keeps the pause's place`() =
        pausedBeforeTheNextTick { it.playAudiobook(account, "book1") }

    /**
     * beads_adagio-9m6w, iOS openingFailed: the book stays loaded and paused at its place, and play asks for the
     * address again (the player calls [AudiobookPlaybackCoordinator.freshFileUrl]).
     */
    @Test
    fun `a book whose address can't be built says so and waits paused at its place for play`() = runTest {
        every { api.resolveContentUrl(any()) } returns null
        every { api.hostBase } returns "not a host"
        coEvery { api.getLibraries() } returns emptyList()
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session(currentTime = 120.0)
        val c = coordinator()
        assertEquals(listOf("Could not build audiobook stream URL."), shownWhile(c) { c.playAudiobook(account, "book1") })
        assertEquals("still loaded", "My Book", c.nowPlaying.value?.bookTitle)
        assertEquals("not ended", 0, player.stopCount)
        val load = player.lastPlay!!
        assertTrue("paused, and play asks for the address", load.paused && load.renewUrl)
        assertEquals("at its place: 120 s = 20 s into file 1", 20_000L, load.startPositionMs)
        assertEquals(120.0, c.globalPositionSeconds(), 1e-9)

        val again = runCatching { c.freshFileUrl() }.exceptionOrNull()
        assertEquals("play says so again", "Could not build audiobook stream URL.", again?.message)
        assertEquals(120.0, c.globalPositionSeconds(), 1e-9)

        every { api.hostBase } returns "https://abs.example"
        every { api.resolveContentUrl(any()) } answers { ("https://abs.example" + firstArg<String>() + "?token=x").toHttpUrl() }
        assertTrue("play opens it once it can", c.freshFileUrl().contains("/hls/file1.m4b"))
        c.stop()
        coVerify { api.syncSession("sess1", currentTime = 120.0, timeListened = any(), duration = any()) }
    }

    /** beads_adagio-klx7, iOS keeps the error on the player: a failure with nobody to show it, as in the car, waits. */
    @Test
    fun `why a choice didn't open is shown when the app is next on screen`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws AudiobookshelfApiException.ServerError(500)
        val c = coordinator()
        c.playAudiobook(account, "book1")
        assertEquals(listOf("Server error (HTTP 500)."), shownWhile(c) {})
        assertEquals("shown once", emptyList<String>(), shownWhile(c) {})
    }

    @Test
    fun `a failure that wasn't shown is dropped once a book opens`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws AudiobookshelfApiException.ServerError(500)
        coEvery { api.openPlaybackSession("book2", any(), any(), any()) } returns session()
        val c = coordinator()
        c.playAudiobook(account, "book1")
        c.playAudiobook(account, "book2")
        assertEquals(emptyList<String>(), shownWhile(c) {})
    }

    /** As iOS clears its error when a station or queue plays. Also a play of what was loaded, streamed or downloaded. */
    @Test
    fun `a failure that wasn't shown is dropped once anything plays`() = runTest {
        coEvery { api.openPlaybackSession("book1", any(), any(), any()) } throws AudiobookshelfApiException.ServerError(500)
        val plays = mapOf<String, () -> Unit>(
            "radio" to { sourceFlow.value = PlaybackSource.Radio(TestFixtures.makeChannel()) },
            "library" to { sourceFlow.value = PlaybackSource.Library(listOf(TestFixtures.makeTrack()), 0) },
            "the loaded item" to {},
        )
        for ((what, play) in plays) {
            val c = coordinator()
            playerState.value = PlaybackState.Paused
            c.playAudiobook(account, "book1")
            playerState.value = PlaybackState.Buffering
            play()
            playerState.value = PlaybackState.Playing
            assertEquals(what, emptyList<String>(), shownWhile(c) {})
        }
    }

    @Test
    fun `a book whose address can't be built says so later, until play opens it`() = runTest {
        every { api.resolveContentUrl(any()) } returns null
        every { api.hostBase } returns "not a host"
        coEvery { api.getLibraries() } returns emptyList()
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } returns session()
        val c = coordinator()
        c.playAudiobook(account, "book1")
        assertEquals(listOf("Could not build audiobook stream URL."), shownWhile(c) {})

        c.playAudiobook(account, "book1")
        every { api.hostBase } returns "https://abs.example"
        every { api.resolveContentUrl(any()) } answers { ("https://abs.example" + firstArg<String>() + "?token=x").toHttpUrl() }
        c.freshFileUrl()
        assertEquals("not after play opened it", emptyList<String>(), shownWhile(c) {})
    }

    @Test
    fun `a download whose address can't be built also waits paused at its place`() = runTest {
        every { api.resolveContentUrl(any()) } returns null
        every { api.hostBase } returns "not a host"
        coEvery { api.openPlaybackSession(any(), any(), any(), any()) } throws AudiobookshelfApiException.Unreachable(IOException("no route"))
        // A download whose files aren't local paths: they need the server's address too.
        val download = offlineBook(currentTime = 120.0).copy(timeline = AudiobookTimeline(audioTracks, chapters))
        val c = coordinator(FakeOfflineSource(download))
        c.playAudiobook(account, "book1")
        assertEquals(0, player.stopCount)
        assertTrue(player.lastPlay!!.paused)
        assertEquals(20_000L, player.lastPlay!!.startPositionMs)
        assertEquals(120.0, c.globalPositionSeconds(), 1e-9)
    }

    // ---- List loads and background moves send the queued places (beads_adagio-xgsk) ----

    private fun absAccount(id: String, user: String, enabled: Boolean = true) = Account(
        id = id, name = "ABS", isEnabled = enabled,
        type = AccountType.Audiobookshelf(host = "https://abs.example", username = user, accessToken = "at-$user", refreshToken = "rt-$user"),
    )

    @Test
    fun `with no book loaded, the background sends the queued places of every enabled account, and stores refreshed tokens`() = runTest {
        val second = absAccount("acct2", "v")
        val disabled = absAccount("acct3", "w", enabled = false)
        val deleted = absAccount("acct4", "x")
        for ((who, item) in listOf(account to "book1", second to "book2", disabled to "book3", deleted to "book4")) {
            queue.enqueue(AbsProgressUpdate.of(item, currentTime = 200.0, duration = 400.0, lastUpdate = 1L), who)
        }
        val c = coordinator(accounts = listOf(account, second, disabled))
        c.onAppBackground()

        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.single().libraryItemId == "book1" }) }
        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.single().libraryItemId == "book2" }) }
        coVerify(exactly = 0) { api.batchUpdateProgress(match { it.any { u -> u.libraryItemId in setOf("book3", "book4") } }) }
        assertEquals(setOf("book3", "book4"), queue.snapshot().map { it.libraryItemId }.toSet())
        // The server replaces the refresh token on each refresh: dropping it would sign the account out.
        opens.first().second(AudiobookshelfAuth.Tokens("at-new", "rt-new"))
        assertEquals(listOf(AudiobookshelfAuth.Tokens("at-new", "rt-new")), stored)
    }

    @Test
    fun `a list load sends the queued places, and offline nothing goes and they stay queued`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        val offline = coordinator(persistenceService = fakePersistence(AppSettings(offlineMode = true)))
        offline.sendAllQueuedPlaces()
        offline.onAppBackground()
        assertTrue("offline", opens.isEmpty())
        assertEquals(1, queue.snapshot().size)

        coordinator().sendAllQueuedPlaces()
        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.single().libraryItemId == "book1" }) }
        assertTrue(queue.isEmpty)

        opens.clear()
        coordinator().sendAllQueuedPlaces()
        assertTrue("nothing queued", opens.isEmpty())
    }

    @Test
    fun `a list waits for the send only so long, and the send goes on`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        val gate = CompletableDeferred<Unit>()
        coEvery { api.batchUpdateProgress(any()) } coAnswers { gate.await() }
        val c = coordinator()
        val start = testScheduler.currentTime
        c.sendAllQueuedPlaces() // runTest's clock: returns after the wait, not never
        assertEquals(AudiobookPlaybackCoordinator.SEND_BEFORE_LIST_MS, testScheduler.currentTime - start)
        assertEquals(1, queue.snapshot().size)
        gate.complete(Unit)
        assertTrue("sent once it got through", queue.isEmpty)
    }

    @Test
    fun `a list load send racing the send of an open sends the place once`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        val gate = CompletableDeferred<Unit>()
        coEvery { api.batchUpdateProgress(any()) } coAnswers { gate.await() }
        val c = coordinator()
        c.sendAllQueuedPlaces() // hangs on its way
        launch(UnconfinedTestDispatcher(testScheduler)) { c.playAudiobook(account, "book2") }
        gate.complete(Unit)

        coVerify(exactly = 1) { api.batchUpdateProgress(any()) }
        assertTrue(queue.isEmpty)
    }

    // ---- Delete All My Data (beads_adagio-6qq5) ----------------------------

    @Test
    fun `delete all right after a stop keeps its place nowhere, though the server still gets it`() = runTest {
        val later = TestCoroutineScheduler()
        val offline = FakeOfflineSource(offlineBook(currentTime = 10.0))
        val c = coordinator(offline, scope = CoroutineScope(StandardTestDispatcher(later)))
        c.playAudiobook(account, "book1")
        nowMs = 5_000; player.positionMs = 42_000
        c.onTick()
        // As Settings does it: the book stops, then the queue and the places go. The stop's sync runs after.
        c.stop()
        queue.deleteAll()
        c.deletePlaces()
        later.runCurrent()

        assertEquals(emptyList<Any>(), queue.snapshot())
        assertFalse(File(tmp.root, "queue.json").exists())
        assertEquals(1, offline.forgotten)
        assertEquals("written back to the download", emptyList<Any>(), offline.savedPositions)
        assertNull(c.lastKnownPlace(account, "book1", null))
        // What Android does today (item 7 of beads_adagio-6qq5): the last place is sent and the session closed.
        coVerify { api.syncSession("sess1", currentTime = 42.0, timeListened = any(), duration = 400.0) }
        coVerify { api.closeSession("sess1") }
    }

    @Test
    fun `delete all first sends the queued places once, and stores no tokens`() = runTest {
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        val c = coordinator()
        c.sendQueuedPlaces(listOf(account))
        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.single().libraryItemId == "book1" }) }
        assertEquals(emptyList<Any>(), queue.snapshot())
        // A refresh during it is not stored: the accounts are deleted next.
        opens.single().second(AudiobookshelfAuth.Tokens("new", "new"))
        assertEquals(emptyList<Any>(), stored)
    }

    @Test
    fun `delete all waits for a send that hangs only so long, and sends nothing with an empty queue or offline`() = runTest {
        val c = coordinator(persistenceService = fakePersistence(AppSettings(offlineMode = true)))
        queue.enqueue(AbsProgressUpdate.of("book1", currentTime = 200.0, duration = 400.0, lastUpdate = 1L), account)
        c.sendQueuedPlaces(listOf(account))
        assertTrue("offline", opens.isEmpty())

        val online = coordinator()
        coEvery { api.batchUpdateProgress(any()) } coAnswers { awaitCancellation() }
        online.sendQueuedPlaces(listOf(account)) // runTest's clock: returns after the wait, not never
        assertEquals(1, queue.snapshot().size)

        queue.deleteAll()
        opens.clear()
        online.sendQueuedPlaces(listOf(account))
        assertTrue("empty queue", opens.isEmpty())
    }

    @Test
    fun `a sync read before delete all puts nothing back, and places read afterwards are kept`() = runTest {
        val waiting = ArrayDeque<Runnable>()
        val queuedMain = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { waiting += block }
        }
        fun runMain() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
        val offline = FakeOfflineSource(offlineBook())
        val c = coordinator(offline, mainDispatcher = queuedMain)
        testScope.launch { c.playAudiobook(account, "book1") }
        runMain()
        nowMs = 20_000; player.positionMs = 30_000
        c.onTick() // reads 30; its sync waits for Main
        val tick = waiting.single().also { waiting.clear() }
        testScope.launch { c.deletePlaces() }
        runMain()
        tick.run()
        runMain()
        assertNull(c.lastKnownPlace(account, "book1", null))
        assertEquals(emptyList<Any>(), offline.savedPositions)

        nowMs = 40_000; player.positionMs = 50_000
        c.onTick()
        runMain()
        assertEquals(50.0, c.lastKnownPlace(account, "book1", null)!!, 1e-9)
        assertEquals(listOf("book1" to 50.0), offline.savedPositions)
    }
}
