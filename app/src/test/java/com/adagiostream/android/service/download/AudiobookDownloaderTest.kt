package com.adagiostream.android.service.download

import androidx.room.Room
import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AbsMediaProgress
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import com.adagiostream.android.service.library.db.OwnerlessResult
import com.adagiostream.android.service.library.db.upsert
import com.adagiostream.android.service.library.db.DownloadStatus
import java.io.IOException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Audiobook download lifecycle coverage (beads_adagio-59p.1.6 TDD): manifest
 * creation from the plan, per-file download with file-granular resume, failure
 * handling, and deletion. Real in-memory Room DAO (Robolectric), in-memory
 * file store, scripted plan/file seams — no network, no WorkManager (matches
 * [TrackDownloaderTest]'s approach).
 */
@RunWith(RobolectricTestRunner::class)
class AudiobookDownloaderTest {

    private lateinit var db: NavidromeCacheDatabase
    private lateinit var dao: AudiobookDownloadDao
    private lateinit var files: FakeFileStore
    private var clock = 1_000L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NavidromeCacheDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.audiobookDownloadDao()
        files = FakeFileStore()
        // The manager's request makes the row; the downloader never does (beads_adagio-rsgs).
        kotlinx.coroutines.runBlocking { seed("acct1", place = 0.0) }
    }

    @After
    fun tearDown() = db.close()

    /** In-memory file store keyed by path. */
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

    private val plan = AudiobookDownloader.Plan(
        title = "My Book",
        author = "Author",
        duration = 400.0,
        files = listOf(
            AudiobookDownloadFile(index = 0, ino = "10", startOffset = 0.0, duration = 100.0, ext = "m4b"),
            AudiobookDownloadFile(index = 1, ino = "11", startOffset = 100.0, duration = 300.0, ext = "m4b"),
        ),
        chapters = listOf(AbsChapter(0, "Ch 0", 0.0, 400.0)),
    )

    private var planFetches = 0
    private val fetchedInos = mutableListOf<String>()

    private fun downloader(
        failIno: String? = null,
        withCover: Boolean = false,
    ) = AudiobookDownloader(
        dao = dao,
        files = files,
        fetchPlan = { planFetches++; plan },
        fetchFile = { file, dest ->
            fetchedInos += file.ino
            if (file.ino == failIno) throw IOException("network dropped")
            files.append(dest, ByteArray(64) { 1 }, 64)
        },
        fetchCover = if (withCover) {
            { dest -> files.append(dest, ByteArray(8) { 2 }, 8) }
        } else {
            null
        },
        now = { clock },
    )

    @Test
    fun `full download builds the manifest, fetches all files, marks completed`() = runTest {
        val outcome = downloader(withCover = true).download("book1", "acct1")

        assertTrue(outcome is AudiobookDownloader.Outcome.Complete)
        assertEquals(1, planFetches)
        assertEquals(listOf("10", "11"), fetchedInos)

        val row = dao.getById("book1", "acct1")!!
        assertEquals(DownloadStatus.COMPLETED, row.status)
        assertEquals("My Book", row.title)
        assertEquals("Author", row.author)
        assertEquals("acct1", row.accountId)
        assertNull(row.error)
        assertNotNull(row.coverPath)
        assertTrue(files.exists(row.coverPath!!))
        assertTrue(row.allFilesPresent(files))
        // Global offsets survived verbatim into the manifest.
        assertEquals(listOf(0.0, 100.0), row.manifestFiles().map { it.startOffset })
        assertEquals(plan.chapters, row.manifestChapters())
    }

    @Test
    fun `re-enqueue skips files already present (file-granular resume)`() = runTest {
        // First attempt fails on the second file — file 0 landed, file 1 did not.
        val first = downloader(failIno = "11").download("book1", "acct1")
        assertTrue(first is AudiobookDownloader.Outcome.Failed)
        val failedRow = dao.getById("book1", "acct1")!!
        assertEquals(DownloadStatus.FAILED, failedRow.status)
        assertEquals("network dropped", failedRow.error)
        assertNotNull(failedRow.manifestFiles()[0].localPath) // file 0 kept
        assertNull(failedRow.manifestFiles()[1].localPath)
        assertFalse(failedRow.allFilesPresent(files))

        // Retry: plan NOT re-fetched, only the missing file downloaded.
        fetchedInos.clear()
        val second = downloader().download("book1", "acct1")
        assertTrue(second is AudiobookDownloader.Outcome.Complete)
        assertEquals(1, planFetches) // manifest reuse — one plan fetch total
        assertEquals(listOf("11"), fetchedInos)
        assertTrue(dao.getById("book1", "acct1")!!.allFilesPresent(files))
    }

    @Test
    fun `a completed book with files on disk is a no-network no-op`() = runTest {
        downloader().download("book1", "acct1")
        fetchedInos.clear()

        val outcome = downloader().download("book1", "acct1")
        assertTrue(outcome is AudiobookDownloader.Outcome.Complete)
        assertEquals(1, planFetches)
        assertTrue(fetchedInos.isEmpty())
    }

    @Test
    fun `a failed partial file is deleted so retry re-fetches it whole`() = runTest {
        val partialWriter = AudiobookDownloader(
            dao = dao,
            files = files,
            fetchPlan = { plan },
            fetchFile = { file, dest ->
                files.append(dest, ByteArray(10) { 3 }, 10) // some bytes land…
                if (file.ino == "11") throw IOException("mid-file drop") // …then the link dies
            },
            now = { clock },
        )
        assertTrue(partialWriter.download("book1", "acct1") is AudiobookDownloader.Outcome.Failed)
        // No half-written file left for the present-check to trust.
        assertTrue(files.data.keys.none { it.contains("_11") })
    }

    @Test
    fun `plan failure marks the row failed`() = runTest {
        val d = AudiobookDownloader(
            dao = dao,
            files = files,
            fetchPlan = { throw IOException("server unreachable") },
            fetchFile = { _, _ -> },
            now = { clock },
        )
        assertTrue(d.download("book1", "acct1") is AudiobookDownloader.Outcome.Failed)
        val row = dao.getById("book1", "acct1")!!
        assertEquals(DownloadStatus.FAILED, row.status)
        assertEquals("server unreachable", row.error)
    }

    @Test
    fun `removeAudiobookDownload deletes files, cover and the manifest row`() = runTest {
        downloader(withCover = true).download("book1", "acct1")
        assertTrue(files.data.isNotEmpty())

        removeAudiobookDownload("book1", "acct1", dao, files)
        assertNull(dao.getById("book1", "acct1"))
        assertTrue(files.data.isEmpty())
    }

    @Test
    fun `8no - remove deletes a file whose manifest upsert was cancelled`() = runTest {
        lateinit var job: Job
        // In-memory Room doesn't hit a cancellation check here; on device the
        // upsert's dispatcher hop does — model that with a yield.
        val cancellableDao = object : AudiobookDownloadDao by dao {
            override suspend fun setFiles(id: String, accountId: String, filesJson: String, updatedAt: Long): Int {
                kotlinx.coroutines.yield()
                return dao.setFiles(id, accountId, filesJson, updatedAt)
            }
        }
        val d = AudiobookDownloader(
            dao = cancellableDao,
            files = files,
            fetchPlan = { plan },
            fetchFile = { file, dest ->
                files.append(dest, ByteArray(64) { 1 }, 64)
                // Lands after fetchFile returns, before the per-file manifest upsert.
                if (file.ino == "11") job.cancel()
            },
            now = { clock },
        )
        job = launch { d.download("book1", "acct1") }
        job.join()
        // Precondition: file 11 is whole on disk but the manifest doesn't point at it.
        assertNull(dao.getById("book1", "acct1")!!.manifestFiles()[1].localPath)
        assertEquals(2, files.data.size)

        removeAudiobookDownload("book1", "acct1", dao, files)
        assertNull(dao.getById("book1", "acct1"))
        assertTrue(files.data.keys.toString(), files.data.isEmpty())
    }

    @Test
    fun `8no - remove deletes a partial cover left by a cancel mid-fetch`() = runTest {
        lateinit var job: Job
        val d = AudiobookDownloader(
            dao = dao,
            files = files,
            fetchPlan = { plan },
            fetchFile = { _, dest -> files.append(dest, ByteArray(64) { 1 }, 64) },
            fetchCover = { dest ->
                files.append(dest, ByteArray(4) { 2 }, 4)
                job.cancel()
                kotlinx.coroutines.yield() // cancelled mid-transfer
            },
            now = { clock },
        )
        job = launch { d.download("book1", "acct1") }
        job.join()
        // Precondition: a partial cover on disk, never recorded on the row.
        assertNull(dao.getById("book1", "acct1")!!.coverPath)
        assertEquals(1, files.data.size)

        removeAudiobookDownload("book1", "acct1", dao, files)
        assertNull(dao.getById("book1", "acct1"))
        assertTrue(files.data.keys.toString(), files.data.isEmpty())
    }

    // ---- beads_adagio-grgw: old-name partials from a download running at the update to per-account names ----

    /** A partial under the name every download had before aqd3, which no row records. */
    private fun oldPartial(name: String) = files.append(name, ByteArray(16) { 9 }, 16)

    @Test
    fun `grgw - remove sweeps an old-name partial file and cover that no row records`() = runTest {
        seed("acct1", place = 0.0, withManifest = true)
        oldPartial("abs_book1_11.m4b")
        oldPartial("abs_book1_cover.webp")

        removeAudiobookDownload("book1", "acct1", dao, files)

        assertNull(dao.getById("book1", "acct1"))
        assertTrue(files.data.keys.toString(), files.data.isEmpty())
    }

    @Test
    fun `grgw - finishing the download sweeps the old-name partial`() = runTest {
        seed("acct1", place = 0.0, withManifest = true)
        oldPartial("abs_book1_11.m4b")

        assertEquals(AudiobookDownloader.Outcome.Complete, downloader().download("book1", "acct1"))

        assertEquals(setOf("abs_acct1_book1_10.m4b", "abs_acct1_book1_11.m4b"), files.data.keys)
    }

    @Test
    fun `grgw - an old-name file another row records is kept`() = runTest {
        // From before aqd3, kept apart with no owner because acct1 has its own copy (beads_adagio-m4no).
        val legacy = plan.files.map { it.copy(localPath = "abs_book1_${it.ino}.m4b") }
        legacy.forEach { files.append(it.localPath!!, ByteArray(64) { 7 }, 64) }
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "", title = "B", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(legacy), createdAt = 1, updatedAt = 1,
            ),
        )
        seed("acct1", place = 0.0, withManifest = true)

        assertEquals(AudiobookDownloader.Outcome.Complete, downloader().download("book1", "acct1"))
        removeAudiobookDownload("book1", "acct1", dao, files)

        assertEquals(legacy.map { it.localPath!! }.toSet(), files.data.keys)
        assertTrue(dao.getById("book1", "")!!.allFilesPresent(files))
    }

    // An old name can read like another download's new one: record `a_b`'s old name for inode `c` is
    // `abs_a_b_c.mp3`, the new name of account `a`'s record `b`. That one may be mid-download, so unrecorded.
    @Test
    fun `grgw - the sweep never deletes another download's file`() = runTest {
        val file = AudiobookDownloadFile(index = 0, ino = "c", startOffset = 0.0, duration = 10.0, ext = "mp3")
        dao.upsert(
            AudiobookDownloadEntity(
                id = "a_b", accountId = "acct1", title = "X", status = DownloadStatus.FAILED,
                filesJson = encodeManifestFiles(listOf(file)), createdAt = 1, updatedAt = 1,
            ),
        )
        dao.upsert(
            AudiobookDownloadEntity(
                id = "b", accountId = "a", title = "Y", status = DownloadStatus.DOWNLOADING,
                filesJson = encodeManifestFiles(listOf(file)), createdAt = 1, updatedAt = 1,
            ),
        )
        val inProgress = DownloadPaths.audiobookFileName("a", "b", "c", "mp3")
        assertEquals("abs_a_b_c.mp3", inProgress)
        files.append(inProgress, ByteArray(8) { 1 }, 8)

        removeAudiobookDownload("a_b", "acct1", dao, files)

        assertNull(dao.getById("a_b", "acct1"))
        assertTrue(files.exists(inProgress))
    }

    @Test
    fun `worker copyBody - cancelled during a blocking read appends nothing`() = runTest {
        val files = FakeFileStore()
        lateinit var job: Job
        val input = object : java.io.InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            var served = false
            override fun read(b: ByteArray): Int {
                if (served) return -1
                served = true
                job.cancel() // delete-mid-download lands while the read blocks
                return 1024
            }
        }
        job = launch { AudiobookDownloadWorker.copyBody(input, "book/0.m4b", files) }
        job.join()

        assertTrue(job.isCancelled)
        assertFalse(files.exists("book/0.m4b"))
    }


    @Test
    fun `odkb - a fresh manifest for the same account keeps its place`() = runTest {
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct1", title = "B", status = DownloadStatus.QUEUED,
                currentTime = 300.0, createdAt = 1, updatedAt = 1,
            ),
        )
        downloader().download("book1", "acct1")
        assertEquals(300.0, dao.getById("book1", "acct1")!!.currentTime, 1e-9)
    }

    // ---- beads_adagio-cmk6: the downloader writes only the download fields ----

    // ---- beads_adagio-z79a: a download keeps the user's server place ----------------------------------------------

    private fun placed(place: () -> AbsMediaProgress?) = AudiobookDownloader(
        dao = dao,
        files = files,
        fetchPlan = { plan },
        fetchFile = { _, dest -> files.append(dest, ByteArray(64) { 1 }, 64) },
        fetchPlace = place,
        placeUser = "hash-a",
        now = { clock },
    )

    @Test
    fun `z79a - a download keeps the server place, its time and whose it is`() = runTest {
        clock = 9_000L
        placed { AbsMediaProgress(currentTime = 120.0, lastUpdate = 5_000L) }.download("book1", "acct1")

        val row = dao.getById("book1", "acct1")!!
        assertEquals(DownloadStatus.COMPLETED, row.status)
        assertEquals(120.0, row.currentTime, 1e-9)
        assertEquals("hash-a", row.placeUser)
        assertEquals(5_000L, row.placeAt) // the server's time, not the download's

        // The offline open sees it as the user's timed place.
        val offline = manager().completeBook("acct1", "book1")!!
        assertEquals(120.0, offline.currentTime, 1e-9)
        assertEquals(5_000L, offline.placeAt)
    }

    @Test
    fun `z79a - an item finished at download time keeps place 0, as the online start`() = runTest {
        placed { AbsMediaProgress(currentTime = 400.0, isFinished = true, lastUpdate = 5_000L) }.download("book1", "acct1")

        val row = dao.getById("book1", "acct1")!!
        assertEquals(0.0, row.currentTime, 1e-9)
        assertEquals(5_000L, row.placeAt)
    }

    @Test
    fun `z79a - a place from before v5, with no time, is kept`() = runTest {
        seed("acct1", place = 75.0) // v4 row: no placeUser, no placeAt
        clock = 9_000L // the download's own writes: now, after the server's place
        placed { AbsMediaProgress(currentTime = 120.0, lastUpdate = 5_000L) }.download("book1", "acct1")

        val row = dao.getById("book1", "acct1")!!
        assertEquals(75.0, row.currentTime, 1e-9)
        assertNull(row.placeAt)
    }

    @Test
    fun `z79a - a later place of the user's own on this phone is kept`() = runTest {
        dao.updateCurrentTime("book1", "acct1", "hash-a", 200.0, 6_000L)
        placed { AbsMediaProgress(currentTime = 120.0, lastUpdate = 5_000L) }.download("book1", "acct1")

        val row = dao.getById("book1", "acct1")!!
        assertEquals(200.0, row.currentTime, 1e-9)
        assertEquals(6_000L, row.placeAt)
    }

    @Test
    fun `z79a - a newer server place replaces an older own one, and any of another user`() = runTest {
        dao.updateCurrentTime("book1", "acct1", "hash-a", 200.0, 4_000L)
        placed { AbsMediaProgress(currentTime = 120.0, lastUpdate = 5_000L) }.download("book1", "acct1")
        assertEquals(120.0, dao.getById("book1", "acct1")!!.currentTime, 1e-9)

        dao.updateCurrentTime("book1", "acct1", "hash-b", 300.0, 8_000L) // another user on the account
        dao.setDownloadStatus("book1", "acct1", DownloadStatus.QUEUED, null, 8_000L)
        placed { AbsMediaProgress(currentTime = 130.0, lastUpdate = 7_000L) }.download("book1", "acct1")
        val row = dao.getById("book1", "acct1")!!
        assertEquals(130.0, row.currentTime, 1e-9)
        assertEquals("hash-a", row.placeUser)
    }

    @Test
    fun `z79a - no server place, or a failed read, still completes and keeps no place`() = runTest {
        placed { null }.download("book1", "acct1")
        assertEquals(DownloadStatus.COMPLETED, dao.getById("book1", "acct1")!!.status)
        assertEquals(0.0, dao.getById("book1", "acct1")!!.currentTime, 1e-9)

        dao.setDownloadStatus("book1", "acct1", DownloadStatus.QUEUED, null, clock)
        val outcome = placed { throw IOException("offline") }.download("book1", "acct1")
        assertTrue(outcome is AudiobookDownloader.Outcome.Complete)
        assertNull(dao.getById("book1", "acct1")!!.placeAt)
    }

    private suspend fun seed(
        owner: String,
        place: Double,
        status: String = DownloadStatus.QUEUED,
        withManifest: Boolean = false,
    ) = dao.upsert(
        AudiobookDownloadEntity(
            id = "book1", accountId = owner, title = "B", status = status,
            filesJson = if (withManifest) encodeManifestFiles(plan.files) else "[]",
            currentTime = place, createdAt = 1, updatedAt = 1,
        ),
    )

    private fun manager(vararg absAccounts: String) =
        AudiobookDownloadManager(io.mockk.mockk(), dao, files, AudiobookDownloadQueue(dao), absAccounts(*absAccounts)).also { it.kick = {} }

    private fun account(id: String) = com.adagiostream.android.model.Account(
        id, id, com.adagiostream.android.model.AccountType.Audiobookshelf(host = "https://abs.example.test", username = "user-$id"),
    )

    /** A downloader whose first file lands [meanwhile] — something another part of the app does mid-download. */
    private fun downloaderWhile(meanwhile: suspend () -> Unit) = AudiobookDownloader(
        dao = dao,
        files = files,
        fetchPlan = { planFetches++; plan },
        fetchFile = { file, dest ->
            fetchedInos += file.ino
            files.append(dest, ByteArray(64) { 1 }, 64)
            if (file.ino == "10") meanwhile()
        },
        now = { clock },
    )

    @Test
    fun `cmk6 - a place saved while the book downloads is kept`() = runTest {
        seed("acct1", place = 10.0)
        val outcome = downloaderWhile { dao.updateCurrentTime("book1", "acct1", "", 120.0, 2) }.download("book1", "acct1")
        assertTrue(outcome is AudiobookDownloader.Outcome.Complete)
        assertEquals(120.0, dao.getById("book1", "acct1")!!.currentTime, 1e-9)
    }

    @Test
    fun `cmk6 - the resume path (manifest present) keeps a place saved meanwhile`() = runTest {
        seed("acct1", place = 10.0, withManifest = true)
        downloaderWhile { dao.updateCurrentTime("book1", "acct1", "", 120.0, 2) }.download("book1", "acct1")
        val row = dao.getById("book1", "acct1")!!
        assertEquals(0, planFetches)
        assertEquals(DownloadStatus.COMPLETED, row.status)
        assertEquals(120.0, row.currentTime, 1e-9)
    }

    // ---- beads_adagio-aqd3: each account has its own copy ----

    @Test
    fun `aqd3 - another account asking mid-download gets its own row, and this download carries on`() = runTest {
        val outcome = downloaderWhile { manager().download(account("acct2"), "book1") }.download("book1", "acct1")
        assertEquals(AudiobookDownloader.Outcome.Complete, outcome)
        assertEquals(listOf("10", "11"), fetchedInos)
        assertEquals(DownloadStatus.COMPLETED, dao.getById("book1", "acct1")!!.status)
        val theirs = dao.getById("book1", "acct2")!!
        assertEquals(DownloadStatus.QUEUED, theirs.status) // left for acct2's own pass
        assertEquals("[]", theirs.filesJson)
        assertEquals(0.0, theirs.currentTime, 1e-9)
    }

    @Test
    fun `aqd3 - a download for one account never writes another account's row`() = runTest {
        for (withManifest in listOf(false, true)) {
            seed("acct2", place = 40.0, withManifest = withManifest)
            val before = dao.getById("book1", "acct2")
            assertEquals(AudiobookDownloader.Outcome.Complete, downloader().download("book1", "acct1"))
            assertEquals(before, dao.getById("book1", "acct2"))
            seed("acct1", place = 0.0)
        }
    }

    @Test
    fun `cmk6 - a request racing a place save keeps the newer place`() = runTest {
        for (episode in listOf(false, true)) {
            val id = if (episode) AudiobookDownloadManager.episodeRecordId("book1", "ep1") else "book1"
            dao.upsert(AudiobookDownloadEntity(id = id, accountId = "acct1", title = "B", status = DownloadStatus.FAILED, currentTime = 10.0, createdAt = 1, updatedAt = 1))
            // The save lands between the manager's read and its write.
            val racing = object : AudiobookDownloadDao by dao {
                override suspend fun getById(id: String, accountId: String) =
                    dao.getById(id, accountId).also { dao.updateCurrentTime(id, "acct1", "", 99.0, 2) }
            }
            val m = AudiobookDownloadManager(io.mockk.mockk(), racing, files, AudiobookDownloadQueue(racing), absAccounts()).also { it.kick = {} }
            if (episode) m.downloadEpisode(account("acct1"), "book1", "ep1") else m.download(account("acct1"), "book1")
            val row = dao.getById(id, "acct1")!!
            assertEquals(DownloadStatus.QUEUED, row.status)
            assertEquals(99.0, row.currentTime, 1e-9)
        }
    }

    private suspend fun drainFor(accountId: String) = AudiobookDownloadWorker.drainActive(
        activeId = accountId, api = io.mockk.mockk(), queue = AudiobookDownloadQueue(dao), dao = dao,
        runAttemptCount = 0, notify = {},
    ) { row, _, _ -> downloader().download(row.id, row.accountId) }

    @Test
    fun `aqd3 - another account asking for a complete download with a missing file gets its own copy`() = runTest {
        seed("acct1", place = 200.0, status = DownloadStatus.COMPLETED, withManifest = true) // no files on disk
        val before = dao.getById("book1", "acct1")
        manager().download(account("acct2"), "book1") // only the active account can ask
        assertEquals(androidx.work.ListenableWorker.Result.success(), drainFor("acct2"))
        val theirs = dao.getById("book1", "acct2")!!
        assertEquals(DownloadStatus.COMPLETED, theirs.status)
        assertEquals(0.0, theirs.currentTime, 1e-9)
        assertTrue(theirs.allFilesPresent(files))
        assertEquals(before, dao.getById("book1", "acct1")) // acct1's row, place and status as they were
    }

    @Test
    fun `cmk6 - a complete download stays as it is when another account asks`() = runTest {
        downloader().download("book1", "acct1")
        dao.updateCurrentTime("book1", "acct1", "", 200.0, 2)
        val before = dao.getById("book1", "acct1")!!
        manager().download(account("acct2"), "book1")
        assertEquals(before, dao.getById("book1", "acct1"))
        assertEquals(DownloadStatus.QUEUED, dao.getById("book1", "acct2")!!.status)
    }

    @Test
    fun `aqd3 - A then B then A keeps each account's own place`() = runTest {
        seed("acct1", place = 50.0)
        manager().download(account("acct2"), "book1")
        dao.updateCurrentTime("book1", "acct2", "", 30.0, 2)
        manager().download(account("acct1"), "book1")
        assertEquals(50.0, dao.getById("book1", "acct1")!!.currentTime, 1e-9)
        assertEquals(30.0, dao.getById("book1", "acct2")!!.currentTime, 1e-9)
    }

    // Two accounts' copies never share a file, also when the first copy was made before aqd3 under the old names.
    @Test
    fun `aqd3 - another account's download, offline play and delete leave the first account's copy and files alone`() = runTest {
        val legacy = plan.files.map { it.copy(localPath = "abs_book1_${it.ino}.m4b") }
        legacy.forEach { files.append(it.localPath!!, ByteArray(64) { 7 }, 64) }
        dao.upsert(
            AudiobookDownloadEntity(
                id = "book1", accountId = "acct1", title = "B", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(legacy), currentTime = 75.0, createdAt = 1, updatedAt = 1,
            ),
        )
        val before = dao.getById("book1", "acct1")
        val m = manager()

        m.download(account("acct2"), "book1")
        assertEquals(androidx.work.ListenableWorker.Result.success(), drainFor("acct2"))

        val theirs = dao.getById("book1", "acct2")!!
        assertTrue(theirs.manifestFiles().all { it.localPath!!.startsWith("abs_acct2_book1_") })
        assertTrue(theirs.allFilesPresent(files))
        assertEquals(before, dao.getById("book1", "acct1"))
        legacy.forEach { assertTrue(files.data.getValue(it.localPath!!).all { b -> b == 7.toByte() }) }

        // Offline playback: each account plays its own copy.
        val mine = m.completeBook("acct1", "book1")!!
        val other = m.completeBook("acct2", "book1")!!
        assertTrue(mine.timeline.files.all { it.contentUrl.contains("abs_book1_") })
        assertTrue(other.timeline.files.all { it.contentUrl.contains("abs_acct2_book1_") })
        assertEquals(75.0, mine.currentTime, 1e-9)
        assertEquals(0.0, other.currentTime, 1e-9)

        m.delete("acct2", "book1")
        assertNull(dao.getById("book1", "acct2"))
        assertEquals(before, dao.getById("book1", "acct1"))
        assertEquals(legacy.map { it.localPath!! }.toSet(), files.data.keys)
    }

    // ---- beads_adagio-rsgs ----

    @Test
    fun `rsgs - a row that is gone is not made again and nothing is fetched`() = runTest {
        val outcome = downloader().download("gone", "acct1")
        assertEquals(AudiobookDownloader.Outcome.RowGone, outcome)
        assertNull(dao.getById("gone", "acct1"))
        assertEquals(0, planFetches)
        assertTrue(fetchedInos.isEmpty())
    }

    @Test
    fun `rsgs - a delete between files stops the download before its next fetch`() = runTest {
        var deleted = false
        val deleteAfterFirstFile = object : AudiobookDownloadDao by dao {
            override suspend fun setFiles(id: String, accountId: String, filesJson: String, updatedAt: Long): Int =
                dao.setFiles(id, accountId, filesJson, updatedAt).also {
                    if (!deleted) { deleted = true; dao.deleteById(id, accountId) }
                }
        }
        val d = AudiobookDownloader(
            dao = deleteAfterFirstFile,
            files = files,
            fetchPlan = { plan },
            fetchFile = { file, dest -> fetchedInos += file.ino; files.append(dest, ByteArray(64) { 1 }, 64) },
            now = { clock },
        )
        assertEquals(AudiobookDownloader.Outcome.RowGone, d.download("book1", "acct1"))
        assertEquals(listOf("10"), fetchedInos) // file 11 never fetched
        assertNull(dao.getById("book1", "acct1"))
    }

    @Test
    fun `rsgs - a same-owner re-tap mid-download shows Downloading again at the next file`() = runTest {
        val statusAtFile = mutableMapOf<String, String>()
        val d = AudiobookDownloader(
            dao = dao,
            files = files,
            fetchPlan = { plan },
            fetchFile = { file, dest ->
                statusAtFile[file.ino] = dao.getById("book1", "acct1")!!.status
                files.append(dest, ByteArray(64) { 1 }, 64)
                if (file.ino == "10") manager().download(account("acct1"), "book1")
            },
            now = { clock },
        )
        assertEquals(AudiobookDownloader.Outcome.Complete, d.download("book1", "acct1"))
        assertEquals(DownloadStatus.DOWNLOADING, statusAtFile["11"])
        assertEquals(DownloadStatus.COMPLETED, dao.getById("book1", "acct1")!!.status)
    }

    @Test
    fun `aqd3 - another account asking for a complete episode with a missing file gets its own copy`() = runTest {
        dao.deleteById("book1", "acct1") // only the episode in the queue
        val id = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        dao.upsert(
            AudiobookDownloadEntity(
                id = id, accountId = "acct1", title = "E", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(plan.files.take(1)), currentTime = 200.0, createdAt = 1, updatedAt = 1,
            ),
        )
        val before = dao.getById(id, "acct1")
        manager().downloadEpisode(account("acct2"), "show1", "ep1")
        assertEquals(androidx.work.ListenableWorker.Result.success(), drainFor("acct2"))
        val theirs = dao.getById(id, "acct2")!!
        assertEquals(DownloadStatus.COMPLETED, theirs.status)
        assertEquals(0.0, theirs.currentTime, 1e-9)
        assertTrue(theirs.allFilesPresent(files))
        assertEquals(1, planFetches) // its own manifest, fetched for it
        assertEquals(before, dao.getById(id, "acct1"))
    }
    // ---- beads_adagio-15sp: the account's own delete also removes the ownerless copy kept apart for it ----

    /** [id] from before aqd3 with no owner, its files under the old names, which the downloader no longer writes. */
    private suspend fun seedOwnerless(id: String): Set<String> {
        val legacy = plan.files.map { it.copy(localPath = "abs_${id}_${it.ino}.m4b") }
        legacy.forEach { files.append(it.localPath!!, ByteArray(64) { 7 }, 64) }
        files.append("abs_${id}_cover.webp", ByteArray(4) { 7 }, 4)
        dao.upsert(
            AudiobookDownloadEntity(
                id = id, accountId = "", title = "Old", status = DownloadStatus.COMPLETED, filesJson = encodeManifestFiles(legacy),
                coverPath = "abs_${id}_cover.webp", createdAt = 1, updatedAt = 1,
            ),
        )
        return legacy.map { it.localPath!! }.toSet() + "abs_${id}_cover.webp"
    }

    private suspend fun seedOwn(id: String, owner: String) {
        val own = plan.files.map { it.copy(localPath = DownloadPaths.audiobookFileName(owner, id, it.ino, it.ext)) }
        own.forEach { files.append(it.localPath!!, ByteArray(8) { 1 }, 8) }
        dao.upsert(
            AudiobookDownloadEntity(
                id = id, accountId = owner, title = "Own", status = DownloadStatus.COMPLETED,
                filesJson = encodeManifestFiles(own), createdAt = 2, updatedAt = 2,
            ),
        )
    }

    @Test
    fun `15sp - deleting its own copy also removes the ownerless one kept apart for it, which never comes back`() = runTest {
        val episode = AudiobookDownloadManager.episodeRecordId("show1", "ep1")
        for (id in listOf("book1", episode)) {
            seedOwnerless(id)
            seedOwn(id, "acct1")
            assertEquals(0, dao.giveOwnerlessTo("acct1").given) // precondition: kept apart

            val m = manager("acct1")
            if (id == episode) m.deleteEpisode("acct1", "show1", "ep1") else m.delete("acct1", id)

            assertNull(dao.getById(id, "acct1"))
            assertNull(dao.getById(id, ""))
            assertTrue(files.data.keys.toString(), files.data.isEmpty())
            assertEquals(OwnerlessResult(given = 0, kept = 0), dao.giveOwnerlessTo("acct1"))
        }
    }

    @Test
    fun `15sp - a kept-apart row whose files went with a crash is removed on the next delete`() = runTest {
        seedOwnerless("book1").forEach { files.delete(it) } // crashed after its files, before its row
        seedOwn("book1", "acct1")

        manager("acct1").delete("acct1", "book1")

        assertEquals(emptyList<AudiobookDownloadEntity>(), dao.getAll())
        assertTrue(files.data.keys.toString(), files.data.isEmpty())
    }

    @Test
    fun `15sp - other copies stay - another account's, another item's, and an ownerless one not kept apart for it`() = runTest {
        // Two Audiobookshelf accounts: nobody can tell whose the ownerless copy is, so it isn't kept apart for acct1.
        val nobodys = seedOwnerless("book1")
        seedOwn("book1", "acct1")
        seedOwn("book1", "acct2")
        manager("acct1", "acct2").delete("acct1", "book1")
        assertNotNull(dao.getById("book1", ""))
        assertNotNull(dao.getById("book1", "acct2"))
        assertTrue(files.data.keys.containsAll(nobodys))

        // The only Audiobookshelf account: another account's copy and another item's ownerless copy stay.
        val otherItem = seedOwnerless("book2")
        seedOwn("book1", "acct1")
        manager("acct1").delete("acct1", "book1")
        assertNull(dao.getById("book1", ""))
        assertTrue(dao.getById("book1", "acct2")!!.allFilesPresent(files))
        assertTrue(dao.getById("book2", "")!!.allFilesPresent(files))
        assertTrue(files.data.keys.containsAll(otherItem))
    }

    @Test
    fun `15sp - with no copy of its own nothing is kept apart for it, so the ownerless one stays`() = runTest {
        dao.deleteById("book1", "acct1")
        val legacy = seedOwnerless("book1")
        manager("acct1").delete("acct1", "book1")
        assertNotNull(dao.getById("book1", ""))
        assertEquals(legacy, files.data.keys)
    }

    @Test
    fun `15sp - Delete All removes ownerless rows and their files too`() = runTest {
        seedOwnerless("book1")
        seedOwnerless("book2")
        seedOwn("book1", "acct1")
        manager("acct1").deleteAll()
        assertEquals(emptyList<AudiobookDownloadEntity>(), dao.getAll())
        assertTrue(files.data.keys.toString(), files.data.isEmpty())
    }
}

/** Accounts whose Audiobookshelf ones are [ids], as the download manager reads them. */
internal fun absAccounts(vararg ids: String): dagger.Lazy<com.adagiostream.android.service.account.AccountRepository> {
    val list = ids.map {
        com.adagiostream.android.model.Account(it, it, com.adagiostream.android.model.AccountType.Audiobookshelf(host = "https://abs.example.test", username = "u"))
    }
    val repo = object : com.adagiostream.android.service.account.AccountRepository {
        override val accounts = kotlinx.coroutines.flow.MutableStateFlow(list)
    }
    return dagger.Lazy { repo }
}
