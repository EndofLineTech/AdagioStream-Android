package com.adagiostream.android.service.download

import androidx.room.Room
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.db.DownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import com.adagiostream.android.service.navidrome.Track
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files

/**
 * Download path traversal guards (beads_adagio-ir7.9, port of iOS gnm.2 + gnm.5):
 * component allowlist, legacy-filename pins, containment on every store op,
 * stored-path resolver, and the empty-id no-retry-loop rule.
 */
@RunWith(RobolectricTestRunner::class)
class DownloadPathSafetyTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var base: File
    private lateinit var internal: File
    private lateinit var outside: File
    private lateinit var store: AppFileDownloadStore
    private lateinit var db: NavidromeCacheDatabase

    @Before
    fun setUp() {
        base = File(tmp.root, "files/Music/downloads")
        outside = tmp.newFolder("outside")
        internal = File(tmp.root, "data/files/downloads")
        store = AppFileDownloadStore { listOf(base, internal) }
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), NavidromeCacheDatabase::class.java)
            .allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    // ---- component allowlist --------------------------------------------

    private fun rejects(block: () -> Unit) {
        assertThrows(UnsafeDownloadPathException::class.java) { block() }
    }

    @Test
    fun `hostile track ids are rejected, not sanitized`() {
        listOf("", ".", "..", "../x", "a/b", "a\\b", "/abs", "трек", "t 1", "t1\u0000", "a:b").forEach { id ->
            rejects { DownloadPaths.trackFileName(id, "mp3") }
        }
    }

    @Test
    fun `hostile suffixes and exts are rejected`() {
        listOf("/../../x", "a/b", "..", ".", "mp3/", "ü").forEach { s ->
            rejects { DownloadPaths.trackFileName("t1", s) }
        }
    }

    @Test
    fun `unsafe audiobook exts fall back to audio instead of failing`() {
        listOf("/../../x", "a/b", "..", ".", "mp3/", "ü", "mp3?a", "mp%33", "").forEach { s ->
            assertEquals("abs_acct_li_1_12.audio", DownloadPaths.audiobookFileName("acct", "li_1", "12", s))
        }
    }

    @Test
    fun `hostile audiobook ids and inodes are rejected`() {
        rejects { DownloadPaths.audiobookFileName("acct", "li_1", "../12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("acct", "li_1", "", "mp3") }
        rejects { DownloadPaths.audiobookFileName("acct", "../li_1", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("acct", "", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("acct", "episode:li_show:", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("acct", "episode:..:ep1", "12", "mp3") }
        rejects { DownloadPaths.audiobookCoverFileName("acct", "a/b") }
        // The account is part of the name too (beads_adagio-aqd3).
        rejects { DownloadPaths.audiobookFileName("../acct", "li_1", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("", "li_1", "12", "mp3") }
        rejects { DownloadPaths.audiobookCoverFileName("a/b", "li_1") }
    }

    // ---- same filenames as before ir7.9 ---------------------------------

    /** The pre-ir7.9 `AppFileDownloadStore.fileFor` name, verbatim. */
    private fun legacy(id: String, suffix: String?) =
        id.replace(Regex("[^A-Za-z0-9_-]"), "_") + (suffix?.takeIf { it.isNotBlank() }?.let { ".$it" } ?: "")

    @Test
    fun `valid track ids keep their legacy filenames`() {
        val cases = mapOf(
            ("4dKjr2ACzHyIGQnrbdGy3f" to "flac") to "4dKjr2ACzHyIGQnrbdGy3f.flac", // Navidrome
            ("e5a7b8a9c3f2d1e0b9a8c7d6e5f4a3b2" to "mp3") to "e5a7b8a9c3f2d1e0b9a8c7d6e5f4a3b2.mp3",
            ("12345" to "mp3") to "12345.mp3", // classic Subsonic
            ("tr-123_a" to "opus") to "tr-123_a.opus",
            ("song.123" to "m4a") to "song_123.m4a", // '.' kept legacy-mapped
            ("12345" to null) to "12345",
            ("12345" to "") to "12345",
        )
        cases.forEach { (input, expected) ->
            val (id, suffix) = input
            assertEquals(expected, DownloadPaths.trackFileName(id, suffix))
            assertEquals(legacy(id, suffix), DownloadPaths.trackFileName(id, suffix))
        }
    }

    // beads_adagio-aqd3: the account goes in front, the rest keeps the legacy mapping. Older downloads keep the old
    // names, which their rows record.
    @Test
    fun `audiobook filenames are the legacy mapping with the account in front`() {
        val acct = "0d9e8f7a-1b2c-4d3e-8f4a-5b6c7d8e9f0a"
        val book = "li_8x2kd9f0abc"
        val uuid = "b3c1a1e2-5d4f-4c6a-9e2b-1f0a2b3c4d5e"
        val episode = AudiobookDownloadManager.episodeRecordId("li_show1", "ep_abc123")
        val hashEpisode = AudiobookDownloadManager.episodeRecordId("li_show1", "ep#li_show1#3")
        val cases = listOf(
            Triple(book, "1234567", "m4b") to "abs_${acct}_li_8x2kd9f0abc_1234567.m4b",
            Triple(uuid, "649644248522215260", "mp3") to "abs_${acct}_b3c1a1e2-5d4f-4c6a-9e2b-1f0a2b3c4d5e_649644248522215260.mp3",
            Triple(episode, "88", "mp3") to "abs_${acct}_episode_li_show1_ep_abc123_88.mp3",
            Triple(hashEpisode, "88", "mp3") to "abs_${acct}_episode_li_show1_ep_li_show1_3_88.mp3",
            Triple(book, "1234567", null) to "abs_${acct}_li_8x2kd9f0abc_1234567.audio",
        )
        cases.forEach { (input, expected) ->
            val (id, ino, ext) = input
            assertEquals(expected, DownloadPaths.audiobookFileName(acct, id, ino, ext))
            assertEquals(legacy("abs_${acct}_${id}_$ino", ext ?: "audio"), DownloadPaths.audiobookFileName(acct, id, ino, ext))
        }
        assertEquals("abs_${acct}_li_8x2kd9f0abc_cover.webp", DownloadPaths.audiobookCoverFileName(acct, book))
        assertEquals(legacy("abs_${acct}_${episode}_cover", "webp"), DownloadPaths.audiobookCoverFileName(acct, episode))
        assertTrue(DownloadPaths.isAudiobookCoverFileName(DownloadPaths.audiobookCoverFileName(acct, episode)))
    }

    // ---- containment on every store op ----------------------------------

    @Test
    fun `relative names round-trip inside the downloads dir`() {
        val name = DownloadPaths.trackFileName("t1", "mp3")
        store.append(name, byteArrayOf(1, 2, 3), 3)
        assertEquals(File(base, "t1.mp3").canonicalPath, store.resolve(name))
        assertEquals(3L, store.sizeOf(name))
        store.truncate(name)
        assertEquals(0L, store.sizeOf(name))
        assertTrue(store.delete(name))
        assertFalse(store.exists(name))
    }

    @Test
    fun `writes outside the downloads dir throw and create nothing`() {
        rejects { store.append("../../escape.mp3", byteArrayOf(1), 1) }
        rejects { store.append(File(outside, "escape.mp3").path, byteArrayOf(1), 1) }
        rejects { store.truncate("../escape.mp3") }
        assertFalse(File(base.parentFile, "escape.mp3").exists())
        assertFalse(File(outside, "escape.mp3").exists())
    }

    @Test
    fun `delete and reads refuse paths outside the downloads dir`() {
        val victim = File(outside, "victim.txt").apply { writeText("keep me") }
        assertFalse(store.delete(victim.path))
        assertFalse(store.delete("../../../outside/victim.txt"))
        assertFalse(store.exists(victim.path))
        assertEquals(0L, store.sizeOf(victim.path))
        assertTrue(victim.exists())
        // The downloads dir itself is never a target.
        assertFalse(store.delete(""))
        assertFalse(store.delete("."))
        assertTrue(base.exists())
    }

    @Test
    fun `symlinks pointing outside are refused`() {
        base.mkdirs()
        val victim = File(outside, "victim.mp3").apply { writeText("keep me") }
        Files.createSymbolicLink(File(base, "dir").toPath(), outside.toPath())
        Files.createSymbolicLink(File(base, "evil.mp3").toPath(), victim.toPath())

        rejects { store.append("evil.mp3", byteArrayOf(1), 1) }
        rejects { store.append("dir/new.mp3", byteArrayOf(1), 1) }
        rejects { store.truncate("dir/victim.mp3") }
        assertFalse(store.delete("dir/victim.mp3"))
        assertNull(store.resolve("evil.mp3"))
        assertEquals("keep me", victim.readText())
        assertFalse(File(outside, "new.mp3").exists())
    }

    // ---- stored-path resolver -------------------------------------------

    @Test
    fun `resolver handles relative, current-absolute and legacy-absolute paths`() {
        base.mkdirs()
        val here = File(base, "t1.mp3").canonicalPath
        assertEquals(here, store.resolve("t1.mp3"))
        assertEquals(here, store.resolve(File(base, "t1.mp3").absolutePath))
        // Row written under an older base (external↔internal fallback, storage move).
        assertEquals(here, store.resolve("/storage/emulated/0/Android/data/com.x/files/Music/downloads/t1.mp3"))
        assertEquals(here, store.resolve("/data/user/0/com.x/files/downloads/t1.mp3"))
    }

    @Test
    fun `resolver refuses anything that escapes`() {
        assertNull(store.resolve("../t1.mp3"))
        assertNull(store.resolve("a/../../t1.mp3"))
        assertNull(store.resolve(""))
        assertNull(store.resolve("/etc/passwd"))
        assertNull(store.resolve("/old/downloads/.."))
        assertNull(store.resolve(File(base, "../../x").path))
    }

    @Test
    fun `legacy absolute row is readable, sizable and deletable after a base move`() {
        val name = DownloadPaths.trackFileName("t1", "mp3")
        store.append(name, byteArrayOf(1, 2, 3, 4), 4)
        val legacyRow = "/data/user/0/com.old/files/Music/downloads/$name"
        assertTrue(store.exists(legacyRow))
        assertEquals(4L, store.sizeOf(legacyRow))
        assertTrue(store.delete(legacyRow))
    }

    // ---- empty id: Unknown Track, no retry loop -------------------------

    private fun manager() = DownloadManager(
        RuntimeEnvironment.getApplication(), // WorkManager is never initialized: a kick would throw
        db.downloadDao(),
        mockk<MusicLibraryRepository>(relaxed = true),
        store,
    )

    private fun track(id: String) = Track(id = id, albumId = "a", artistId = "b", title = "", updatedAt = 0)

    @Test
    fun `retrying an empty-id download deletes the row without kicking`() = runTest {
        val dao = db.downloadDao()
        dao.upsert(DownloadEntity(id = "", status = DownloadStatus.FAILED, createdAt = 1, updatedAt = 1))
        manager().retry(track(""))
        assertNull(dao.getById(""))
    }

    @Test
    fun `enqueueing a hostile id never downgrades a completed row`() = runTest {
        val dao = db.downloadDao()
        val good = DownloadEntity(
            id = "a:b", status = DownloadStatus.COMPLETED, localPath = "/x/a_b.mp3",
            resumeOffset = 9, bytesTotal = 9, createdAt = 1, updatedAt = 1,
        )
        dao.upsert(good)
        manager().enqueue(track("a:b"))
        manager().enqueueAll(listOf(track("a:b")))
        assertEquals(good, dao.getById("a:b"))
    }

    @Test
    fun `enqueueing an empty or hostile id writes a failed row and never queues`() = runTest {
        val dao = db.downloadDao()
        manager().enqueue(track(""))
        manager().enqueueAll(listOf(track("../../x")))
        assertEquals(DownloadStatus.FAILED, dao.getById("")!!.status)
        assertEquals(DownloadStatus.FAILED, dao.getById("../../x")!!.status)
        assertTrue(dao.getByStatus(DownloadStatus.QUEUED).isEmpty())
    }

    @Test
    fun `blank download titles show Unknown Track`() {
        assertEquals("Unknown Track", downloadDisplayTitle(null, ""))
        assertEquals("Unknown Track", downloadDisplayTitle("  ", ""))
        assertEquals("t1", downloadDisplayTitle(null, "t1"))
        assertEquals("Song", downloadDisplayTitle("Song", "t1"))
    }

    // ---- end to end through the downloaders -----------------------------

    @Test
    fun `hostile suffix is a recorded terminal failure that never touches disk`() = runTest {
        val dao = db.downloadDao()
        val source = mockk<ByteRangeDownloader>() // strict: any open() call fails the test
        val outcome = TrackDownloader(dao, source, store).download("t1", "http://x", "/../../evil")
        assertTrue(outcome is DownloadOutcome.Failed)
        assertFalse(File(tmp.root, "evil").exists())
        val row = dao.getById("t1")!!
        assertEquals(DownloadStatus.FAILED, row.status)
        assertEquals(UNSAFE_SUFFIX_ERROR, row.error)
        assertTrue(row.isTerminallyFailed())
        // Startup must not re-queue it (a kick would throw: WorkManager is uninitialized).
        manager().resumePendingOnStartup()
    }

    @Test
    fun `terminal failure covers hostile ids and unsafe suffixes only`() {
        fun row(id: String, error: String?) =
            DownloadEntity(id = id, status = DownloadStatus.FAILED, error = error, createdAt = 1, updatedAt = 1)
        assertTrue(row("", null).isTerminallyFailed())
        assertTrue(row("t1", UNSAFE_SUFFIX_ERROR).isTerminallyFailed())
        assertFalse(row("t1", "network dropped").isTerminallyFailed())
        assertFalse(row("t1", null).isTerminallyFailed())
    }

    // ---- absolute storage (PO 2026-12-14) -------------------------------

    private class BytesResponse(private val bytes: ByteArray) : RangeResponse {
        private var done = false
        override val totalBytes: Long? = bytes.size.toLong()
        override val partial = false
        override fun read(buffer: ByteArray): Int {
            if (done) return -1
            done = true
            bytes.copyInto(buffer)
            return bytes.size
        }
        override fun close() {}
    }

    @Test
    fun `track download stores the resolved absolute path`() = runTest {
        val dao = db.downloadDao()
        val source = object : ByteRangeDownloader {
            override suspend fun open(url: String, offset: Long): RangeResponse = BytesResponse(byteArrayOf(1, 2, 3))
        }
        dao.upsert(DownloadEntity(id = "t1", status = DownloadStatus.QUEUED, createdAt = 1, updatedAt = 1))
        TrackDownloader(dao, source, store).download("t1", "http://x", "mp3")
        assertEquals(File(base, "t1.mp3").canonicalPath, dao.getById("t1")!!.localPath)
    }

    /** The manager's request makes the row; the downloader never does (beads_adagio-rsgs). */
    private suspend fun requested(id: String) = db.audiobookDownloadDao().insertOrRequestDownload(
        com.adagiostream.android.service.library.db.AudiobookDownloadEntity(
            id = id, accountId = "acct", title = "Book", status = DownloadStatus.QUEUED, createdAt = 1, updatedAt = 1,
        ),
    )

    @Test
    fun `audiobook download stores absolute file and cover paths`() = runTest {
        val dao = db.audiobookDownloadDao()
        requested("li_1")
        val plan = AudiobookDownloader.Plan(
            title = "Book", author = null, duration = 10.0, chapters = emptyList(),
            files = listOf(AudiobookDownloadFile(index = 0, ino = "12", startOffset = 0.0, duration = 10.0, ext = "mp3")),
        )
        AudiobookDownloader(
            dao = dao, files = store, fetchPlan = { plan },
            fetchFile = { _, dest -> store.append(dest, byteArrayOf(1), 1) },
            fetchCover = { dest -> store.append(dest, byteArrayOf(2), 1) },
        ).download("li_1", "acct")
        val row = dao.getById("li_1", "acct")!!
        assertEquals(File(base, "abs_acct_li_1_12.mp3").canonicalPath, row.manifestFiles()[0].localPath)
        assertEquals(File(base, "abs_acct_li_1_cover.webp").canonicalPath, row.coverPath)
    }

    // ---- two storage roots (external + internal fallback) ---------------

    @Test
    fun `legacy and relative rows resolve to the root where the file lives`() {
        internal.mkdirs()
        val real = File(internal, "t1.mp3").apply { writeBytes(byteArrayOf(1, 2)) }
        val legacyRow = "/storage/emulated/0/Android/data/com.x/files/Music/downloads/t1.mp3"
        assertEquals(real.canonicalPath, store.resolve(legacyRow))
        assertEquals(real.canonicalPath, store.resolve("t1.mp3"))
        assertEquals(2L, store.sizeOf(legacyRow))
        assertTrue(store.delete(legacyRow))
        assertFalse(real.exists())
        // Missing everywhere → the primary root.
        assertEquals(File(base, "t9.mp3").canonicalPath, store.resolve("t9.mp3"))
    }

    @Test
    fun `absolute rows under the fallback root stay there`() {
        internal.mkdirs()
        val real = File(internal, "t1.mp3").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(real.canonicalPath, store.resolve(real.absolutePath))
        assertTrue(store.delete(real.absolutePath))
        assertNull(store.resolve(File(internal, "../x.mp3").path))
    }

    @Test
    fun `locator resolves relative and absolute rows and drops missing files`() = runBlocking {
        val dao = db.downloadDao()
        store.append("t1.mp3", byteArrayOf(1), 1)
        store.append("t2.mp3", byteArrayOf(1), 1)
        fun done(id: String, path: String) =
            DownloadEntity(id = id, status = DownloadStatus.COMPLETED, localPath = path, createdAt = 1, updatedAt = 1)
        dao.upsert(done("t1", "t1.mp3"))
        dao.upsert(done("t2", File(base, "t2.mp3").absolutePath))
        dao.upsert(done("t3", "t3.mp3")) // row says completed, file is gone
        val locator = RoomDownloadLocator(dao, store)
        withTimeout(5_000) { while (locator.localPathFor("t1") == null) delay(20) }
        assertEquals(File(base, "t1.mp3").canonicalPath, locator.localPathFor("t1"))
        assertEquals(File(base, "t2.mp3").canonicalPath, locator.localPathFor("t2"))
        assertNull(locator.localPathFor("t3"))
    }

    @Test
    fun `hostile audiobook ext falls back to audio and completes`() = runTest {
        val dao = db.audiobookDownloadDao()
        requested("li_1")
        val plan = AudiobookDownloader.Plan(
            title = "Book", author = null, duration = 10.0, chapters = emptyList(),
            files = listOf(AudiobookDownloadFile(index = 0, ino = "12", startOffset = 0.0, duration = 10.0, ext = "a/b")),
        )
        val outcome = AudiobookDownloader(
            dao = dao, files = store, fetchPlan = { plan },
            fetchFile = { _, dest -> store.append(dest, byteArrayOf(1), 1) },
        ).download("li_1", "acct")
        assertTrue(outcome is AudiobookDownloader.Outcome.Complete)
        assertTrue(File(base, "abs_acct_li_1_12.audio").exists())
    }

    @Test
    fun `hostile or empty audiobook id fails before fetching the plan`() = runTest {
        val dao = db.audiobookDownloadDao()
        for (id in listOf("../li_1", "")) {
            requested(id)
            var fetches = 0
            val outcome = AudiobookDownloader(
                dao = dao, files = store, fetchPlan = { fetches++; error("must not fetch") }, fetchFile = { _, _ -> },
            ).download(id, "acct")
            assertTrue(outcome is AudiobookDownloader.Outcome.Failed)
            assertEquals(0, fetches)
            assertEquals(DownloadStatus.FAILED, dao.getById(id, "acct")!!.status)
        }
    }
}
