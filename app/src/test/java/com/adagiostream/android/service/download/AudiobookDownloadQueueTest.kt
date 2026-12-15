package com.adagiostream.android.service.download

import androidx.room.Room
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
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

    private suspend fun seed(id: String, status: String, createdAt: Long) = dao.upsert(
        AudiobookDownloadEntity(
            id = id,
            accountId = "acc",
            title = "Title $id",
            status = status,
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

    @Test
    fun `record ids parse back to item and episode ids`() {
        assertEquals("book1" to null, AudiobookDownloadManager.parseRecordId("book1"))
        val ep = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        assertEquals("show1" to "ep1", AudiobookDownloadManager.parseRecordId(ep))
    }
}
