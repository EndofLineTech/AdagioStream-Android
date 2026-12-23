package com.adagiostream.android.service.library.db

import androidx.room.Room
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * AudiobookDownloadDao CRUD coverage on an in-memory Room database
 * (beads_adagio-59p.1.6). Robolectric provides the SQLite engine on the JVM.
 */
@RunWith(RobolectricTestRunner::class)
class AudiobookDownloadDaoTest {

    private lateinit var db: NavidromeCacheDatabase
    private lateinit var dao: AudiobookDownloadDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NavidromeCacheDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.audiobookDownloadDao()
    }

    @After
    fun tearDown() = db.close()

    private fun row(id: String = "book1") = AudiobookDownloadEntity(
        id = id,
        accountId = "acct1",
        title = "My Book",
        author = "Author",
        coverPath = "/dl/cover.webp",
        duration = 400.0,
        status = DownloadStatus.DOWNLOADING,
        filesJson = """[{"index":0,"ino":"42","startOffset":0.0,"duration":100.0}]""",
        chaptersJson = """[{"id":0,"title":"Ch 0","start":0.0,"end":90.0}]""",
        currentTime = 12.5,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    @Test
    fun `upsert then getById round-trips the manifest row`() = runTest {
        dao.upsert(row())
        val read = dao.getById("book1", "acct1")!!
        assertEquals(row(), read)
    }

    @Test
    fun `upsert replaces on the same id`() = runTest {
        dao.upsert(row())
        dao.upsert(row().copy(status = DownloadStatus.COMPLETED, updatedAt = 2_000L))
        assertEquals(DownloadStatus.COMPLETED, dao.getById("book1", "acct1")!!.status)
        assertEquals(1, dao.getAll().size)
    }

    @Test
    fun `updateCurrentTime persists the offline resume cache`() = runTest {
        dao.upsert(row())
        dao.updateCurrentTime("book1", row().accountId, 250.0, 3_000L)
        val read = dao.getById("book1", "acct1")!!
        assertEquals(250.0, read.currentTime, 1e-9)
        assertEquals(3_000L, read.updatedAt)
    }

    @Test
    fun `updateCurrentTime leaves a book downloaded by another account alone`() = runTest {
        dao.upsert(row())
        dao.updateCurrentTime("book1", "acct2", 250.0, 3_000L)
        assertEquals(row(), dao.getById("book1", "acct1"))
    }

    @Test
    fun `clearPlaces forgets every place and keeps the downloads`() = runTest {
        dao.upsert(row())
        dao.upsert(row("book2").copy(accountId = "acct2", currentTime = 99.0))
        dao.clearPlaces()
        assertEquals(listOf(row().copy(currentTime = 0.0), row("book2").copy(accountId = "acct2", currentTime = 0.0)), dao.getAll().sortedBy { it.id })
    }

    @Test
    fun `deleteById removes the row`() = runTest {
        dao.upsert(row())
        dao.deleteById("book1", "acct1")
        assertNull(dao.getById("book1", "acct1"))
    }

    @Test
    fun `insertOrRequestDownload makes a missing row and re-queues an existing one`() = runTest {
        dao.insertOrRequestDownload(row().copy(status = DownloadStatus.QUEUED, currentTime = 0.0))
        assertEquals(DownloadStatus.QUEUED, dao.getById("book1", "acct1")!!.status)

        dao.upsert(row().copy(status = DownloadStatus.FAILED, error = "HTTP 500"))
        dao.insertOrRequestDownload(row().copy(title = "Stub", status = DownloadStatus.QUEUED, currentTime = 0.0, updatedAt = 2_000L))
        val read = dao.getById("book1", "acct1")!!
        assertEquals(DownloadStatus.QUEUED, read.status)
        assertNull(read.error)
        assertEquals("My Book", read.title) // the existing manifest is kept
        assertEquals(12.5, read.currentTime, 1e-9) // same account: its place is kept
    }

    // beads_adagio-aqd3: one row per account, and every write and delete keeps to its account's row.
    @Test
    fun `each account has its own row of an item, and requests and deletes keep to it`() = runTest {
        dao.upsert(row())
        dao.insertOrRequestDownload(row().copy(accountId = "acct2", title = "Stub", status = DownloadStatus.QUEUED, currentTime = 0.0, filesJson = "[]"))
        assertEquals(row(), dao.getById("book1", "acct1"))
        assertEquals("Stub", dao.getById("book1", "acct2")!!.title)

        dao.requestDownload("book1", "acct2", 2_000L)
        dao.updateStatus("book1", "acct2", DownloadStatus.FAILED, 2_000L)
        dao.deleteById("book1", "acct2")
        assertNull(dao.getById("book1", "acct2"))
        assertEquals(listOf(row()), dao.getAll())
    }

    // beads_adagio-m4no: rows from before aqd3 have no owner; the only ABS account gets them.
    @Test
    fun `ownerless rows go to the account as they are, other accounts' rows stay`() = runTest {
        dao.upsert(row().copy(accountId = ""))
        dao.upsert(row("ep").copy(accountId = "", status = DownloadStatus.QUEUED))
        dao.upsert(row("other").copy(accountId = "acct2"))

        assertEquals(OwnerlessResult(given = 2, kept = 0), dao.giveOwnerlessTo("acct1"))
        assertEquals(row(), dao.getById("book1", "acct1")) // same files, cover, place, status
        assertEquals(row("ep").copy(status = DownloadStatus.QUEUED), dao.getById("ep", "acct1"))
        assertEquals(row("other").copy(accountId = "acct2"), dao.getById("other", "acct2"))
        assertEquals(3, dao.getAll().size)
    }

    @Test
    fun `the account's own row of an item is kept, and the ownerless one stays as it was`() = runTest {
        val own = row().copy(title = "Own copy", currentTime = 99.0)
        val ownerless = row().copy(accountId = "", filesJson = "[]")
        dao.upsert(own)
        dao.upsert(ownerless)

        assertEquals(OwnerlessResult(given = 0, kept = 1), dao.giveOwnerlessTo("acct1"))
        assertEquals(own, dao.getById("book1", "acct1"))
        assertEquals(ownerless, dao.getById("book1", ""))
    }

    @Test
    fun `giving ownerless rows again changes nothing`() = runTest {
        dao.upsert(row())
        dao.upsert(row().copy(accountId = ""))
        dao.upsert(row("book2").copy(accountId = ""))
        dao.giveOwnerlessTo("acct1")
        val after = dao.getAll().toSet()

        assertEquals(OwnerlessResult(given = 0, kept = 1), dao.giveOwnerlessTo("acct1"))
        assertEquals(after, dao.getAll().toSet())
        assertEquals(3, after.size)
    }
}
