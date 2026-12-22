package com.adagiostream.android.service.download

import android.content.Context
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import androidx.room.Room
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Episode-download record keying + offline lookup (beads_adagio-59p.2.3).
 *
 * Reuses the audiobook download stack: one episode = one manifest row under a
 * composite id, so episodes never collide with the show's book id or with each
 * other. Real in-memory Room DAO + in-memory file store; WorkManager is never
 * touched (the offline/save methods don't reach it), so a mock Context suffices.
 */
@RunWith(RobolectricTestRunner::class)
class AudiobookEpisodeDownloadTest {

    private lateinit var db: NavidromeCacheDatabase
    private lateinit var dao: AudiobookDownloadDao
    private lateinit var files: FakeFileStore
    private lateinit var manager: AudiobookDownloadManager
    private lateinit var queue: AudiobookDownloadQueue

    @Before
    fun setUp() = open(inPlace = false)

    private fun open(inPlace: Boolean) {
        val builder = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NavidromeCacheDatabase::class.java,
        ).allowMainThreadQueries()
        if (inPlace) builder.setQueryExecutor(Runnable::run).setTransactionExecutor(Runnable::run)
        db = builder.build()
        dao = db.audiobookDownloadDao()
        files = FakeFileStore()
        queue = AudiobookDownloadQueue(dao)
        manager = AudiobookDownloadManager(mockk<Context>(), dao, files, queue)
        manager.kick = {}
    }

    /** For the interleaving tests only: queries run in place, so the test sets the order. Call first. */
    private fun useInPlaceQueries() {
        db.close()
        open(inPlace = true)
    }

    @After
    fun tearDown() = db.close()

    private class FakeFileStore : DownloadFileStore {
        val data = HashMap<String, ByteArray>()
        override fun resolve(path: String): String? = path
        override fun sizeOf(path: String): Long = (data[path]?.size ?: 0).toLong()
        override fun exists(path: String): Boolean = data.containsKey(path)
        override fun append(path: String, bytes: ByteArray, len: Int) {
            data[path] = (data[path] ?: ByteArray(0)) + bytes.copyOf(len)
        }
        override fun truncate(path: String) { data[path] = ByteArray(0) }
        override fun delete(path: String): Boolean = data.remove(path) != null
    }

    /** Inserts a COMPLETE single-file episode manifest with its file on disk. */
    private suspend fun seedEpisode(showId: String, episodeId: String, currentTime: Double = 0.0, owner: String = "acct") {
        val recordId = AudiobookDownloadManager.episodeRecordId(showId, episodeId)
        val path = "/dl/${recordId}.m4b"
        files.append(path, byteArrayOf(1, 2, 3), 3)
        dao.upsert(
            AudiobookDownloadEntity(
                id = recordId,
                accountId = owner,
                title = "Episode $episodeId",
                author = "The Show",
                coverPath = null,
                duration = 1800.0,
                status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(
                    listOf(AudiobookDownloadFile(0, "77", 0.0, 1800.0, "m4b", path)),
                ),
                chaptersJson = "[]",
                currentTime = currentTime,
                createdAt = 1,
                updatedAt = 1,
            ),
        )
    }

    @Test
    fun `episode record id is collision-free vs book and sibling episodes`() {
        val bookId = "show1" // a book's record id is the bare library-item id
        val ep1 = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val ep2 = AudiobookDownloadManager.episodeRecordId("show1", "ep2")
        val otherShow = AudiobookDownloadManager.episodeRecordId("show2", "ep1")

        assertNotEquals(bookId, ep1)
        assertNotEquals(ep1, ep2)
        assertNotEquals(ep1, otherShow)
        assertTrue(ep1.startsWith("episode:"))
    }

    @Test
    fun `completeEpisode reconstructs the offline timeline under the show id`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 300.0)

        val offline = manager.completeEpisode("show1", "ep1")!!
        // Plays under the SHOW library-item id, NOT the composite record id.
        assertEquals("show1", offline.libraryItemId)
        assertEquals(300.0, offline.currentTime, 1e-9)
        assertEquals(1, offline.timeline.files.size)
        assertTrue(offline.timeline.files.single().contentUrl.startsWith("file:"))
        assertEquals(1800.0, offline.timeline.totalDuration, 1e-9)
    }

    @Test
    fun `episode and book lookups never resolve each other`() = runTest {
        seedEpisode("show1", "ep1")

        // The show id as a BOOK has no row → book lookup misses the episode row.
        assertNull(manager.completeBook("show1"))
        // A sibling episode of the same show has no row.
        assertNull(manager.completeEpisode("show1", "ep2"))
        // The episode itself resolves.
        assertEquals("show1", manager.completeEpisode("show1", "ep1")!!.libraryItemId)
    }

    @Test
    fun `savePosition routes episodes to the composite key and books to the bare id`() = runTest {
        seedEpisode("show1", "ep1")
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct", title = "Book", status = DownloadStatus.COMPLETED,
                createdAt = 1, updatedAt = 1,
            ),
        )

        manager.savePosition("acct", "show1", "ep1", 450.0)
        manager.savePosition("acct", "book1", null, 90.0)

        val epRow = dao.getById(AudiobookDownloadManager.episodeRecordId("show1", "ep1"))!!
        assertEquals(450.0, epRow.currentTime, 1e-9)
        assertEquals(90.0, dao.getById("book1")!!.currentTime, 1e-9)
    }

    @Test
    fun `a download's place is saved for, and read as, the account it belongs to only`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0)
        manager.savePosition("other", "show1", "ep1", 450.0)
        val episode = manager.completeEpisode("show1", "ep1")!!
        assertEquals(120.0, episode.currentTime, 1e-9)
        assertEquals("acct", episode.accountId)
        manager.savePosition("acct", "show1", "ep1", 450.0)
        assertEquals(450.0, manager.completeEpisode("show1", "ep1")!!.currentTime, 1e-9)
    }

    @Test
    fun `deleting an episode removes its files and row without touching a same-show book`() = runTest {
        seedEpisode("show1", "ep1")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val epPath = "/dl/${recordId}.m4b"
        dao.upsert(
            AudiobookDownloadEntity(
                id = "show1", accountId = "acct", title = "A Book", status = DownloadStatus.COMPLETED,
                createdAt = 1, updatedAt = 1,
            ),
        )

        // The removal logic behind AudiobookDownloadManager.deleteEpisode (the
        // WorkManager cancel is device-only, like the book delete path).
        removeAudiobookDownload(recordId, dao, files)

        assertNull(dao.getById(recordId))
        assertTrue(!files.exists(epPath))
        // The same-show book row is untouched.
        assertEquals("A Book", dao.getById("show1")!!.title)
    }

    @Test
    fun `295 - deleteAllForAccount removes only that account's rows and files`() = runTest {
        seedEpisode("show1", "ep1") // accountId = "acct"
        files.append("/dl/book1.m4b", byteArrayOf(1), 1)
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct", title = "Queued", status = DownloadStatus.QUEUED,
                filesJson = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "9", 0.0, 1.0, "m4b", "/dl/book1.m4b"))),
                createdAt = 1, updatedAt = 1,
            ),
        )
        files.append("/dl/other.m4b", byteArrayOf(1), 1)
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book2", accountId = "other", title = "Other", status = DownloadStatus.QUEUED,
                filesJson = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "9", 0.0, 1.0, "m4b", "/dl/other.m4b"))),
                createdAt = 1, updatedAt = 1,
            ),
        )

        manager.deleteAllForAccount("acct")

        assertEquals(listOf("book2"), dao.getAll().map { it.id })
        assertEquals(setOf("/dl/other.m4b"), files.data.keys)
    }

    private fun account(id: String) =
        Account(id, id, AccountType.Audiobookshelf(host = "https://abs.example.test", username = "user-$id"))

    // beads_adagio-odkb: an unfinished download changing owner must not hand over the old owner's place.
    @Test
    fun `odkb - another account re-requesting an unfinished book starts at zero`() = runTest {
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct", title = "B", status = DownloadStatus.FAILED,
                currentTime = 300.0, createdAt = 1, updatedAt = 1,
            ),
        )
        manager.download(account("other"), "book1")
        val row = dao.getById("book1")!!
        assertEquals("other", row.accountId)
        assertEquals(0.0, row.currentTime, 1e-9)
    }

    @Test
    fun `odkb - another account re-requesting an unfinished episode starts at zero`() = runTest {
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        dao.upsert(
            AudiobookDownloadEntity(
                id = recordId, accountId = "acct", title = "E", status = DownloadStatus.QUEUED,
                currentTime = 300.0, createdAt = 1, updatedAt = 1,
            ),
        )
        manager.downloadEpisode(account("other"), "show1", "ep1")
        val row = dao.getById(recordId)!!
        assertEquals("other", row.accountId)
        assertEquals(0.0, row.currentTime, 1e-9)
    }

    @Test
    fun `odkb - the same account re-requesting keeps its own place`() = runTest {
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct", title = "B", status = DownloadStatus.FAILED,
                currentTime = 300.0, createdAt = 1, updatedAt = 1,
            ),
        )
        manager.download(account("acct"), "book1")
        assertEquals(300.0, dao.getById("book1")!!.currentTime, 1e-9)
    }

    @Test
    fun `odkb - a complete download stays its owner's, files and place untouched`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0) // accountId = "acct", COMPLETE
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val before = dao.getById(recordId)!!
        manager.downloadEpisode(account("other"), "show1", "ep1")
        assertEquals(before, dao.getById(recordId))
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    // beads_adagio-j7t6: two accounts can share an episode id (the same server added twice, two users). Finishing it
    // on one must not delete the other's download.
    @Test
    fun `j7t6 - finishing on account A keeps account B's download`() = runTest {
        seedEpisode("show1", "ep1", owner = "acct-b")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1")

        assertEquals("acct-b", dao.getById(recordId)?.accountId)
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    @Test
    fun `j7t6 - finishing on the account that owns the download deletes it`() = runTest {
        seedEpisode("show1", "ep1", owner = "acct-a")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1")

        assertNull(dao.getById(recordId))
        assertTrue(!files.exists("/dl/$recordId.m4b"))
    }

    // No owner on record: we can't tell whose it is, so it is kept. A kept file costs space; a wrong delete loses it.
    @Test
    fun `j7t6 - a download with no owner on record is kept`() = runTest {
        seedEpisode("show1", "ep1", owner = "")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1")

        assertEquals("", dao.getById(recordId)?.accountId)
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    /** Starts the drainer on the one queued row and holds its transfer until [release]; [cancelled] if it was cut. */
    private class InFlight(val started: CompletableDeferred<Unit> = CompletableDeferred(), val release: CompletableDeferred<Unit> = CompletableDeferred()) {
        var cancelled = false
        /** Runs while the cancelled transfer unwinds: a stalled read only notices the cancel at its timeout. */
        var onCancel: suspend () -> Unit = {}
    }

    private fun kotlinx.coroutines.test.TestScope.startTransfer(): Pair<InFlight, kotlinx.coroutines.Job> {
        val t = InFlight()
        val job = launch {
            queue.drain(notify = {}) { _, _ ->
                t.started.complete(Unit)
                try {
                    t.release.await()
                } catch (e: CancellationException) {
                    t.cancelled = true
                    withContext(NonCancellable) { t.onCancel() }
                    throw e
                }
                AudiobookDownloader.Outcome.Complete
            }
        }
        return t to job
    }

    // Also passes on 79bea31 (its check outside the lock covered this): a regression guard.
    @Test
    fun `j7t6 - another account's delete does not cancel an in-flight download`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-b")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        dao.updateStatus(recordId, DownloadStatus.QUEUED, 2)
        val (t, drain) = startTransfer()
        t.started.await()

        manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1")

        assertTrue("B's transfer kept going", !t.cancelled)
        assertEquals("acct-b", dao.getById(recordId)?.accountId)
        t.release.complete(Unit)
        drain.join()
    }

    // The owner changes after the delete is asked for and before it gets the queue lock: B took the download over.
    @Test
    fun `j7t6 - an owner change while the delete waits for the lock keeps the new owner's download`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-a")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        dao.updateStatus(recordId, DownloadStatus.QUEUED, 2)
        val (t, drain) = startTransfer()
        t.started.await()
        val hold = CompletableDeferred<Unit>()
        val holder = launch { queue.cancelAndRemove("something-else") { hold.await() } } // holds the lock
        runCurrent()

        val delete = launch { manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1") }
        runCurrent() // asked for, waiting for the lock
        dao.requestDownload(recordId, "acct-b", 3) // B takes it over
        hold.complete(Unit)
        delete.join()
        holder.join()

        assertTrue("the delete stood down once B owned the row: nothing was cancelled", !t.cancelled)
        assertEquals("acct-b", dao.getById(recordId)?.accountId)
        assertTrue(files.exists("/dl/$recordId.m4b"))
        t.release.complete(Unit)
        drain.join()
    }

    // B asks for the episode while A's cancelled transfer is still unwinding (the lock is held; requests don't take
    // it). The removal must not take B's fresh request with it.
    @Test
    fun `j7t6 - a request by another account while the cancel unwinds stays queued and is drained`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-a")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        dao.updateStatus(recordId, DownloadStatus.QUEUED, 2)
        val (t, drain) = startTransfer()
        t.onCancel = { dao.requestDownload(recordId, "acct-b", 3) }
        t.started.await()

        manager.deleteEpisodeOwnedBy("acct-a", "show1", "ep1")
        drain.join()

        assertTrue(t.cancelled)
        val row = dao.getById(recordId)
        assertEquals("acct-b", row?.accountId)
        assertEquals(DownloadStatus.QUEUED, row?.status)
        assertTrue("kept for B's download to resume from", files.exists("/dl/$recordId.m4b"))
        val drained = mutableListOf<String>()
        queue.drain(notify = {}) { r, _ -> drained += r.accountId; AudiobookDownloader.Outcome.Complete }
        assertEquals(listOf("acct-b"), drained)
    }
}
