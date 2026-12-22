package com.adagiostream.android.service.download

import androidx.room.Room
import androidx.work.Data
import androidx.work.ListenableWorker.Result
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import java.io.IOException
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Single-drainer queue for Audiobookshelf downloads (beads_adagio-250) — the
 * ABS counterpart of the Navidrome drainer (beads_adagio-acq). Real in-memory
 * Room DAO; the per-record download and the setForeground call are seams.
 * Layer: pure queue logic + DAO. WorkManager/notification wiring is device-only.
 */
@RunWith(RobolectricTestRunner::class)
class AudiobookDownloadQueueTest {

    private lateinit var db: NavidromeCacheDatabase
    private lateinit var dao: AudiobookDownloadDao
    private lateinit var queue: AudiobookDownloadQueue

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NavidromeCacheDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.audiobookDownloadDao()
        queue = AudiobookDownloadQueue(dao)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun seed(id: String, status: String, createdAt: Long, error: String? = null) = dao.upsert(
        AudiobookDownloadEntity(
            id = id,
            accountId = "acc",
            title = "Title $id",
            status = status,
            error = error,
            createdAt = createdAt,
            updatedAt = createdAt,
        ),
    )

    private suspend fun completeRow(id: String): AudiobookDownloader.Outcome {
        dao.updateStatus(id, DownloadStatus.COMPLETED, 0)
        return AudiobookDownloader.Outcome.Complete
    }

    @Test
    fun `drains every queued row in createdAt order under one foreground start`() = runTest {
        seed("b", DownloadStatus.QUEUED, createdAt = 2)
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("c", DownloadStatus.QUEUED, createdAt = 3)
        val order = mutableListOf<String>()
        val notes = mutableListOf<String>()

        val anyFailed = queue.drain(notify = { notes += it }) { row, _ ->
            order += row.id
            completeRow(row.id)
        }

        assertFalse(anyFailed)
        assertEquals(listOf("a", "b", "c"), order)
        assertEquals("Starting…", notes.first())
        assertTrue(notes.any { it.startsWith("Title b (2 of 3)") })
    }

    @Test
    fun `setForeground failure is survived - every row still downloads`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("b", DownloadStatus.QUEUED, createdAt = 2)
        val order = mutableListOf<String>()

        // ForegroundServiceStartNotAllowedException is an IllegalStateException.
        val anyFailed = queue.drain(notify = { throw IllegalStateException("fgs not allowed") }) { row, progress ->
            progress("File 1 of 1")
            order += row.id
            completeRow(row.id)
        }

