package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/**
 * Offline progress queue semantics (beads_adagio-59p.1.5): last-writer-wins
 * dedup per (libraryItemId, episodeId), flush clears ONLY the sent snapshot,
 * pendingPosition seeds resume, and the queue round-trips through disk.
 * Deterministic — explicit lastUpdate stamps, mocked API, no wall clock.
 */
class ABSProgressSyncQueueTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun queueFile(): File = File(tmp.root, "abs_progress_queue.json")

    private fun account(id: String, host: String, user: String?) =
        Account(id, id, AccountType.Audiobookshelf(host, user, accessToken = "s3cret", refreshToken = "s3cret2"))

    private val ann = account("a", "https://one.example", "ann")
    private val bob = account("b", "https://one.example/", "bob")
    private val other = account("o", "https://two.example", "ann")
    private var accounts = listOf(ann, bob, other)
    private var sent = emptyList<AbsProgressUpdate>()
    private val batches = mutableListOf<List<AbsProgressUpdate>>()

    /** The queue's clock: only places older than [ABSProgressSyncQueue.EXPIRES_AFTER] expire. */
    private var clock = 0L

    private fun queue() = ABSProgressSyncQueue(queueFile(), copies, now = { clock }) { accounts }
    private val copies by lazy { tmp.newFolder("copies") }

    /** Answers 200 to every batch, as Audiobookshelf does, and 404 for an item that is not in [items]. */
    private fun server(vararg items: String = arrayOf("book1", "book2", "pod1")) = mockk<AudiobookshelfApi> {
        coEvery { hasItem(any()) } answers { firstArg<String>() in items }
        coEvery { getMe() } returns AbsUser()
        coEvery { getProgress(any(), any()) } returns null
        coEvery { batchUpdateProgress(any()) } answers {
            sent = firstArg()
            batches += sent
        }
    }

    /** What versions before beads_adagio-10ev wrote. */
    private fun writeOldFile(vararg places: Pair<String, Double>) = queueFile().writeText(
        places.joinToString(",", "[", "]") { (id, at) ->
            """{"libraryItemId":"$id","currentTime":$at,"duration":1000.0,"progress":0.5,"isFinished":false,"lastUpdate":1000}"""
        },
    )

    private fun update(
        itemId: String,
        currentTime: Double,
        lastUpdate: Long,
        episodeId: String? = null,
        readOrder: Long = 0,
    ) = AbsProgressUpdate.of(
        libraryItemId = itemId,
        episodeId = episodeId,
        currentTime = currentTime,
        duration = 1000.0,
        lastUpdate = lastUpdate,
        readOrder = readOrder,
    )

    // ---- dedup -------------------------------------------------------------

    @Test
    fun `enqueue dedups per item keeping the newest lastUpdate`() {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("book1", currentTime = 10.0, lastUpdate = 1_000), ann)
        queue.enqueue(update("book1", currentTime = 50.0, lastUpdate = 2_000), ann)
        assertEquals(1, queue.snapshot().size)
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 1e-9)
    }

    @Test
    fun `a stale update never replaces a newer queued entry`() {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("book1", currentTime = 50.0, lastUpdate = 2_000), ann)
        queue.enqueue(update("book1", currentTime = 10.0, lastUpdate = 1_000), ann)
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 1e-9)
    }

    @Test
    fun `episodes dedup independently of their book`() {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("pod1", currentTime = 5.0, lastUpdate = 1_000, episodeId = "ep1"), ann)
        queue.enqueue(update("pod1", currentTime = 9.0, lastUpdate = 2_000, episodeId = "ep2"), ann)
        assertEquals(2, queue.snapshot().size)
        assertEquals(5.0, queue.pendingPosition(ann, "pod1", "ep1")!!, 1e-9)
        assertEquals(9.0, queue.pendingPosition(ann, "pod1", "ep2")!!, 1e-9)
        assertNull(queue.pendingPosition(ann, "pod1"))
    }

    // ---- pendingPosition ---------------------------------------------------

    @Test
    fun `pendingPosition is null for an unknown item`() {
        val queue = ABSProgressSyncQueue(queueFile())
        assertNull(queue.pendingPosition(ann, "nope"))
    }

    // ---- flush -------------------------------------------------------------

    @Test
    fun `flush sends the batch and clears the queue on success`() = runTest {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("book1", currentTime = 10.0, lastUpdate = 1_000), ann)
        queue.enqueue(update("book2", currentTime = 20.0, lastUpdate = 1_000), ann)
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } returns Unit

        assertTrue(queue.flush(api, ann))
        assertTrue(queue.isEmpty)
        assertFalse(queueFile().exists()) // drained queue deletes its file
        coVerify(exactly = 1) { api.batchUpdateProgress(match { it.size == 2 }) }
    }

    @Test
    fun `flush keeps everything on failure`() = runTest {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("book1", currentTime = 10.0, lastUpdate = 1_000), ann)
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } throws AudiobookshelfApiException.ServerError(500)

        assertFalse(queue.flush(api, ann))
        assertEquals(10.0, queue.pendingPosition(ann, "book1")!!, 1e-9)
    }

    @Test
    fun `an entry enqueued during an in-flight flush survives the clear`() = runTest {
        val queue = ABSProgressSyncQueue(queueFile())
        queue.enqueue(update("book1", currentTime = 10.0, lastUpdate = 1_000), ann)
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } answers {
            // A newer position arrives while the batch request is in flight.
            queue.enqueue(update("book1", currentTime = 30.0, lastUpdate = 2_000), ann)
        }

        assertTrue(queue.flush(api, ann))
        // Only the SENT snapshot was cleared — the in-flight enqueue survives.
        assertEquals(30.0, queue.pendingPosition(ann, "book1")!!, 1e-9)
        assertEquals(1, queue.snapshot().size)
    }

    // ---- newer progress from another device (beads_adagio-u5bp) -----------

    private fun progress(lastUpdate: Long) = AbsMediaProgress(currentTime = 900.0, lastUpdate = lastUpdate)

    @Test
    fun `a queued place is dropped, not sent, when the server has newer progress`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("book2", 20.0, 1_000), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns progress(lastUpdate = 1_001)
        coEvery { api.getProgress("book2", null) } returns progress(lastUpdate = 999)

        assertTrue(queue.flush(api, ann))
        assertEquals(listOf("book2"), sent.map { it.libraryItemId })
        assertTrue(queue.isEmpty)
        assertNull("resume takes the server's newer place", queue.pendingPosition(ann, "book1"))
    }

    @Test
    fun `a place read in this run is dropped, not sent, when the server has newer progress (buy2)`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 50.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns progress(lastUpdate = 5_000) // from another device

        assertTrue(queue.flush(api, ann))
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `a place is sent when the server's later-stamped progress is one this app sent this run (kpl5, buy2)`() = runTest {
        val queue = queue()
        queue.synced(update("book1", 20.0, 900, readOrder = queue.nextReadOrder()), ann) // landed late, stamped 5_000
        queue.enqueue(update("book1", 50.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns AbsMediaProgress(currentTime = 20.0, lastUpdate = 5_000)

        assertTrue(queue.flush(api, ann))
        assertEquals(50.0, sent.single().currentTime, 0.0)
    }

    // ---- a finish from another device (beads_adagio-4jo7, parity-85g) ------

    /** Online at 100, offline to 300, then marked finished on the web: the server keeps 100, this app's own place. */
    private fun finishedElsewhere(episodeId: String?) = runTest {
        val item = if (episodeId == null) "book1" else "pod1"
        val queue = queue()
        queue.synced(update(item, 100.0, 900, episodeId, readOrder = queue.nextReadOrder()), ann)
        queue.enqueue(update(item, 300.0, 1_000, episodeId, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress(item, episodeId) } returns
            AbsMediaProgress(currentTime = 100.0, isFinished = true, lastUpdate = 5_000)

        assertTrue(queue.flush(api, ann))
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
        assertNull(queue.pendingPosition(ann, item, episodeId))
    }

    @Test
    fun `a book finished on another device is not undone by an older queued place`() = finishedElsewhere(null)

    @Test
    fun `an episode finished on another device is not undone by an older queued place`() = finishedElsewhere("ep1")

    @Test
    fun `a place read after the book was finished elsewhere is still sent`() = runTest {
        val queue = queue()
        queue.synced(update("book1", 100.0, 900, readOrder = queue.nextReadOrder()), ann)
        queue.enqueue(update("book1", 5.0, 6_000, readOrder = queue.nextReadOrder()), ann) // restarted here
        val api = server()
        coEvery { api.getProgress("book1", null) } returns
            AbsMediaProgress(currentTime = 100.0, isFinished = true, lastUpdate = 5_000)

        assertTrue(queue.flush(api, ann))
        assertEquals(5.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `a finish this app sent, stamped later, does not stop a restart read after it (kpl5)`() = runTest {
        val queue = queue()
        queue.synced(update("book1", 995.0, 900, readOrder = queue.nextReadOrder()).copy(isFinished = true), ann)
        queue.enqueue(update("book1", 5.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns
            AbsMediaProgress(currentTime = 995.0, isFinished = true, lastUpdate = 5_000)

        assertTrue(queue.flush(api, ann))
        assertEquals(5.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `a place read in this run is sent when it is newer than the server's (buy2)`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 50.0, 5_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns progress(lastUpdate = 1_000)

        assertTrue(queue.flush(api, ann))
        assertEquals(50.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `a place read in this run is kept when the server's progress can't be read (buy2)`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 50.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.getProgress(any(), any()) } throws java.io.IOException("offline")

        assertFalse(queue.flush(api, ann))
        assertEquals(emptyList<Any>(), sent)
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 0.0)
    }

    @Test
    fun `nothing is sent when the server has newer progress for every place`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } returns progress(lastUpdate = 5_000)

        assertTrue(queue.flush(api, ann))
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
        assertFalse(queueFile().exists())
    }

    @Test
    fun `a place is sent when the server has no progress, the same time, or no time`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("book2", 20.0, 1_000), ann)
        queue.enqueue(update("pod1", 30.0, 1_000, episodeId = "ep1"), ann)
        val api = server()
        coEvery { api.getProgress("book2", null) } returns progress(lastUpdate = 1_000)
        coEvery { api.getProgress("pod1", "ep1") } returns AbsMediaProgress(currentTime = 900.0)

        assertTrue(queue.flush(api, ann))
        assertEquals(setOf("book1", "book2", "pod1"), sent.map { it.libraryItemId }.toSet())
        coVerify(exactly = 1) { api.getProgress("pod1", "ep1") }
    }

    @Test
    fun `a place is kept, not dropped, when its progress can't be read`() = runTest {
        for (failure in listOf(AudiobookshelfApiException.ServerError(503), java.io.IOException("offline"))) {
            queueFile().delete()
            sent = emptyList()
            val queue = queue()
            queue.enqueue(update("book1", 10.0, 1_000), ann)
            val api = server()
            coEvery { api.getProgress(any(), any()) } throws failure

            assertFalse(queue.flush(api, ann))
            assertEquals(emptyList<Any>(), sent)
            assertEquals(10.0, queue().pendingPosition(ann, "book1")!!, 0.0)

            coEvery { api.getProgress(any(), any()) } returns null
            assertTrue(queue.flush(api, ann))
            assertEquals(10.0, sent.single().currentTime, 0.0)
        }
    }

    @Test
    fun `a place enqueued while its progress is read survives the drop`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        val api = server()
        coEvery { api.getProgress("book1", null) } answers {
            queue.enqueue(update("book1", 30.0, 9_000), ann)
            progress(lastUpdate = 5_000)
        }

        assertTrue(queue.flush(api, ann))
        assertEquals(30.0, queue.pendingPosition(ann, "book1")!!, 0.0)
    }

    @Test
    fun `a newer place synced while the progress is read stops the older queued one (o5c3)`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("book2", 20.0, 1_000), ann)
        val api = server()
        // The check is held open; a live session sync lands meanwhile.
        coEvery { api.getProgress("book1", null) } answers {
            queue.synced(update("book1", 30.0, 9_000), ann)
            null
        }

        assertTrue(queue.flush(api, ann))
        assertEquals(listOf("book2"), sent.map { it.libraryItemId }) // the still-newest one goes
        assertNull(queue.pendingPosition(ann, "book1"))
    }

    @Test
    fun `flush of an empty queue is a successful no-op`() = runTest {
        val queue = ABSProgressSyncQueue(queueFile())
        val api = server()
        assertTrue(queue.flush(api, ann))
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
    }

    // ---- disk round-trip ---------------------------------------------------

    @Test
    fun `queue contents survive a restart via the disk file`() {
        val file = queueFile()
        val first = ABSProgressSyncQueue(file)
        first.enqueue(update("book1", currentTime = 42.0, lastUpdate = 1_000), ann)
        first.enqueue(update("pod1", currentTime = 7.0, lastUpdate = 1_500, episodeId = "ep1"), ann)

        val reloaded = ABSProgressSyncQueue(file)
        assertEquals(42.0, reloaded.pendingPosition(ann, "book1")!!, 1e-9)
        assertEquals(7.0, reloaded.pendingPosition(ann, "pod1", "ep1")!!, 1e-9)
    }

    @Test
    fun `persist writes via a temp file and leaves no temp behind`() {
        val file = queueFile()
        val queue = ABSProgressSyncQueue(file)
        queue.enqueue(update("book1", currentTime = 42.0, lastUpdate = 1_000), ann)
        // Atomic write (review M3): the real file holds valid JSON and the
        // sibling temp file never lingers after a successful persist.
        assertTrue(file.exists())
        assertFalse(File(tmp.root, "abs_progress_queue.json.tmp").exists())
        assertEquals(42.0, ABSProgressSyncQueue(file).pendingPosition(ann, "book1")!!, 1e-9)
    }

    @Test
    fun `a corrupt queue file degrades to an empty queue`() {
        val file = queueFile()
        file.writeText("not json at all {]")
        val queue = ABSProgressSyncQueue(file)
        assertTrue(queue.isEmpty)
    }

    // ---- whose place it is (beads_adagio-10ev) -----------------------------

    @Test
    fun `a place is sent only with the sign-in it was read with, also after a restart`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val queue = queue()
        for (wrong in listOf(bob, other)) {
            assertNull(queue.pendingPosition(wrong, "book1"))
            assertTrue("nothing of theirs is waiting", queue.flush(server(), wrong))
        }
        assertEquals(emptyList<Any>(), sent)
        assertEquals(10.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), ann))
        assertEquals(10.0, sent.single().currentTime, 0.0)
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `two accounts keep their own place in the same book`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann)
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 2), bob)
        queue.synced(update("book1", 30.0, 3_000, readOrder = 3), bob)
        assertNull(queue.pendingPosition(bob, "book1"))
        assertEquals(10.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        queue.enqueue(update("book1", 11.0, 1_500, readOrder = 2), ann) // older than what bob's server has
        assertEquals(11.0, queue.pendingPosition(ann, "book1")!!, 0.0)
    }

    @Test
    fun `an item the server does not have is kept, the others go out`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("gone", 20.0, 1_000), ann)
        assertFalse(queue.flush(server(), ann))
        assertEquals(listOf("book1"), sent.map { it.libraryItemId })
        assertEquals("gone", queue().snapshot().single().libraryItemId)
    }

    @Test
    fun `a server that can't be reached is asked once, not for every item`() = runTest {
        val queue = queue()
        for (id in listOf("book1", "book2", "pod1")) queue.enqueue(update(id, 10.0, 1_000), ann)
        val api = mockk<AudiobookshelfApi> { coEvery { hasItem(any()) } throws AudiobookshelfApiException.TimedOut }
        assertFalse(queue.flush(api, ann))
        coVerify(exactly = 1) { api.hasItem(any()) }
        assertEquals(3, queue.snapshot().size)
    }

    @Test
    fun `an old place without an account goes only to a server that has the item`() = runTest {
        accounts = listOf(other, ann)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        assertFalse(queue.flush(server("elsewhere"), other))
        assertEquals(emptyList<Any>(), sent)
        assertEquals("opened there, so it has it", 50.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), ann))
        assertEquals(50.0, sent.single().currentTime, 0.0)
        assertFalse(queueFile().exists())
    }

    @Test
    fun `an old place that two people on a server could have read is kept and sent for neither`() = runTest {
        writeOldFile("book1" to 50.0)
        val queue = queue()
        for (account in listOf(ann, bob)) {
            assertTrue(queue.flush(server(), account))
            assertNull(queue.pendingPosition(account, "book1"))
        }
        assertEquals(50.0, queue().snapshot().single().currentTime, 0.0)

        // Ann goes on from another place. When Bob's account is deleted, the old one must not set her back.
        queue.synced(update("book1", 80.0, 2_000, readOrder = 1), ann)
        accounts = listOf(ann, other)
        val restarted = queue()
        assertNull(restarted.pendingPosition(ann, "book1"))
        assertTrue(restarted.flush(server(), ann))
        assertEquals(emptyList<Any>(), sent)
        assertEquals(50.0, restarted.snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `an old place waits until the accounts are read`() = runTest {
        writeOldFile("book1" to 50.0)
        accounts = emptyList()
        val queue = queue()
        assertTrue(queue.flush(server(), ann))
        assertEquals(1, queue.snapshot().size)
    }

    @Test
    fun `a newer place replaces an old one without an account, an older one does not`() {
        accounts = listOf(ann, other)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        queue.enqueue(update("book1", 5.0, 500), ann)
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        queue.enqueue(update("book1", 60.0, 500, readOrder = 1), ann) // read later, with the clock set back
        assertEquals(60.0, queue().snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `a deleted account's place waits for the same user, and never goes to another one`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        accounts = listOf(bob)
        val queue = queue()
        assertTrue(queue.flush(server(), bob))
        assertEquals(emptyList<Any>(), sent)
        val again = account("new", "https://one.example", "Ann")
        accounts = listOf(bob, again)
        assertEquals(10.0, queue.pendingPosition(again, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), again))
        assertEquals(10.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `an account changed to another user does not get the places of the one before`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val changed = account("a", "https://one.example", "carl")
        accounts = listOf(changed)
        val queue = queue()
        assertTrue(queue.flush(server(), changed))
        assertNull(queue.pendingPosition(changed, "book1"))
        assertEquals(emptyList<Any>(), sent)
        assertEquals(1, queue.snapshot().size)
    }

    @Test
    fun `the file holds no login, and an older version can read it`() {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("book1", 20.0, 2_000), bob)
        val text = queueFile().readText()
        for (secret in listOf("ann", "bob", "s3cret", "example")) assertFalse(secret in text)
        val old = Json { ignoreUnknownKeys = true }.decodeFromString<List<PlaceBefore10ev>>(text)
        assertEquals(listOf(10.0, 20.0), old.map { it.currentTime })
    }

    /** What older versions know of [AbsProgressUpdate]. */
    @Serializable
    private data class PlaceBefore10ev(
        val libraryItemId: String,
        val episodeId: String? = null,
        val currentTime: Double,
        val duration: Double,
        val progress: Double,
        val isFinished: Boolean,
        val lastUpdate: Long,
    )

    // ---- a file that can't be read (beads_adagio-2y9) ----------------------

    private val aside get() = File(tmp.root, "aside")

    /** The file exists, but reading it fails. */
    private fun makeUnreadable() = assertTrue(queueFile().renameTo(aside) && queueFile().mkdir())
    private fun makeReadable() = assertTrue(queueFile().delete() && aside.renameTo(queueFile()))
    private fun keptCopies() = copies.listFiles().orEmpty().filter { it.name.endsWith(".unreadable") }

    @Test
    fun `a file that can't be read for the moment is not replaced, and places read meanwhile are kept`() = runTest {
        queue().apply {
            enqueue(update("book1", 50.0, 1_000), ann)
            enqueue(update("book2", 70.0, 1_000), ann)
        }
        makeUnreadable()
        val meanwhile = queue()
        meanwhile.enqueue(update("book1", 60.0, 2_000, readOrder = 1), ann)
        meanwhile.enqueue(update("pod1", 5.0, 2_000, "ep1", readOrder = 2), bob)
        assertTrue(queueFile().isDirectory)
        assertFalse("the newer place must not go before the older one is known", meanwhile.flush(server(), ann))
        assertEquals(emptyList<Any>(), sent)

        assertEquals("after a restart", 60.0, queue().pendingPosition(ann, "book1")!!, 0.0)

        makeReadable()
        for (queue in listOf(meanwhile, queue(), queue())) {
            assertEquals(60.0, queue.pendingPosition(ann, "book1")!!, 0.0)
            assertEquals(70.0, queue.pendingPosition(ann, "book2")!!, 0.0)
            assertEquals(5.0, queue.pendingPosition(bob, "pod1", "ep1")!!, 0.0)
            assertEquals(3, queue.snapshot().size)
        }
        assertEquals(emptyList<File>(), keptCopies())
        assertEquals(listOf("abs_progress_queue.json"), tmp.root.list()!!.filter { it != "copies" })
    }

    @Test
    fun `a place sent while the file can't be read is not followed by the older stored one, nor sent again`() = runTest {
        for (restart in listOf(false, true)) {
            queueFile().delete()
            batches.clear()
            queue().enqueue(update("book1", 50.0, 1_000), ann)
            makeUnreadable()
            var queue = queue()
            queue.synced(update("book1", 80.0, 500, readOrder = 1), ann) // with the clock set back
            makeReadable()
            if (restart) queue = queue()
            // Another device moves the book on meanwhile: sending 80 again would set the server back.
            assertNull("the server's place is the one to resume from", queue.pendingPosition(ann, "book1"))
            assertTrue(queue.flush(server(), ann))
            assertEquals("restart: $restart", emptyList<Any>(), batches)
            assertTrue(queue().isEmpty)
            assertFalse(meanwhileFile.exists())
        }
    }

    @Test
    fun `a newer place after one the server has, while the file can't be read, is sent`() = runTest {
        queue().enqueue(update("book1", 50.0, 1_000), ann)
        makeUnreadable()
        val queue = queue()
        queue.synced(update("book1", 80.0, 500, readOrder = 1), ann)
        queue.enqueue(update("book1", 90.0, 600, readOrder = 2), ann)
        makeReadable()
        assertEquals(90.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), ann))
        assertEquals(listOf(90.0), batches.flatten().map { it.currentTime })
        assertTrue(queue().isEmpty)
    }

    @Test
    fun `an older place after one the server has is dropped`() = runTest {
        for (settled in listOf(true, false)) {
            queueFile().delete()
            batches.clear()
            queue().enqueue(update("book1", 50.0, 1_000), ann)
            if (!settled) makeUnreadable()
            val queue = queue()
            queue.synced(update("book1", 80.0, 2_000, readOrder = 1), ann)
            queue.enqueue(update("book1", 70.0, 3_000, readOrder = 0), ann) // read before, queued after
            if (!settled) makeReadable()
            assertNull("settled: $settled", queue.pendingPosition(ann, "book1"))
            assertTrue(queue.flush(server(), ann))
            assertEquals("settled: $settled", emptyList<Any>(), batches)
            assertTrue(queue().isEmpty)
        }
    }

    @Test
    fun `a place the server has while neither file can be read stops both stored ones`() = runTest {
        fileAndMeanwhile() // 50 in the file, 60 in the other one
        makeMeanwhileUnreadable()
        makeUnreadable()
        val queue = queue()
        queue.synced(update("book1", 80.0, 100, readOrder = 2), ann)
        assertFalse(queue.flush(server(), ann))
        makeReadable()
        makeMeanwhileReadable()
        assertNull(queue.pendingPosition(ann, "book1"))
        assertTrue(queue.flush(server(), ann))
        assertEquals(emptyList<Any>(), batches)
        assertTrue(queue().isEmpty)
        assertFalse(meanwhileFile.exists())
    }

    @Test
    fun `an old place without an account is not sent after one the server has`() = runTest {
        for ((others, restart) in listOf(listOf(other) to false, listOf(other) to true, listOf(bob) to false)) {
            queueFile().delete()
            batches.clear()
            accounts = listOf(ann) + others
            writeOldFile("book1" to 50.0)
            makeUnreadable()
            var queue = queue()
            queue.synced(update("book1", 80.0, 500, readOrder = 1), ann)
            makeReadable()
            if (restart) queue = queue()
            assertNull(queue.pendingPosition(ann, "book1"))
            assertTrue(queue.flush(server(), ann))
            assertEquals("others: $others, restart: $restart", emptyList<Any>(), batches)
        }
    }

    @Test
    fun `an old place the server has a newer one for is not sent after the account is removed and added again`() = runTest {
        for (restart in listOf(false, true)) {
            queueFile().delete()
            batches.clear()
            // With Bob on the same server it could be his, so it is kept; Ann's server has a newer one.
            accounts = listOf(ann, bob, other)
            writeOldFile("book1" to 50.0)
            var queue = queue()
            queue.synced(update("book1", 80.0, 2_000, readOrder = 1), ann)
            // Bob's account is removed, Ann's removed and added again, typed a little differently: a new account ID.
            val again = account("new", "https://ONE.example:443/", "ann")
            accounts = listOf(other, again)
            if (restart) queue = queue()
            assertNull("restart: $restart", queue.pendingPosition(again, "book1"))
            assertTrue(queue.flush(server(), again))
            assertEquals("restart: $restart", emptyList<Any>(), batches)
            assertFalse("not for another server either", "example" in queueFile().readText())
        }
    }

    @Test
    fun `an old place an older version marked for an account is still held, also after it is added again`() = runTest {
        accounts = listOf(ann, other)
        queueFile().writeText(
            """[{"libraryItemId":"book1","currentTime":50.0,"duration":1000.0,"progress":0.05,"isFinished":false,""" +
                """"lastUpdate":1000,"owner":{"notFor":["a"]}}]""",
        )
        val queue = queue()
        assertNull(queue.pendingPosition(ann, "book1"))
        assertTrue(queue.flush(server(), ann))
        assertEquals(emptyList<Any>(), batches)
        val again = account("new", "https://one.example", "ann")
        accounts = listOf(other, again)
        val restarted = queue()
        assertNull(restarted.pendingPosition(again, "book1"))
        assertTrue(restarted.flush(server(), again))
        assertEquals(emptyList<Any>(), batches)
        assertEquals(50.0, restarted.snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `starting again does not write the file`() {
        queue().enqueue(update("book1", 50.0, 1_000), ann)
        queueFile().setLastModified(1_000_000)
        assertEquals(50.0, queue().pendingPosition(ann, "book1")!!, 0.0)
        assertEquals(1_000_000, queueFile().lastModified())
    }

    @Test
    fun `a damaged file is kept as a copy, once`() = runTest {
        for (damaged in listOf("[{\"libraryItemId\":\"bo", "", "{}")) {
            keptCopies().forEach { it.delete() }
            queueFile().writeText(damaged)
            val queue = queue()
            assertTrue(queue.isEmpty)
            assertEquals(damaged, queueFile().readText())
            queue.enqueue(update("book1", 10.0, 1_000), ann)
            queue.enqueue(update("book2", 10.0, 1_000), ann)
            assertTrue(queue.flush(server(), ann))
            assertFalse(queueFile().exists())
            assertEquals(listOf(damaged), keptCopies().map { it.readText() })
        }
    }

    @Test
    fun `a write that fails keeps the stored places, and the next one brings both`() {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        val block = File(copies, "abs_progress_queue.json.tmp") // a folder there fails the write, like a full disk
        assertTrue(File(block, "x").mkdirs())
        queue.enqueue(update("book2", 20.0, 1_000), ann)
        assertEquals(listOf("book1"), queue().snapshot().map { it.libraryItemId })
        assertTrue(block.deleteRecursively())
        queue.enqueue(update("pod1", 30.0, 1_000), ann)
        assertEquals(3, queue().snapshot().size)
    }
    // ---- the two files, in any order of reads, failures and kills (beads_adagio-2y9) ----

    private val meanwhileFile get() = File(tmp.root, "abs_progress_queue.json.meanwhile")
    private val meanwhileAside get() = File(tmp.root, "aside.meanwhile")
    private fun makeMeanwhileUnreadable() = assertTrue(meanwhileFile.renameTo(meanwhileAside) && meanwhileFile.mkdir())
    private fun makeMeanwhileReadable() = assertTrue(meanwhileFile.delete() && meanwhileAside.renameTo(meanwhileFile))

    /** What the server got for [item], in order: it must never go back. */
    private fun assertNeverSentBack(item: String = "book1") {
        val times = batches.flatten().filter { it.libraryItemId == item }.map { it.currentTime }
        assertEquals("sent: $times", times.sorted(), times)
    }

    /** The file holds 50; a place read while it could not be read, 60, waits in the other one. The clock goes back each time. */
    private fun fileAndMeanwhile() {
        queue().enqueue(update("book1", 50.0, 1_000), ann)
        makeUnreadable()
        queue().enqueue(update("book1", 60.0, 500, readOrder = 1), ann)
        makeReadable()
        assertTrue(meanwhileFile.isFile)
    }

    @Test
    fun `while the other file can't be read, the file is not written and nothing is sent`() = runTest {
        fileAndMeanwhile()
        makeMeanwhileUnreadable()
        val stored = queueFile().readText()
        val queue = queue()
        queue.enqueue(update("book1", 70.0, 100, readOrder = 1), ann)
        assertFalse(queue.flush(server(), ann))
        assertEquals(emptyList<Any>(), batches)
        assertEquals(stored, queueFile().readText())

        makeMeanwhileReadable() // it goes on: the newest place wins
        assertEquals(70.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), ann))
        assertEquals(listOf(70.0), batches.flatten().map { it.currentTime })
        assertTrue(queue().isEmpty)
        assertFalse(meanwhileFile.exists())
    }

    @Test
    fun `killed while the other file can't be read, an older place is never sent after a newer one`() = runTest {
        fileAndMeanwhile()
        makeMeanwhileUnreadable()
        queue().apply {
            enqueue(update("book1", 70.0, 100, readOrder = 1), ann)
            flush(server(), ann)
        } // killed
        makeMeanwhileReadable()
        val queue = queue()
        assertTrue(queue.flush(server(), ann))
        assertNeverSentBack()
        assertTrue(queue().isEmpty)
    }

    @Test
    fun `killed after the newest places are written but before the file takes them, they still win`() = runTest {
        fileAndMeanwhile()
        makeMeanwhileUnreadable()
        val queue = queue()
        queue.enqueue(update("book1", 70.0, 100, readOrder = 1), ann)
        // The file was read. Taking the other one's places fails, as if killed before the file takes them.
        assertTrue(queueFile().renameTo(aside) && File(queueFile(), "x").mkdirs())
        makeMeanwhileReadable()
        assertEquals(70.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertFalse("not before the file has them", queue.flush(server(), ann))
        assertTrue(queueFile().deleteRecursively() && aside.renameTo(queueFile()))

        val restarted = queue()
        assertEquals(70.0, restarted.pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(restarted.flush(server(), ann))
        assertEquals(listOf(70.0), batches.flatten().map { it.currentTime })
        assertTrue(queue().isEmpty)
        assertFalse(meanwhileFile.exists())
    }

    @Test
    fun `when the file fails to take the other file's places, the next flush tries again`() = runTest {
        fileAndMeanwhile()
        makeMeanwhileUnreadable()
        val queue = queue()
        queue.enqueue(update("book1", 70.0, 100, readOrder = 1), ann)
        assertTrue(queueFile().renameTo(aside) && File(queueFile(), "x").mkdirs()) // the move fails
        makeMeanwhileReadable()
        assertFalse(queue.flush(server(), ann))
        assertTrue(queueFile().deleteRecursively() && aside.renameTo(queueFile()))
        assertTrue("no new place needed", queue.flush(server(), ann))
        assertEquals(listOf(70.0), batches.flatten().map { it.currentTime })
        assertFalse(meanwhileFile.exists())
        assertTrue(queue().isEmpty)
    }

    @Test
    fun `while the file fails to take the other file's places, the other one is not written again`() = runTest {
        fileAndMeanwhile()
        makeMeanwhileUnreadable()
        val queue = queue()
        queue.enqueue(update("book1", 70.0, 100, readOrder = 1), ann)
        assertTrue(queueFile().renameTo(aside) && File(queueFile(), "x").mkdirs()) // the move fails
        makeMeanwhileReadable()
        assertFalse(queue.flush(server(), ann))
        assertTrue(meanwhileFile.setLastModified(1_000_000))
        assertFalse(queue.flush(server(), ann))
        assertEquals(70.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertEquals(1_000_000, meanwhileFile.lastModified())
    }

    @Test
    fun `killed at each step of taking the other file's places, the newest one wins`() = runTest {
        fileAndMeanwhile() // killed before the two are read together
        assertEquals(60.0, queue().pendingPosition(ann, "book1")!!, 0.0)
        // The file takes them; killed before it is written: nothing changed. After: one file, with the newest place.
        val queue = queue()
        assertEquals(60.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertFalse(meanwhileFile.exists())
        assertEquals(60.0, queue().pendingPosition(ann, "book1")!!, 0.0)
        assertTrue(queue().flush(server(), ann))
        assertEquals(listOf(60.0), batches.flatten().map { it.currentTime })
    }

    // ---- single sign-on accounts, which have no user name (beads_adagio-10ev) ----

    private fun base64(text: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

    /** A made-up sign-in as Audiobookshelf hands it out: it names the server's user. */
    private fun token(userId: String, n: Int) =
        listOf("""{"alg":"HS256","typ":"JWT"}""", """{"userId":"$userId","username":"sso-$n","jti":"j$n","type":"access"}""")
            .joinToString(".") { base64(it) } + ".c2lnbmF0dXJl"

    private fun sso(id: String, userId: String, n: Int = 1, host: String = "https://one.example") =
        Account(id, id, AccountType.Audiobookshelf(host, null, accessToken = token(userId, n), refreshToken = token(userId, n + 100)))

    private val dee = sso("d", "11111111-aaaa-4aaa-8aaa-000000000001")

    @Test
    fun `a single sign-on account's place goes to the same user's account added again, or on a new phone`() = runTest {
        for (others in listOf(listOf(bob), emptyList())) {
            accounts = listOf(dee)
            queueFile().delete()
            queue().enqueue(update("book1", 10.0, 1_000), dee)
            val again = sso("d2", "11111111-aaaa-4aaa-8aaa-000000000001", n = 2)
            accounts = others + again
            val queue = queue()
            assertEquals(10.0, queue.pendingPosition(again, "book1")!!, 0.0)
            assertTrue(queue.flush(server(), again))
            assertEquals(10.0, sent.single().currentTime, 0.0)
            assertTrue(queue().isEmpty)
        }
    }

    @Test
    fun `a single sign-on user's place never goes to another one on the same server`() = runTest {
        val eve = sso("e", "22222222-bbbb-4bbb-8bbb-000000000002")
        accounts = listOf(dee, eve)
        queue().enqueue(update("book1", 10.0, 1_000), dee)
        for (present in listOf(listOf(dee, eve), listOf(eve))) {
            accounts = present
            val queue = queue()
            assertNull(queue.pendingPosition(eve, "book1"))
            assertTrue(queue.flush(server(), eve))
            assertEquals(emptyList<Any>(), batches)
            assertEquals(1, queue.snapshot().size)
        }
        val text = queueFile().readText()
        for (secret in listOf("11111111", "sso-", dee.type.let { (it as AccountType.Audiobookshelf).accessToken!! })) assertFalse(secret in text)
    }

    @Test
    fun `a place never goes to the same user on another server`() = runTest {
        val root = "root" // what older servers named their first user, on every server
        for ((mine, theirs) in listOf(ann to other, sso("r", root) to sso("r2", root, host = "https://two.example"))) {
            queueFile().delete()
            accounts = listOf(mine)
            queue().enqueue(update("book1", 10.0, 1_000), mine)
            accounts = listOf(theirs) // the account it was read with is gone
            val queue = queue()
            assertNull(queue.pendingPosition(theirs, "book1"))
            assertTrue(queue.flush(server(), theirs))
            assertEquals(emptyList<Any>(), batches)
            assertEquals(1, queue.snapshot().size)
        }
    }

    @Test
    fun `an odd sign-in token never breaks the queue, and the user name is used`() {
        fun payload(text: String) = "e30.${base64(text)}.c2lnbmF0dXJl"
        val odd = mapOf(
            "no dots" to "nodots",
            "empty" to "",
            "only dots" to "..",
            "bad base64" to "e30.%%%!.c2ln",
            "not JSON" to payload("not json"),
            "a JSON array" to payload("""["userId"]"""),
            "a number" to payload("""{"userId":5}"""),
            "true" to payload("""{"userId":true}"""),
            "null" to payload("""{"userId":null}"""),
            "an object" to payload("""{"userId":{"id":"x"}}"""),
            "blank" to payload("""{"userId":"  "}"""),
            "huge" to "e30." + "QUFB".repeat(1_000_000) + ".c2ln",
            "deeply nested" to payload("""{"userId":${"[".repeat(100_000)}${"]".repeat(100_000)}}"""),
        )
        for ((what, token) in odd) {
            queueFile().delete()
            val mine = Account("x", "x", AccountType.Audiobookshelf("https://one.example", "ann", accessToken = token, refreshToken = token))
            accounts = listOf(mine)
            queue().enqueue(update("book1", 10.0, 1_000), mine)
            val again = account("new", "https://one.example", "Ann")
            accounts = listOf(again)
            assertEquals(what, 10.0, queue().pendingPosition(again, "book1") ?: -1.0, 0.0)
        }
    }

    // ---- which server (beads_adagio-e9h7) ----------------------------------

    @Test
    fun `a place follows the user to the same server however it is typed, never to another port or path`() = runTest {
        val same = listOf("HTTPS://One.Example/", "https://one.example:443", "https://one.example:443/", "http://one.example")
        val elsewhere = listOf("https://one.example:8443", "https://one.example/abs", "http://one.example:13378")
        for (host in same + elsewhere) {
            queueFile().delete()
            batches.clear()
            accounts = listOf(ann)
            queue().enqueue(update("book1", 10.0, 1_000), ann)
            val again = account("new", host, "ann")
            accounts = listOf(again) // the account it was read with is gone
            val queue = queue()
            val expected = if (host in same) 10.0 else null
            assertEquals(host, expected, queue.pendingPosition(again, "book1"))
            assertTrue(queue.flush(server(), again))
            assertEquals(host, listOfNotNull(expected), batches.flatten().map { it.currentTime })
        }
        // A path with or without a slash at the end is one server; an IPv6 host's port is not part of its address.
        for ((first, then, same) in listOf(
            Triple("https://one.example/abs/", "https://one.example/abs", true),
            Triple("http://[::1]:8080", "http://[::1]:8080/", true),
            Triple("http://[::1]:8080", "http://[::1:8080]", false),
        )) {
            queueFile().delete()
            val mine = account("p", first, "ann")
            accounts = listOf(mine)
            queue().enqueue(update("book1", 10.0, 1_000), mine)
            val again = account("new", then, "ann")
            accounts = listOf(again)
            assertEquals("$first then $then", if (same) 10.0 else null, queue().pendingPosition(again, "book1"))
        }
    }

    @Test
    fun `an old place is held while two accounts are on one host, also on other ports`() = runTest {
        // Maybe one server under two addresses (a proxy): the place could be either person's.
        val annOnPort = account("a", "http://nas.example:13378", "ann")
        val bobProxied = account("b", "https://nas.example", "bob")
        accounts = listOf(annOnPort, bobProxied)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        for (account in accounts) {
            assertNull(queue.pendingPosition(account, "book1"))
            assertTrue(queue.flush(server(), account))
        }
        assertEquals(emptyList<Any>(), batches)
        assertEquals(50.0, queue().snapshot().single().currentTime, 0.0)
    }

    @Test
    fun `an old place stays held when the other account on the host has a newer place`() = runTest {
        // One server two ways: Bob's newer place marks the old one, which may still be Ann's or Bob's.
        val annOnPort = account("a", "http://nas.example:13378", "ann")
        val bobProxied = account("b", "https://nas.example", "bob")
        accounts = listOf(annOnPort, bobProxied)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        queue.enqueue(update("book1", 80.0, 2_000, readOrder = 1), bobProxied)
        assertNull(queue.pendingPosition(annOnPort, "book1"))
        assertTrue(queue.flush(server(), annOnPort))
        assertEquals(emptyList<Any>(), batches)
    }

    @Test
    fun `an old place of the only account is still sent after its server once said not found`() = runTest {
        accounts = listOf(ann)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        assertFalse(queue.flush(server("elsewhere"), ann)) // a proxy's 404 while the server restarts
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        clock += ABSProgressSyncQueue.ASK_AGAIN_AFTER // asked again only after a while (beads_adagio-nvm4)
        assertTrue(queue.flush(server(), ann))
        assertEquals(50.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `a host name with a dot at the end is the same host`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val again = account("new", "https://one.example.", "ann")
        accounts = listOf(again)
        assertEquals(10.0, queue().pendingPosition(again, "book1")!!, 0.0)

        queueFile().delete()
        accounts = listOf(ann, account("c", "https://one.example.:8443", "carl"))
        writeOldFile("book1" to 50.0)
        assertTrue(queue().flush(server(), ann))
        assertEquals("held: another account is on that host", emptyList<Any>(), batches)
    }

    // ---- an account's address edited (beads_adagio-ousq) ----------------------

    @Test
    fun `an account's places go with it when its address is edited, unless it is now another user`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val moved = account("a", "https://one.example:8443/abs", "ann")
        queue().accountEdited(ann, moved)
        accounts = listOf(moved, other)
        assertEquals(10.0, queue().pendingPosition(moved, "book1")!!, 0.0)
        assertTrue(queue().flush(server(), moved))
        assertEquals(10.0, sent.single().currentTime, 0.0)

        queueFile().delete()
        accounts = listOf(ann)
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val carl = account("a", "https://one.example:8443", "carl")
        queue().accountEdited(ann, carl)
        accounts = listOf(carl)
        assertNull(queue().pendingPosition(carl, "book1"))
    }

    @Test
    fun `an old place a server had a newer one for stays held when the account's address is edited`() = runTest {
        accounts = listOf(ann, other)
        writeOldFile("book1" to 50.0)
        val queue = queue()
        queue.synced(update("book1", 80.0, 2_000, readOrder = 1), ann)
        assertTrue(queue.flush(server(), ann)) // the mark is the server's now
        val moved = account("a", "https://one.example:8443", "ann")
        queue.accountEdited(ann, moved)
        accounts = listOf(moved, other)
        assertNull(queue().pendingPosition(moved, "book1"))
        assertTrue(queue().flush(server(), moved))
        assertEquals(emptyList<Any>(), batches)
    }

    @Test
    fun `an address edit during a flush to the old address doesn't wait, and the places it sent are not sent again`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } coAnswers { batches += firstArg<List<AbsProgressUpdate>>(); gate.await() }
        val moved = account("a", "https://one.example:8443", "ann")
        val flushing = async { queue.flush(api, ann) }
        runCurrent()
        accounts = listOf(moved, other)
        val editing = async { queue.accountEdited(ann, moved) }
        runCurrent()
        assertTrue("the edit doesn't wait for the old address", editing.isCompleted)
        gate.complete(Unit)
        flushing.await()
        assertTrue(queue.flush(server(), moved))
        assertEquals(1, batches.size)
        queue.enqueue(update("book1", 5.0, 500), moved) // older than what the server has
        assertNull(queue.pendingPosition(moved, "book1"))
    }

    @Test
    fun `after an address edit a flush to the new address waits for one still sending to the old address`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = server()
        coEvery { slow.batchUpdateProgress(any()) } coAnswers { batches += firstArg<List<AbsProgressUpdate>>(); gate.await() }
        val old = async { queue.flush(slow, ann) }
        runCurrent()
        val moved = account("a", "https://one.example:8443", "ann")
        accounts = listOf(moved, other)
        queue.accountEdited(ann, moved)
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 2), moved)
        val new = async { queue.flush(server(), moved) }
        runCurrent()
        assertEquals("nothing sent to the new address before the old send lands", 1, batches.size)
        gate.complete(Unit)
        old.await()
        assertTrue(new.await())
        assertEquals(20.0, batches.last().single().currentTime, 0.0)
    }

    @Test
    fun `the same user's account already on the new address waits for a send still on its way to the old one`() = runTest {
        val ann2 = account("a2", "https://one.example:8443", "Ann")
        accounts = listOf(ann, ann2)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = server()
        coEvery { slow.batchUpdateProgress(any()) } coAnswers { batches += firstArg<List<AbsProgressUpdate>>(); gate.await() }
        val old = async { queue.flush(slow, ann) }
        runCurrent()
        val moved = account("a", "https://one.example:8443", "ann")
        accounts = listOf(moved, ann2)
        queue.accountEdited(ann, moved)
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 2), moved)
        val other = async { queue.flush(server(), ann2) }
        runCurrent()
        assertEquals("nothing sent before the old send lands", 1, batches.size)
        gate.complete(Unit)
        old.await()
        assertTrue(other.await())
        assertEquals(20.0, batches.last().single().currentTime, 0.0)
    }

    @Test
    fun `a place enqueued while an address edit moves the places is moved too`() {
        val moved = account("a", "https://one.example:8443", "ann")
        var first = true
        var edit: Thread? = null
        lateinit var queue: ABSProgressSyncQueue
        queue = ABSProgressSyncQueue(queueFile(), copies) {
            val seen = accounts
            if (first) {
                first = false
                accounts = listOf(moved, other)
                edit = kotlin.concurrent.thread { queue.accountEdited(ann, moved) }.also { it.join(300) }
            }
            seen
        }
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann) // read with the account as it was
        edit!!.join()
        assertEquals(10.0, queue.pendingPosition(moved, "book1")!!, 0.0)
    }

    @Test
    fun `places from playback that started before an address edit go to the new address`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann)
        val moved = account("a", "https://one.example:8443", "ann")
        accounts = listOf(moved, other)
        queue.accountEdited(ann, moved)
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 2), ann) // the account as playback had it
        assertEquals(20.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertEquals(20.0, queue.pendingPosition(moved, "book1")!!, 0.0)
        queue.synced(update("book2", 50.0, 3_000, readOrder = 4), ann)
        queue.enqueue(update("book2", 30.0, 2_500, readOrder = 3), moved)
        assertNull("the server has a newer one", queue.pendingPosition(moved, "book2"))
        assertTrue(queue.flush(server(), moved))
        assertEquals(listOf(20.0), batches.flatten().map { it.currentTime })

        // Edited twice in a row: they follow to the last address.
        queue.enqueue(update("book1", 40.0, 4_000, readOrder = 5), ann)
        val again = account("a", "https://three.example", "ann")
        accounts = listOf(again, other)
        queue.accountEdited(moved, again)
        assertEquals(40.0, queue.pendingPosition(again, "book1")!!, 0.0)
    }

    @Test
    fun `a removed account's places of the same user go along with an address edit, another account's stay`() = runTest {
        val gone = account("gone", "https://one.example", "Ann")
        val ann2 = account("a2", "https://one.example", "ann")
        accounts = listOf(gone, ann, ann2)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), gone)
        queue.enqueue(update("book2", 20.0, 2_000, readOrder = 2), ann2)
        val moved = account("a", "https://one.example:8443", "ann")
        accounts = listOf(moved, ann2)
        queue.accountEdited(ann, moved)
        assertEquals(10.0, queue.pendingPosition(moved, "book1")!!, 0.0)
        assertEquals("still at the old address", 20.0, queue.pendingPosition(ann2, "book2")!!, 0.0)
        assertNull(queue.pendingPosition(moved, "book2"))
    }

    @Test
    fun `after an address edit an older place than the one the server has is still refused`() = runTest {
        val queue = queue()
        queue.synced(update("book1", 50.0, 2_000, readOrder = 2), ann)
        val moved = account("a", "https://one.example:8443", "ann")
        queue.accountEdited(ann, moved)
        accounts = listOf(moved, other)
        queue.enqueue(update("book1", 20.0, 1_500, readOrder = 1), moved)
        assertNull(queue.pendingPosition(moved, "book1"))
    }

    // ---- one user, two accounts; two flushes at once (beads_adagio-e9h7) -------

    @Test
    fun `the same user's newest place on a server is there for both of their accounts`() = runTest {
        val ann2 = account("a2", "https://one.example", "Ann")
        accounts = listOf(ann, ann2)
        val queue = queue()
        queue.enqueue(update("book1", 60.0, 1_000, readOrder = 1), ann2)
        queue.enqueue(update("book1", 90.0, 2_000, readOrder = 2), ann)
        assertEquals(90.0, queue.pendingPosition(ann2, "book1")!!, 0.0)
        assertTrue(queue.flush(server(), ann2))
        assertEquals(listOf(90.0), batches.flatten().map { it.currentTime })
        assertTrue(queue.isEmpty)
    }

    @Test
    fun `the same user's two accounts on a server flush one at a time, so the newer place lands last`() = runTest {
        val ann2 = account("a2", "https://one.example", "Ann")
        accounts = listOf(ann, ann2)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = server()
        coEvery { slow.batchUpdateProgress(any()) } coAnswers { gate.await(); batches += firstArg<List<AbsProgressUpdate>>() }
        val first = async { queue.flush(slow, ann) }
        runCurrent()
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 2), ann2)
        val second = async { queue.flush(server(), ann2) }
        runCurrent()
        gate.complete(Unit)
        first.await()
        second.await()
        assertEquals(20.0, batches.last().single().currentTime, 0.0)
    }


    @Test
    fun `the same user's newest place wins over their other account's older one on that server`() = runTest {
        val ann2 = account("a2", "https://one.example", "Ann")
        accounts = listOf(ann, ann2)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = 1), ann2)
        queue.synced(update("book1", 50.0, 2_000, readOrder = 2), ann)
        assertTrue(queue.flush(server(), ann2))
        assertEquals("the server has the newer one", emptyList<Any>(), batches)
        queue.enqueue(update("book1", 20.0, 1_500, readOrder = 1), ann2) // read before 50, queued after
        assertTrue(queue.flush(server(), ann2))
        assertEquals(emptyList<Any>(), batches)

        queue.enqueue(update("book1", 90.0, 3_000, readOrder = 3), ann2)
        queue.enqueue(update("book1", 60.0, 2_500, readOrder = 2), ann)
        assertTrue(queue.flush(server(), ann))
        assertTrue(queue.flush(server(), ann2))
        assertEquals(listOf(90.0), batches.flatten().map { it.currentTime })
    }

    @Test
    fun `two flushes for one account at once send its places once`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } coAnswers { batches += firstArg<List<AbsProgressUpdate>>(); gate.await() }
        val first = async { queue.flush(api, ann) }
        val second = async { queue.flush(api, ann) }
        runCurrent()
        gate.complete(Unit)
        assertTrue(first.await())
        assertTrue(second.await())
        assertEquals(1, batches.size)
    }

    // ---- Delete All My Data (beads_adagio-4ifr, beads_adagio-wewf) -------------

    @Test
    fun `delete all removes the file, the meanwhile file and copies, and forgets the places`() {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val meanwhile = File(tmp.root, "abs_progress_queue.json.meanwhile").apply { writeText("[]") }
        val copy = File(copies, "abs_progress_queue.json.123.unreadable").apply { writeText("x") }
        val notOurs = File(copies, "settings.json.123.unreadable").apply { writeText("x") }
        assertTrue(queueFile().exists())

        queue.deleteAll()

        assertFalse(queueFile().exists())
        assertFalse(meanwhile.exists())
        assertFalse(copy.exists())
        assertTrue(notOurs.exists())
        assertEquals(emptyList<Any>(), queue.snapshot())
        assertNull(queue.pendingPosition(ann, "book1"))
        assertEquals(emptyList<Any>(), queue().snapshot())
    }

    @Test
    fun `a place read before delete all is not queued or written afterwards`() {
        val queue = queue()
        val beforeFinal = queue.nextReadOrder() // a final sync on stop
        val beforeSync = queue.nextReadOrder() // a sync still running
        queue.deleteAll()

        queue.enqueue(update("book1", 10.0, 1_000, readOrder = beforeFinal), ann)
        queue.synced(update("book2", 20.0, 1_000, readOrder = beforeSync), ann)

        assertFalse(queueFile().exists())
        assertFalse(File(tmp.root, "abs_progress_queue.json.meanwhile").exists())
        assertEquals(emptyList<Any>(), queue.snapshot())

        queue.enqueue(update("book1", 30.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        assertEquals(30.0, queue().pendingPosition(ann, "book1")!!, 0.0)
    }

    @Test
    fun `a flush that was sending at delete all writes nothing back`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        val api = server()
        coEvery { api.batchUpdateProgress(any()) } answers { queue.deleteAll() }

        queue.flush(api, ann)

        assertFalse(queueFile().exists())
        assertEquals(emptyList<Any>(), queue.snapshot())
        assertEquals("nothing kept as sent either", emptyList<Any>(), queue.sentPlaces())
    }

    @Test
    fun `a sync that ends after delete all keeps nothing as sent`() {
        val queue = queue()
        val before = queue.nextReadOrder()
        queue.deleteAll()

        queue.synced(update("book1", 20.0, 1_000, readOrder = before), ann)

        assertEquals(emptyList<Any>(), queue.sentPlaces())
        queue.synced(update("book1", 30.0, 1_000, readOrder = queue.nextReadOrder()), ann)
        assertEquals(listOf(30.0), queue.sentPlaces().map { it.currentTime })
    }

    @Test
    fun `delete all removes a temporary file left by older versions`() {
        val old = File(tmp.root, "abs_progress_queue.json.tmp").apply { writeText("[]") }
        queue().deleteAll()
        assertFalse(old.exists())
    }

    // ---- leftovers (beads_adagio-nvm4) -------------------------------------

    private val key get() = File(copies, "abs_progress_queue.json.key")

    /** The owner hash before beads_adagio-nvm4: MD5, with no salt. */
    private fun oldHash(item: String, user: String) = UUID.nameUUIDFromBytes("$item one.example $user".toByteArray()).toString()

    private fun writeOwnedFile(vararg places: Triple<String, String, String>) = queueFile().writeText(
        places.joinToString(",", "[", "]") { (item, accountId, user) ->
            """{"libraryItemId":"$item","currentTime":50.0,"duration":1000.0,"progress":0.05,"isFinished":false,""" +
                """"lastUpdate":1000,"owner":{"accountId":"$accountId","user":"$user"}}"""
        },
    )

    private fun storedUsers() = Json { ignoreUnknownKeys = true }
        .decodeFromString<List<AbsProgressUpdate>>(queueFile().readText()).associate { it.libraryItemId to it.owner?.user }

    @Test
    fun `the user hash is keyed with a random salt kept out of backup`() {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        val user = storedUsers().getValue("book1")!!
        val plain = "book1 one.example name ann"
        assertNotEquals(oldHash("book1", "name ann"), user)
        assertNotEquals(MessageDigest.getInstance("SHA-256").digest(plain.toByteArray()).joinToString("") { "%02x".format(it) }, user)
        assertEquals(32, key.readBytes().size)
        assertEquals("not beside the backed-up file", listOf("abs_progress_queue.json"), tmp.root.list()!!.filter { it != "copies" })
        queue().enqueue(update("book1", 20.0, 2_000), ann)
        assertEquals("the same salt after a restart", user, storedUsers().getValue("book1"))
    }

    @Test
    fun `places with the old hash are re-keyed for the user's account here, another user's are not`() = runTest {
        writeOwnedFile(
            Triple("book1", "a", oldHash("book1", "name ann")),
            Triple("book2", "gone", oldHash("book2", "name ann")), // ann's from an account deleted before
            Triple("pod1", "a", oldHash("pod1", "name carl")), // account a was carl's then
        )
        val queue = queue()
        assertEquals(50.0, queue.pendingPosition(ann, "book1")!!, 0.0)
        assertEquals(50.0, queue.pendingPosition(ann, "book2")!!, 0.0)
        assertNull(queue.pendingPosition(ann, "pod1"))
        val users = storedUsers()
        assertEquals(64, users.getValue("book1")!!.length)
        assertEquals(users.getValue("book1")!!.length, users.getValue("book2")!!.length)
        assertEquals("left as it was", oldHash("pod1", "name carl"), users.getValue("pod1"))

        assertTrue(queue.flush(server(), ann))
        assertEquals(listOf("book1", "book2"), sent.map { it.libraryItemId }.sorted())
        assertEquals(listOf("pod1"), queue().snapshot().map { it.libraryItemId })
    }

    @Test
    fun `while the salt can't be read, nothing is sent, and then only to the account it was read with`() = runTest {
        assertTrue(key.mkdir())
        val twin = account("t", "https://one.example", "ann")
        accounts = listOf(ann, twin)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        assertFalse(queue.flush(server(), twin))
        assertFalse(queue.flush(server(), ann))
        assertEquals(emptyList<Any>(), batches)

        assertTrue(key.delete())
        val restarted = queue()
        assertTrue(restarted.flush(server(), twin))
        assertEquals(emptyList<Any>(), batches)
        assertTrue(restarted.flush(server(), ann))
        assertEquals(10.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `while the salt can't be read, an account changed to another user gets none of the places before`() = runTest {
        queue().enqueue(update("book1", 10.0, 1_000), ann)
        assertTrue(key.delete() && key.mkdir())
        val changed = account("a", "https://one.example", "carl")
        accounts = listOf(changed)
        assertFalse(queue().flush(server(), changed))
        assertEquals(emptyList<Any>(), batches)
        assertEquals(1, queue().snapshot().size)
    }

    @Test
    fun `old-hash places move with an address edit that is the first use after the upgrade`() = runTest {
        writeOwnedFile(Triple("book1", "a", oldHash("book1", "name ann")))
        val moved = account("a", "https://new.example", "ann")
        accounts = listOf(moved, bob, other)
        queue().accountEdited(ann, moved)
        assertTrue(queue().flush(server(), moved))
        assertEquals(50.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `a 404 for every item drops no expired place until the server is shown to be there`() = runTest {
        accounts = listOf(ann)
        val queue = queue()
        queue.enqueue(update("gone", 10.0, 1_000), ann)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER + 1
        val api = server("none")
        coEvery { api.getMe() } throws AudiobookshelfApiException.ServerError(404) // a wrong path, or a proxy reloading
        assertFalse(queue.flush(api, ann))
        assertEquals(1, queue().snapshot().size)

        coEvery { api.getMe() } returns AbsUser()
        assertFalse(queue.flush(api, ann))
        assertEquals(emptyList<Any>(), queue().snapshot())
    }

    @Test
    fun `an item back after a 404 for every item is sent, and its expired place is not dropped`() = runTest {
        accounts = listOf(ann)
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER + 1
        val blip = server("none")
        coEvery { blip.getMe() } throws AudiobookshelfApiException.ServerError(404) // a proxy reloading
        assertFalse(queue.flush(blip, ann))

        clock += 1 // back well within ABSProgressSyncQueue.ASK_AGAIN_AFTER
        assertTrue(queue.flush(server("book1"), ann))
        assertEquals(10.0, sent.single().currentTime, 0.0)
        assertEquals(emptyList<Any>(), queue().snapshot())
    }

    @Test
    fun `a 404 next to a found item drops the expired place without asking who is signed in`() = runTest {
        accounts = listOf(ann)
        val queue = queue()
        queue.enqueue(update("gone", 10.0, 1_000), ann)
        queue.enqueue(update("book1", 20.0, 1_000), ann)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER + 1
        val api = server()
        assertFalse(queue.flush(api, ann))
        assertEquals(listOf("book1"), sent.map { it.libraryItemId })
        assertEquals(emptyList<Any>(), queue().snapshot())
        coVerify(exactly = 0) { api.getMe() }
    }

    @Test
    fun `a deleted account's places stay until the same user is back, and expire if no one comes`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("book2", 20.0, 1_000), ann)
        accounts = listOf(bob) // ann's account deleted
        assertTrue(queue().flush(server(), bob))
        assertEquals(emptyList<Any>(), sent)
        assertEquals("kept, also after a restart", 2, queue().snapshot().size)

        val again = account("new", "https://one.example", "Ann")
        accounts = listOf(bob, again)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER // not expired yet
        assertFalse(queue().flush(server("book1"), again))
        assertEquals(listOf("book1"), sent.map { it.libraryItemId })

        accounts = listOf(bob) // deleted again; book2 is past the bound and no one here can take it
        clock += 1
        assertTrue(queue().flush(server(), bob))
        assertEquals(emptyList<Any>(), queue().snapshot())
        assertFalse(queueFile().exists())
    }

    @Test
    fun `a place no account here can take expires, one that can is kept however old`() = runTest {
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        queue.enqueue(update("pod1", 30.0, 1_000), other)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER + 1

        accounts = emptyList() // not read yet
        assertTrue(queue().flush(server(), bob))
        assertEquals(2, queue().snapshot().size)

        accounts = listOf(bob, other) // ann's account is gone, without a delete: a restore on a new phone
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER
        assertTrue(queue().flush(server(), bob))
        assertEquals(2, queue().snapshot().size)
        clock += 1
        assertTrue(queue().flush(server(), bob))
        assertEquals(listOf("pod1"), queue().snapshot().map { it.libraryItemId })
    }

    @Test
    fun `a place for an item its server no longer has expires, unless another account here may take it`() = runTest {
        accounts = listOf(ann, other)
        writeOldFile("book1" to 50.0) // whose is not known: it may be the other server's
        val queue = queue()
        queue.enqueue(update("gone", 10.0, 1_000), ann)
        clock = 1_000 + ABSProgressSyncQueue.EXPIRES_AFTER + 1
        assertFalse(queue.flush(server("book2"), ann))
        assertEquals(listOf("book1"), queue().snapshot().map { it.libraryItemId })
    }

    @Test
    fun `a server is asked about an item once per session`() = runTest {
        val api = server()
        val queue = queue()
        queue.enqueue(update("book1", 10.0, 1_000), ann)
        assertTrue(queue.flush(api, ann))
        queue.enqueue(update("book1", 20.0, 2_000, readOrder = 1), ann)
        assertTrue(queue.flush(api, ann))
        coVerify(exactly = 1) { api.hasItem("book1") }
        assertEquals(20.0, sent.single().currentTime, 0.0)
    }

    @Test
    fun `an item a server does not have is asked about again only after a while`() = runTest {
        val api = server()
        val queue = queue()
        queue.enqueue(update("gone", 10.0, 1_000), ann)
        repeat(3) { assertFalse(queue.flush(api, ann)) }
        coVerify(exactly = 1) { api.hasItem("gone") }
        clock += ABSProgressSyncQueue.ASK_AGAIN_AFTER
        assertFalse(queue.flush(api, ann))
        coVerify(exactly = 2) { api.hasItem("gone") }
    }

    @Test
    fun `a server error stops the flush at the first item, and the items are asked about again`() = runTest {
        val queue = queue()
        for (id in listOf("book1", "book2", "pod1")) queue.enqueue(update(id, 10.0, 1_000), ann)
        val api = server()
        coEvery { api.hasItem(any()) } throws AudiobookshelfApiException.ServerError(503)
        assertFalse(queue.flush(api, ann))
        coVerify(exactly = 1) { api.hasItem(any()) }
        coVerify(exactly = 0) { api.batchUpdateProgress(any()) }
        assertEquals(3, queue().snapshot().size)

        coEvery { api.hasItem(any()) } returns true
        assertTrue(queue.flush(api, ann))
        assertEquals(3, sent.size)
    }

    @Test
    fun `a file that stays unreadable is set aside after a while, and the places read since are sent`() = runTest {
        queue().enqueue(update("book1", 50.0, 1_000), ann)
        makeUnreadable()
        val queue = queue()
        queue.enqueue(update("book2", 70.0, 2_000, readOrder = 1), ann)
        assertFalse(queue.flush(server(), ann))
        clock += ABSProgressSyncQueue.SET_ASIDE_AFTER - 1
        assertFalse(queue.flush(server(), ann))
        assertEquals(emptyList<Any>(), sent)

        clock += 1
        assertTrue(queue.flush(server(), ann))
        assertEquals(listOf("book2"), sent.map { it.libraryItemId })
        assertEquals("set aside, not wiped", 1, keptCopies().size)
        assertFalse(queueFile().exists())
        assertFalse(File(tmp.root, "abs_progress_queue.json.meanwhile").exists())
    }
}
