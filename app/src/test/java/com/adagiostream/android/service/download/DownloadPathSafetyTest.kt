package com.adagiostream.android.service.download

import androidx.room.Room
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.db.DownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.library.db.NavidromeCacheDatabase
import com.adagiostream.android.service.navidrome.Track
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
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
    private lateinit var outside: File
    private lateinit var store: AppFileDownloadStore
    private lateinit var db: NavidromeCacheDatabase

    @Before
    fun setUp() {
        base = File(tmp.root, "files/Music/downloads")
        outside = tmp.newFolder("outside")
        store = AppFileDownloadStore { base }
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
            rejects { DownloadPaths.audiobookFileName("li_1", "12", s) }
        }
    }

    @Test
    fun `hostile audiobook ids and inodes are rejected`() {
        rejects { DownloadPaths.audiobookFileName("li_1", "../12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("li_1", "", "mp3") }
        rejects { DownloadPaths.audiobookFileName("../li_1", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("episode:li_show:", "12", "mp3") }
        rejects { DownloadPaths.audiobookFileName("episode:..:ep1", "12", "mp3") }
        rejects { DownloadPaths.audiobookCoverFileName("a/b") }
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

    @Test
    fun `valid audiobook ids keep their legacy filenames`() {
        val book = "li_8x2kd9f0abc"
        val uuid = "b3c1a1e2-5d4f-4c6a-9e2b-1f0a2b3c4d5e"
        val episode = AudiobookDownloadManager.episodeRecordId("li_show1", "ep_abc123")
        val hashEpisode = AudiobookDownloadManager.episodeRecordId("li_show1", "ep#li_show1#3")
        val cases = listOf(
            Triple(book, "1234567", "m4b") to "abs_li_8x2kd9f0abc_1234567.m4b",
            Triple(uuid, "649644248522215260", "mp3") to "abs_b3c1a1e2-5d4f-4c6a-9e2b-1f0a2b3c4d5e_649644248522215260.mp3",
            Triple(episode, "88", "mp3") to "abs_episode_li_show1_ep_abc123_88.mp3",
            Triple(hashEpisode, "88", "mp3") to "abs_episode_li_show1_ep_li_show1_3_88.mp3",
            Triple(book, "1234567", null) to "abs_li_8x2kd9f0abc_1234567.audio",
        )
        cases.forEach { (input, expected) ->
            val (id, ino, ext) = input
            assertEquals(expected, DownloadPaths.audiobookFileName(id, ino, ext))
            assertEquals(legacy("abs_${id}_$ino", ext ?: "audio"), DownloadPaths.audiobookFileName(id, ino, ext))
        }
        assertEquals("abs_li_8x2kd9f0abc_cover.webp", DownloadPaths.audiobookCoverFileName(book))
        assertEquals(legacy("abs_${episode}_cover", "webp"), DownloadPaths.audiobookCoverFileName(episode))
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
    fun `retrying an empty-id download leaves it terminally failed`() = runTest {
        val dao = db.downloadDao()
        dao.upsert(DownloadEntity(id = "", status = DownloadStatus.FAILED, createdAt = 1, updatedAt = 1))
        manager().retry(track(""))
        manager().retry(track(""))
        assertEquals(DownloadStatus.FAILED, dao.getById("")!!.status)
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
    fun `hostile suffix fails the track download without touching disk`() = runTest {
        val source = mockk<ByteRangeDownloader>() // strict: any open() call fails the test
        val result = runCatching { TrackDownloader(db.downloadDao(), source, store).download("t1", "http://x", "/../../evil") }
        assertTrue(result.exceptionOrNull() is UnsafeDownloadPathException)
        assertFalse(File(tmp.root, "evil").exists())
    }

    @Test
    fun `hostile audiobook ext fails the book download`() = runTest {
        val dao = db.audiobookDownloadDao()
        val plan = AudiobookDownloader.Plan(
            title = "Book", author = null, duration = 10.0, chapters = emptyList(),
            files = listOf(AudiobookDownloadFile(index = 0, ino = "12", startOffset = 0.0, duration = 10.0, ext = "a/b")),
        )
        val outcome = AudiobookDownloader(
            dao = dao, files = store, fetchPlan = { plan },
            fetchFile = { _, _ -> error("must not fetch") },
        ).download("li_1", "acct")
        assertTrue(outcome is AudiobookDownloader.Outcome.Failed)
        assertEquals(DownloadStatus.FAILED, dao.getById("li_1")!!.status)
    }

    @Test
    fun `empty audiobook id fails with an Unknown Track title`() = runTest {
        val dao = db.audiobookDownloadDao()
        AudiobookDownloader(
            dao = dao, files = store, fetchPlan = { error("no such item") }, fetchFile = { _, _ -> },
        ).download("", "acct")
        assertEquals("Unknown Track", dao.getById("")!!.title)
    }
}