        assertFalse(anyFailed)
        assertEquals(listOf("a", "b"), order)
        assertEquals(DownloadStatus.COMPLETED, dao.getById("b")!!.status)
    }

    @Test
    fun `stale DOWNLOADING and retryable FAILED rows are re-queued, unsafe ids are not`() = runTest {
        seed("stale", DownloadStatus.DOWNLOADING, createdAt = 1)
        seed("failed", DownloadStatus.FAILED, createdAt = 2)
        seed("../evil", DownloadStatus.FAILED, createdAt = 3)
        seed("done", DownloadStatus.COMPLETED, createdAt = 4)
        val order = mutableListOf<String>()

        queue.drain(notify = {}) { row, _ -> order += row.id; completeRow(row.id) }

        assertEquals(listOf("stale", "failed"), order)
        assertEquals(DownloadStatus.FAILED, dao.getById("../evil")!!.status)
    }

    @Test
    fun `a failed row does not stop the rest and is reported for retry`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("b", DownloadStatus.QUEUED, createdAt = 2)
        val order = mutableListOf<String>()

        val anyFailed = queue.drain(notify = {}) { row, _ ->
            order += row.id
            if (row.id == "a") {
                dao.updateStatus(row.id, DownloadStatus.FAILED, 0)
                AudiobookDownloader.Outcome.Failed(IOException("HTTP 500"))
            } else {
                completeRow(row.id)
            }
        }

        assertTrue(anyFailed)
        assertEquals(listOf("a", "b"), order)
    }

    @Test
    fun `an unexpected exception marks the row FAILED instead of stranding it`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("b", DownloadStatus.QUEUED, createdAt = 2)

        val anyFailed = queue.drain(notify = {}) { row, _ ->
            if (row.id == "a") throw IllegalArgumentException("boom")
            completeRow(row.id)
        }

        assertTrue(anyFailed)
        assertEquals(DownloadStatus.FAILED, dao.getById("a")!!.status)
        assertEquals(DownloadStatus.COMPLETED, dao.getById("b")!!.status)
    }

    @Test
    fun `cancelAndRemove stops only the in-flight row and the drain continues`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("b", DownloadStatus.QUEUED, createdAt = 2)
        val aStarted = CompletableDeferred<Unit>()
        var aCleanedUp = false
        val order = mutableListOf<String>()

        val drain = async {
            queue.drain(notify = {}) { row, _ ->
                order += row.id
                if (row.id == "a") {
                    aStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        aCleanedUp = true
                    }
                }
                completeRow(row.id)
            }
        }
        aStarted.await()
        queue.cancelAndRemove("a") {
            // Joined: the in-flight transfer has fully unwound before removal.
            assertTrue(aCleanedUp)
            dao.deleteById("a")
        }

        assertFalse(drain.await())
        assertEquals(listOf("a", "b"), order)
        assertNull(dao.getById("a"))
        assertEquals(DownloadStatus.COMPLETED, dao.getById("b")!!.status)
    }

    @Test
    fun `a row queued while draining is picked up in the same pass`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        val order = mutableListOf<String>()

        queue.drain(notify = {}) { row, _ ->
            order += row.id
            if (row.id == "a") seed("late", DownloadStatus.QUEUED, createdAt = 5)
            completeRow(row.id)
        }

        assertEquals(listOf("a", "late"), order)
    }

    @Test
    fun `a row left QUEUED by its download is not retried in the same pass`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        var calls = 0

        queue.drain(notify = {}) { _, _ -> calls++; AudiobookDownloader.Outcome.Complete }

        assertEquals(1, calls)
    }

    // ---- review fixes (PR #48) ------------------------------------------

    @Test
    fun `M1 - cancelAndRemove still removes the row when its caller is cancelled mid-join`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        val aStarted = CompletableDeferred<Unit>()
        val unwound = CompletableDeferred<Unit>()
        val drain = async {
            queue.drain(notify = {}) { row, _ ->
                dao.updateStatus(row.id, DownloadStatus.DOWNLOADING, 0)
                aStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { unwound.await() } // slow unwind
                }
            }
        }
        aStarted.await()
        // Delete tapped from viewModelScope...
        val caller = launch { queue.cancelAndRemove("a") { dao.deleteById("a") } }
        runCurrent() // caller is now suspended in cancelAndJoin()
        caller.cancel() // ...then Back: ViewModel cleared mid-join
        unwound.complete(Unit)
        drain.await()
        caller.join()

        assertNull(dao.getById("a"))
    }

    @Test
    fun `a download that writes its row while unwinding cannot resurrect a deleted book`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        val aStarted = CompletableDeferred<Unit>()
        val drain = async {
            queue.drain(notify = {}) { row, _ ->
                aStarted.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    // Late progress upsert from the cancelled transfer.
                    withContext(NonCancellable) { dao.upsert(row.copy(status = DownloadStatus.DOWNLOADING)) }
                }
            }
        }
        aStarted.await()
        queue.cancelAndRemove("a") { dao.deleteById("a") }

        assertFalse(drain.await())
        assertNull(dao.getById("a"))
    }

    @Test
    fun `deleting a QUEUED row that is not in flight means it is never picked`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        seed("b", DownloadStatus.QUEUED, createdAt = 2)
        val order = mutableListOf<String>()

        queue.drain(notify = {}) { row, _ ->
            order += row.id
            if (row.id == "a") queue.cancelAndRemove("b") { dao.deleteById("b") }
            completeRow(row.id)
        }

        assertEquals(listOf("a"), order)
        assertNull(dao.getById("b"))
    }

    @Test
    fun `L1 - an overlapping drainer finishing a row does not drop the other drainer's cancel handle`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1)
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var secondCancelled = false
        var calls = 0
        val download: suspend (AudiobookDownloadEntity, suspend (String) -> Unit) -> AudiobookDownloader.Outcome =
            { row, _ ->
                if (++calls == 1) {
                    dao.updateStatus(row.id, DownloadStatus.DOWNLOADING, 0)
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    AudiobookDownloader.Outcome.Complete
                } else {
                    secondStarted.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        secondCancelled = true
                    }
                }
            }
        val first = async { queue.drain(notify = {}, downloadOne = download) }
        firstStarted.await()
        // A second drainer re-queues the "stale" DOWNLOADING row and picks it.
        val second = async { queue.drain(notify = {}, downloadOne = download) }
        secondStarted.await()
        releaseFirst.complete(Unit)
        first.await() // its finally must not remove the second drainer's handle

        queue.cancelAndRemove("a") {
            assertTrue("second drainer's transfer was cancelled and joined", secondCancelled)
            dao.deleteById("a")
        }
        second.cancel() // never hang the test on the mutant
        assertNull(dao.getById("a"))
    }

    @Test
    fun `L2 - account-unavailable failures are terminal - no retry and never re-queued`() = runTest {
        seed("orphan", DownloadStatus.QUEUED, createdAt = 1)
        seed("ok", DownloadStatus.QUEUED, createdAt = 2)
        var orphanCalls = 0
        val download: suspend (AudiobookDownloadEntity, suspend (String) -> Unit) -> AudiobookDownloader.Outcome =
            { row, _ ->
                if (row.id == "orphan") {
                    orphanCalls++
                    failAccountUnavailable(dao, row)
                } else {
                    completeRow(row.id)
                }
            }

        assertFalse(queue.drain(notify = {}, downloadOne = download))
        assertFalse(queue.drain(notify = {}, downloadOne = download))

        assertEquals(1, orphanCalls)
        val orphan = dao.getById("orphan")!!
        assertEquals(DownloadStatus.FAILED, orphan.status)
        assertTrue(orphan.isTerminallyFailed())
    }

    @Test
    fun `pending rows are QUEUED, DOWNLOADING and retryable FAILED only`() = runTest {
        fun row(id: String, status: String, error: String? = null) =
            AudiobookDownloadEntity(id = id, accountId = "acc", title = "t", status = status, error = error, createdAt = 1, updatedAt = 1)
        assertTrue(row("a", DownloadStatus.QUEUED).isPendingDownload())
        assertTrue(row("a", DownloadStatus.DOWNLOADING).isPendingDownload())
        assertTrue(row("a", DownloadStatus.FAILED, "HTTP 500").isPendingDownload())
        assertTrue(row("episode:s:e", DownloadStatus.FAILED).isPendingDownload())
        assertFalse(row("a", DownloadStatus.COMPLETED).isPendingDownload())
        assertFalse(row("a", DownloadStatus.FAILED, ACCOUNT_UNAVAILABLE_ERROR).isPendingDownload())
        assertFalse(row("../evil", DownloadStatus.FAILED).isPendingDownload())
    }

    @Test
    fun `M2 - startup kicks the drainer only when a row is pending`() = runTest {
        val manager = AudiobookDownloadManager(mockk(), dao, mockk(), queue)
        var kicks = 0
        manager.kick = { kicks++ }
        seed("done", DownloadStatus.COMPLETED, createdAt = 1)
        seed("orphan", DownloadStatus.FAILED, createdAt = 2, error = ACCOUNT_UNAVAILABLE_ERROR)
        seed("../evil", DownloadStatus.FAILED, createdAt = 3)

        manager.resumePendingOnStartup()
        assertEquals(0, kicks)

        // Stranded behind a chain that ended in Result.failure().
        seed("stranded", DownloadStatus.FAILED, createdAt = 4, error = "HTTP 500")
        manager.resumePendingOnStartup()
        assertEquals(1, kicks)
    }

    @Test
    fun `R3 - unresolved active account (transient load failure) retries and touches no rows`() = runTest {
        seed("q", DownloadStatus.QUEUED, createdAt = 1)
        seed("stale", DownloadStatus.DOWNLOADING, createdAt = 2)
        seed("f", DownloadStatus.FAILED, createdAt = 3)
        val before = dao.getAll().sortedBy { it.id }
        var calls = 0

        // No active id is never proof of a mismatch, with or without an api.
        for (api in listOf<com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi?>(null, mockk())) {
            val result = AudiobookDownloadWorker.drainActive(
                activeId = null, api = api, queue = queue, dao = dao, runAttemptCount = 0, notify = {},
            ) { _, _, _ -> calls++; AudiobookDownloader.Outcome.Complete }
            assertEquals(Result.retry(), result)
        }

        assertEquals(0, calls)
        assertEquals(before, dao.getAll().sortedBy { it.id })
        assertTrue(dao.getAll().none { it.isTerminallyFailed() })
    }

    @Test
    fun `R3 - a row of a definitely different active account goes terminal`() = runTest {
        seed("other", DownloadStatus.QUEUED, createdAt = 1) // accountId = "acc"
        var calls = 0

        val result = AudiobookDownloadWorker.drainActive(
            activeId = "someone-else", api = mockk(), queue = queue, dao = dao, runAttemptCount = 0, notify = {},
        ) { _, _, _ -> calls++; AudiobookDownloader.Outcome.Complete }

        assertEquals(Result.success(), result)
        assertEquals(0, calls)
        val row = dao.getById("other")!!
        assertEquals(DownloadStatus.FAILED, row.status)
        assertTrue(row.isTerminallyFailed())
    }

    @Test
    fun `R3 - a row of the active account is downloaded`() = runTest {
        seed("mine", DownloadStatus.QUEUED, createdAt = 1)

        val result = AudiobookDownloadWorker.drainActive(
            activeId = "acc", api = mockk(), queue = queue, dao = dao, runAttemptCount = 0, notify = {},
        ) { row, _, _ -> completeRow(row.id) }

        assertEquals(Result.success(), result)
        assertEquals(DownloadStatus.COMPLETED, dao.getById("mine")!!.status)
    }

    @Test
    fun `worker result maps failures to bounded retries`() {
        assertEquals(Result.success(), AudiobookDownloadWorker.resultFor(anyFailed = false, runAttemptCount = 9))
        assertEquals(Result.retry(), AudiobookDownloadWorker.resultFor(anyFailed = true, runAttemptCount = 0))
        assertEquals(Result.retry(), AudiobookDownloadWorker.resultFor(anyFailed = true, runAttemptCount = 3))
        assertEquals(Result.failure(), AudiobookDownloadWorker.resultFor(anyFailed = true, runAttemptCount = 4))
    }

    @Test
    fun `legacy per-book requests are recognised by their item id input`() {
        assertTrue(
            AudiobookDownloadWorker.isLegacyRequest(
                Data.Builder().putString(AudiobookDownloadManager.KEY_ITEM_ID, "book1").build(),
            ),
        )
        assertFalse(AudiobookDownloadWorker.isLegacyRequest(Data.EMPTY))
    }

    @Test
    fun `record ids parse back to item and episode ids`() {
        assertEquals("book1" to null, AudiobookDownloadManager.parseRecordId("book1"))
        val ep = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        assertEquals("show1" to "ep1", AudiobookDownloadManager.parseRecordId(ep))
    }

    // ---- beads_adagio-15nb / rsgs: failures are written only while the picked account owns the row ----

    @Test
    fun `15nb - another account asking after the pick is not marked account-unavailable`() = runTest {
        seed("other", DownloadStatus.QUEUED, createdAt = 1) // accountId = "acc"
        var getAlls = 0
        // The request lands right after the drainer picked the row (its 2nd getAll).
        val racing = object : AudiobookDownloadDao by dao {
            override suspend fun getAll() = dao.getAll().also {
                if (++getAlls == 2) dao.requestDownload("other", "acct2", 5)
            }
        }
        AudiobookDownloadWorker.drainActive(
            activeId = "someone-else", api = mockk(), queue = AudiobookDownloadQueue(racing), dao = racing,
            runAttemptCount = 0, notify = {},
        ) { _, _, _ -> AudiobookDownloader.Outcome.Complete }

        val row = dao.getById("other")!!
        assertEquals("acct2", row.accountId)
        assertEquals(DownloadStatus.QUEUED, row.status)
        assertNull(row.error)
    }

    @Test
    fun `15nb - an unexpected exception after an owner change leaves the new owner's row QUEUED`() = runTest {
        seed("a", DownloadStatus.QUEUED, createdAt = 1) // accountId = "acc"

        queue.drain(notify = {}) { row, _ ->
            dao.requestDownload(row.id, "acct2", 5)
            throw IllegalArgumentException("boom")
        }

        val row = dao.getById("a")!!
        assertEquals("acct2", row.accountId)
        assertEquals(DownloadStatus.QUEUED, row.status)
    }
}
