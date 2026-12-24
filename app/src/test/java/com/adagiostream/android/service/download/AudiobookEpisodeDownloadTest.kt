package com.adagiostream.android.service.download

import com.adagiostream.android.service.audiobookshelf.placeUserOf
import android.content.Context
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import androidx.room.Room
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import com.adagiostream.android.service.library.db.upsert
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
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
        manager = AudiobookDownloadManager(mockk<Context>(), dao, files, queue, absAccounts())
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
    private suspend fun seedEpisode(
        showId: String,
        episodeId: String,
        currentTime: Double = 0.0,
        owner: String = "acct",
        status: String = DownloadStatus.COMPLETED,
    ) {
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
                status = status,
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

        val offline = manager.completeEpisode("acct", "show1", "ep1")!!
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
        assertNull(manager.completeBook("acct", "show1"))
        // A sibling episode of the same show has no row.
        assertNull(manager.completeEpisode("acct", "show1", "ep2"))
        // The episode itself resolves.
        assertEquals("show1", manager.completeEpisode("acct", "show1", "ep1")!!.libraryItemId)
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

        manager.savePosition("acct", "show1", "ep1", "id A", 450.0)
        manager.savePosition("acct", "book1", null, "id A", 90.0)

        val epRow = dao.getById(AudiobookDownloadManager.episodeRecordId("show1", "ep1"), "acct")!!
        assertEquals(450.0, epRow.currentTime, 1e-9)
        assertEquals(90.0, dao.getById("book1", "acct")!!.currentTime, 1e-9)
    }

    @Test
    fun `a download's place is saved for, and read as, the account it belongs to only`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0)
        manager.savePosition("other", "show1", "ep1", "id A", 450.0)
        val episode = manager.completeEpisode("acct", "show1", "ep1")!!
        assertEquals(120.0, episode.currentTime, 1e-9)
        assertEquals("acct", episode.accountId)
        assertNull("another account has no copy to play", manager.completeEpisode("other", "show1", "ep1"))
        manager.savePosition("acct", "show1", "ep1", "id A", 450.0)
        assertEquals(450.0, manager.completeEpisode("acct", "show1", "ep1")!!.currentTime, 1e-9)
    }

    /** beads_adagio-y99u */
    @Test
    fun `a download's place is kept as its user's, hashed, and is no other user's`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0)
        assertEquals("no user yet: the account's current user's", 120.0, manager.completeEpisode("acct", "show1", "ep1")!!.placeOf("id B"))
        manager.savePosition("acct", "show1", "ep1", "id A", 450.0)
        val row = dao.getById(AudiobookDownloadManager.episodeRecordId("show1", "ep1"), "acct")!!
        assertEquals(placeUserOf("id A"), row.placeUser)
        assertTrue("never the user itself", row.placeUser!!.matches(Regex("[0-9a-f]{64}")))
        val episode = manager.completeEpisode("acct", "show1", "ep1")!!
        assertEquals(450.0, episode.placeOf("id A")!!, 1e-9)
        assertNull(episode.placeOf("id B"))
        assertNull(episode.placeOf(null))
    }

    /** beads_adagio-y99u: no user known is nobody's, never a later user's. */
    @Test
    fun `a place saved with no user known is no known user's`() = runTest {
        seedEpisode("show1", "ep1")
        manager.savePosition("acct", "show1", "ep1", null, 450.0)
        val episode = manager.completeEpisode("acct", "show1", "ep1")!!
        assertNull(episode.placeOf("id A"))
        assertEquals(450.0, episode.placeOf(null)!!, 1e-9)
    }

    /** beads_adagio-y99u: before an edit to another user, its places with no user stay the previous user's. */
    @Test
    fun `places kept with the previous user are not the next user's, and unknown is nobody's`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0)
        seedEpisode("show1", "ep2", currentTime = 60.0, owner = "acct-2")
        manager.keepPlacesWith("acct", "id A")
        manager.keepPlacesWith("acct-2", null)
        val ep1 = manager.completeEpisode("acct", "show1", "ep1")!!
        assertEquals(120.0, ep1.placeOf("id A")!!, 1e-9)
        assertNull(ep1.placeOf("id B"))
        assertNull(manager.completeEpisode("acct-2", "show1", "ep2")!!.placeOf("id B"))
        assertEquals("files and rows kept", 2, dao.getAll().size)
    }

    // beads_adagio-aqd3: offline playback for each account uses its own copy.
    @Test
    fun `aqd3 - offline playback for each account uses its own copy`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0, owner = "acct-a")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        files.append("/dl/b.m4b", byteArrayOf(1), 1)
        dao.upsert(
            AudiobookDownloadEntity(
                id = recordId, accountId = "acct-b", title = "Episode ep1", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "77", 0.0, 1800.0, "m4b", "/dl/b.m4b"))),
                currentTime = 30.0, createdAt = 2, updatedAt = 2,
            ),
        )

        val a = manager.completeEpisode("acct-a", "show1", "ep1")!!
        val b = manager.completeEpisode("acct-b", "show1", "ep1")!!

        assertEquals("acct-a", a.accountId)
        assertTrue(a.timeline.files.single().contentUrl.endsWith("/dl/$recordId.m4b"))
        assertEquals(120.0, a.currentTime, 1e-9)
        assertEquals("acct-b", b.accountId)
        assertTrue(b.timeline.files.single().contentUrl.endsWith("/dl/b.m4b"))
        assertEquals(30.0, b.currentTime, 1e-9)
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
        removeAudiobookDownload(recordId, "acct", dao, files)

        assertNull(dao.getById(recordId, "acct"))
        assertTrue(!files.exists(epPath))
        // The same-show book row is untouched.
        assertEquals("A Book", dao.getById("show1", "acct")!!.title)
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

    // Delete All My Data (beads_adagio-awjr): every account's books and episodes, also one in flight.
    @Test
    fun `deleteAll cancels the transfer and removes every account's rows and files`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-a", status = DownloadStatus.QUEUED)
        seedEpisode("show1", "ep2", owner = "acct-b")
        val (t, drain) = startTransfer()
        t.started.await()

        manager.deleteAll()
        t.release.complete(Unit)
        drain.join()

        assertTrue(t.cancelled)
        assertEquals(emptyList<Any>(), dao.getAll())
        assertEquals(emptySet<String>(), files.data.keys)
    }

    private fun account(id: String) =
        Account(id, id, AccountType.Audiobookshelf(host = "https://abs.example.test", username = "user-$id"))

    // beads_adagio-odkb / aqd3: another account asking for an unfinished download gets its own row from 0; the first
    // account's row keeps its place.
    @Test
    fun `odkb - another account re-requesting an unfinished book gets its own copy from zero`() = runTest {
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct", title = "B", status = DownloadStatus.FAILED,
                currentTime = 300.0, createdAt = 1, updatedAt = 1,
            ),
        )
        manager.download(account("other"), "book1")
        assertEquals(0.0, dao.getById("book1", "other")!!.currentTime, 1e-9)
        assertEquals(300.0, dao.getById("book1", "acct")!!.currentTime, 1e-9)
        assertEquals(DownloadStatus.FAILED, dao.getById("book1", "acct")!!.status)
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
        assertEquals(300.0, dao.getById("book1", "acct")!!.currentTime, 1e-9)
        assertEquals(DownloadStatus.QUEUED, dao.getById("book1", "acct")!!.status)
    }

    @Test
    fun `odkb - a complete download stays its owner's, files and place untouched`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0) // accountId = "acct", COMPLETE
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val before = dao.getById(recordId, "acct")!!
        manager.downloadEpisode(account("other"), "show1", "ep1")
        assertEquals(before, dao.getById(recordId, "acct"))
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    // beads_adagio-j7t6: two accounts can share an episode id (the same server added twice, two users). Finishing it
    // on one must not delete the other's download.
    @Test
    fun `j7t6 - finishing on account A keeps account B's download`() = runTest {
        seedEpisode("show1", "ep1", owner = "acct-b")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisode("acct-a", "show1", "ep1")

        assertEquals("acct-b", dao.getById(recordId, "acct-b")?.accountId)
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    @Test
    fun `j7t6 - finishing on the account that owns the download deletes it`() = runTest {
        seedEpisode("show1", "ep1", owner = "acct-a")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisode("acct-a", "show1", "ep1")

        assertNull(dao.getById(recordId, "acct-a"))
        assertTrue(!files.exists("/dl/$recordId.m4b"))
    }

    // No owner on record: we can't tell whose it is, so it is kept. A kept file costs space; a wrong delete loses it.
    @Test
    fun `j7t6 - a download with no owner on record is kept`() = runTest {
        seedEpisode("show1", "ep1", owner = "")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.deleteEpisode("acct-a", "show1", "ep1")

        assertEquals("", dao.getById(recordId, "")?.accountId)
        assertTrue(files.exists("/dl/$recordId.m4b"))
    }

    // beads_adagio-aqd3: A deleting (a tap in the list) removes only A's copy; B's copy and file stay.
    @Test
    fun `aqd3 - A deleting an episode leaves B's copy`() = runTest {
        seedEpisode("show1", "ep1", owner = "acct-b")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        files.append("/dl/a.m4b", byteArrayOf(1), 1)
        dao.upsert(
            AudiobookDownloadEntity(
                id = recordId, accountId = "acct-a", title = "E", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(listOf(AudiobookDownloadFile(0, "77", 0.0, 1800.0, "m4b", "/dl/a.m4b"))),
                createdAt = 2, updatedAt = 2,
            ),
        )

        manager.deleteEpisode("acct-a", "show1", "ep1")

        assertNull(dao.getById(recordId, "acct-a"))
        assertTrue(!files.exists("/dl/a.m4b"))
        assertEquals(DownloadStatus.COMPLETED, dao.getById(recordId, "acct-b")?.status)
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
        seedEpisode("show1", "ep1", owner = "acct-b", status = DownloadStatus.QUEUED)
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val (t, drain) = startTransfer()
        t.started.await()

        manager.deleteEpisode("acct-a", "show1", "ep1")

        assertTrue("B's transfer kept going", !t.cancelled)
        assertEquals("acct-b", dao.getById(recordId, "acct-b")?.accountId)
        t.release.complete(Unit)
        drain.join()
    }

    // B asks for the episode while A's cancelled transfer is still unwinding (the lock is held; requests don't take
    // it). The removal must not take B's fresh request with it.
    @Test
    fun `j7t6 - a request by another account while the cancel unwinds stays queued and is drained`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-a", status = DownloadStatus.QUEUED)
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val (t, drain) = startTransfer()
        t.onCancel = { manager.downloadEpisode(account("acct-b"), "show1", "ep1") }
        t.started.await()

        manager.deleteEpisode("acct-a", "show1", "ep1")
        t.release.complete(Unit)
        drain.join()

        assertTrue(t.cancelled)
        assertNull(dao.getById(recordId, "acct-a"))
        assertTrue("A's file went with A's copy", !files.exists("/dl/$recordId.m4b"))
        val row = dao.getById(recordId, "acct-b")
        assertEquals(DownloadStatus.QUEUED, row?.status)
        val drained = mutableListOf<String>()
        queue.drain(notify = {}) { r, _ -> drained += r.accountId; AudiobookDownloader.Outcome.Complete }
        assertEquals(listOf("acct-b"), drained)
    }

    // beads_adagio-grgw: the same account asks again while its delete runs, after the files went and before the row
    // does. The request must not be lost with the row: it waits for the delete, then queues a fresh copy.
    @Test
    fun `grgw - a re-request between the file delete and the row delete stays queued`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct")
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val scope = this
        lateinit var m: AudiobookDownloadManager
        var request: kotlinx.coroutines.Job? = null
        val requestMidDelete = object : AudiobookDownloadDao by dao {
            override suspend fun deleteById(id: String, accountId: String) {
                if (request == null) {
                    request = scope.launch { m.downloadEpisode(account("acct"), "show1", "ep1") }
                    kotlinx.coroutines.yield() // the request runs now, if nothing holds it back
                }
                dao.deleteById(id, accountId)
            }
        }
        m = AudiobookDownloadManager(mockk<Context>(), requestMidDelete, files, queue, absAccounts()).also { it.kick = {} }

        m.deleteEpisode("acct", "show1", "ep1")
        request!!.join()

        assertTrue(!files.exists("/dl/$recordId.m4b"))
        val row = dao.getById(recordId, "acct")
        assertEquals(DownloadStatus.QUEUED, row?.status)
        assertEquals("[]", row?.filesJson) // a fresh copy, not the deleted files
    }

    // beads_adagio-aqd3: each account has its own copy. Another account asking for the same episode gets its own row
    // (and its own files); the first account's copy, files and place are untouched.
    @Test
    fun `aqd3 - another account asking for an unfinished episode keeps the first account's copy and gets its own`() = runTest {
        seedEpisode("show1", "ep1", currentTime = 120.0, owner = "acct-a", status = DownloadStatus.QUEUED)
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")

        manager.downloadEpisode(account("acct-b"), "show1", "ep1")

        val rows = dao.getAll().filter { it.id == recordId }.associateBy { it.accountId }
        assertEquals(setOf("acct-a", "acct-b"), rows.keys)
        assertEquals(120.0, rows.getValue("acct-a").currentTime, 1e-9)
        assertEquals("/dl/$recordId.m4b", rows.getValue("acct-a").manifestFiles().single().localPath)
        assertTrue(files.exists("/dl/$recordId.m4b"))
        assertEquals(DownloadStatus.QUEUED, rows.getValue("acct-b").status)
        assertEquals(0.0, rows.getValue("acct-b").currentTime, 1e-9)
    }

    // The account is being removed while another account asks for the same episode: that account's request stays.
    @Test
    fun `aqd3 - deleteAllForAccount keeps another account's request made while the cancel unwinds`() = runTest {
        useInPlaceQueries()
        seedEpisode("show1", "ep1", owner = "acct-a", status = DownloadStatus.QUEUED)
        val recordId = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        val (t, drain) = startTransfer()
        t.onCancel = { manager.downloadEpisode(account("acct-b"), "show1", "ep1") }
        t.started.await()

        manager.deleteAllForAccount("acct-a")
        t.release.complete(Unit) // B's row is its own: this pass picks it up too
        drain.join()

        assertTrue(t.cancelled)
        val rows = dao.getAll().filter { it.id == recordId }
        assertEquals(listOf("acct-b"), rows.map { it.accountId })
        assertEquals(DownloadStatus.QUEUED, rows.single().status)
    }

    /** beads_adagio-7jhi: the car's lists show each download's saved cover: a book's by its id, an episode's by its show's. */
    @Test
    fun `saved covers are listed by account and book or show, only while their file is there`() = runTest {
        suspend fun row(id: String, owner: String, cover: String?, onDisk: Boolean = true) {
            if (cover != null && onDisk) files.append(cover, byteArrayOf(1), 1)
            dao.upsert(AudiobookDownloadEntity(id = id, accountId = owner, title = id, coverPath = cover, status = DownloadStatus.COMPLETED, createdAt = 1, updatedAt = 1))
        }
        row("book", "acct", "/dl/book.webp")
        row("book", "acct-b", "/dl/book-b.webp") // the same book in another account: its own cover
        row(AudiobookDownloadManager.episodeRecordId("show", "ep"), "acct", "/dl/show.webp")
        row("deleted-file", "acct", "/dl/gone.webp", onDisk = false)
        row("no-cover", "acct", null)

        assertEquals(
            mapOf(
                ("acct" to "book") to "file:/dl/book.webp",
                ("acct-b" to "book") to "file:/dl/book-b.webp",
                ("acct" to "show") to "file:/dl/show.webp",
            ),
            manager.observeCovers().first(),
        )
    }
}
