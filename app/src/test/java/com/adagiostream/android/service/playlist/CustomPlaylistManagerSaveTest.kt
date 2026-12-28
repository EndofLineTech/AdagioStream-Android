package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/** beads_adagio-8c9: a playlist change that can't be stored is undone and reported, and does not crash. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CustomPlaylistManagerSaveTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `a failed save undoes the change and says so until the next one works`() = runTest {
        var stored = listOf(CustomPlaylist(name = "Old"))
        var full = true
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(stored) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
                if (full) throw IOException("https://u:p@secret.example")
                stored = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        manager.addPlaylist(CustomPlaylist(name = "New"))
        assertEquals(listOf("Old"), manager.playlists.value.map { it.name })
        assertEquals("Could not save your playlists.", manager.saveError.value)

        full = false
        manager.addPlaylist(CustomPlaylist(name = "New"))
        assertEquals(listOf("Old", "New"), manager.playlists.value.map { it.name })
        assertEquals(stored, manager.playlists.value)
        assertNull(manager.saveError.value)
    }

    private val old = CustomPlaylist(name = "Old")
    private var onDisk = listOf(old)

    @Test
    fun `changes made during the read at launch are added to the stored playlists, in order`() = runTest {
        val read = CompletableDeferred<Unit>()
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } coAnswers { onDisk.let { read.await(); Result.success(it) } }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers { onDisk = firstArg() }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        manager.renamePlaylist(old.id, "Renamed")
        val new = CustomPlaylist(name = "New").also { manager.addPlaylist(it) }
        val group = CustomPlaylistGroup(name = "Group").also { manager.addGroup(it, new.id) }
        manager.addEntry(CustomPlaylistEntry(name = "Shared", streamURL = "https://a.example/1"), group.id, new.id)
        assertEquals(listOf(old), onDisk)

        read.complete(Unit)
        assertEquals(listOf("Renamed", "New"), onDisk.map { it.name })
        assertEquals(listOf("Shared"), onDisk[1].groups.single().entries.map { it.name })
        assertEquals(onDisk, manager.playlists.value)
    }

    @Test
    fun `a change made while another is being stored is kept when that one fails`() = runTest {
        val firstSave = CompletableDeferred<Unit>()
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } coAnswers {
                if (!firstSave.isCompleted) {
                    firstSave.await()
                    throw IOException("full")
                }
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        manager.addPlaylist(CustomPlaylist(name = "Fails"))
        manager.addPlaylist(CustomPlaylist(name = "Kept"))
        firstSave.complete(Unit)

        assertEquals(listOf("Old", "Kept"), onDisk.map { it.name })
        assertEquals(onDisk, manager.playlists.value)
    }

    @Test
    fun `deleting everything waits for a change being stored and later ones start from an empty list`() = runTest {
        val save = CompletableDeferred<Unit>()
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } coAnswers {
                save.await()
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        manager.addPlaylist(CustomPlaylist(name = "Before"))
        val reset = launch(UnconfinedTestDispatcher(testScheduler)) { manager.resetAll() }
        manager.addPlaylist(CustomPlaylist(name = "After"))
        save.complete(Unit)
        reset.join()

        assertEquals(listOf("After"), onDisk.map { it.name })
        assertEquals(onDisk, manager.playlists.value)
    }

    private fun persistence(read: () -> Result<List<CustomPlaylist>>) = mockk<PersistenceService> {
        coEvery { loadCustomPlaylistsResult() } answers { read() }
        coEvery { pendingOldFavorites() } returns emptyList()
        coEvery { saveCustomPlaylists(any()) } answers { onDisk = firstArg() }
    }

    @Test
    fun `playlists that can't be read for a moment are never replaced, and are read again at the next change`() = runTest {
        var readable = false
        val manager = CustomPlaylistManager(
            persistence { if (readable) Result.success(onDisk) else Result.failure(IOException("busy")) }, RuntimeEnvironment.getApplication(),
        )

        manager.addPlaylist(CustomPlaylist(name = "Refused"))
        assertEquals(listOf(old), onDisk)
        // beads_adagio-lqf4, deuc.1: says why, and not Delete All My Data, as they can be read again (iOS:
        // StoredDataProblem.locked's message for "playlists").
        assertEquals("Your playlists can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.", manager.saveError.value)

        readable = true
        manager.addPlaylist(CustomPlaylist(name = "New"))
        assertEquals(listOf("Old", "New"), onDisk.map { it.name })
        assertEquals(onDisk, manager.playlists.value)
        assertNull(manager.saveError.value)
        assertNull(manager.loadError.value)
    }

    @Test
    fun `playlists that are broken for good don't keep new ones from being saved`() = runTest {
        val manager = CustomPlaylistManager(persistence { Result.failure(SerializationException("broken")) }, RuntimeEnvironment.getApplication())
        manager.addPlaylist(CustomPlaylist(name = "New"))
        assertEquals(listOf("New"), onDisk.map { it.name })
        assertNull(manager.saveError.value)
    }

    /** beads_adagio-g9c: a later change that does work must not hide that the channel was not added. */
    @Test
    fun `a channel for a playlist or group that was not saved is reported, not dropped without a word`() = runTest {
        var full = true
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
        val entry = CustomPlaylistEntry(name = "Shared", streamURL = "https://a.example/1")

        val playlist = CustomPlaylist(name = "New").also { manager.addPlaylist(it) }
        full = false
        val group = CustomPlaylistGroup(name = "Group").also { manager.addGroup(it, playlist.id) }
        manager.addEntry(entry, group.id, playlist.id)
        assertEquals(CustomPlaylistManager.GONE_ERROR, manager.saveError.value)
        assertEquals(listOf(old), onDisk)

        // In a playlist that is there, a group that is not.
        manager.renamePlaylist(old.id, "Old")
        assertNull(manager.saveError.value)
        manager.addEntry(entry, "missing", old.id)
        assertEquals(CustomPlaylistManager.GONE_ERROR, manager.saveError.value)
        assertEquals(listOf("Old"), onDisk.map { it.name })
    }

    /** beads_adagio-b9s8/deuc.2: a screen can wait for its change and close only once it is stored. */
    @Test
    fun `adding a playlist or an entry answers whether it was stored`() = runTest {
        var full = true
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
        val playlist = CustomPlaylist(name = "New", groups = listOf(CustomPlaylistGroup(name = "Group")))
        val entry = CustomPlaylistEntry(name = "Shared", streamURL = "https://a.example/1")

        assertEquals("Could not save your playlists.", manager.addPlaylist(playlist).await())
        assertEquals(CustomPlaylistManager.GONE_ERROR, manager.addEntry(entry, playlist.groups[0].id, playlist.id).await())
        full = false
        assertNull(manager.addPlaylist(playlist).await())
        assertNull(manager.addEntry(entry, playlist.groups[0].id, playlist.id).await())
        assertEquals(listOf(entry), onDisk[1].groups[0].entries)
    }

    /** z1na: each change answers its own reason, not that of a change made after it. */
    @Test
    fun `a change answers why it failed, not why a later one did`() = runTest {
        var reads = 0
        val persistence = mockk<PersistenceService> {
            // The read at launch and the first change's fail; the second change's works.
            coEvery { loadCustomPlaylistsResult() } answers {
                if (reads++ < 2) Result.failure(IOException("busy")) else Result.success(onDisk)
            }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } throws IOException("full")
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        val first = manager.addPlaylist(CustomPlaylist(name = "First"))
        val second = manager.addPlaylist(CustomPlaylist(name = "Second"))
        assertEquals("Could not save your playlists.", second.await())
        assertEquals("Your playlists can't be read right now. Restart your phone and try again. If this keeps happening, start over with Settings → Advanced → Delete All My Data.", first.await())
    }

    /** beads_adagio-deuc.3: a screen left open on a deleted playlist is not told a save failed. */
    @Test
    fun `changing a playlist that is gone is not a save error, but adding to it is`() = runTest {
        val manager = CustomPlaylistManager(persistence { Result.success(onDisk) }, RuntimeEnvironment.getApplication())

        manager.renameGroup("g", "Renamed", "gone")
        manager.deleteGroup("g", "gone")
        manager.moveGroups(0, 1, "gone")
        manager.removeEntry("e", "g", "gone")
        manager.orderEntries(listOf("e"), "g", "gone")
        assertNull(manager.saveError.value)
        assertEquals(listOf(old), onDisk)

        manager.addGroup(CustomPlaylistGroup(name = "Group"), "gone")
        assertEquals(CustomPlaylistManager.GONE_ERROR, manager.saveError.value)
        assertEquals(listOf(old), onDisk)
    }

    /** PR #117 review: a stale change has nothing to store, so it must not hide an earlier failure. */
    @Test
    fun `a change to a playlist that is gone stores nothing and keeps an earlier error`() = runTest {
        var full = true
        var saves = 0
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
                saves++
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
        manager.addPlaylist(CustomPlaylist(name = "Lost"))
        assertEquals("Could not save your playlists.", manager.saveError.value)
        full = false
        saves = 0

        manager.deleteGroup("g", "gone")
        manager.renameGroup("g", "Renamed", "gone")
        manager.deletePlaylist("gone")
        assertEquals(0, saves)
        assertEquals("Could not save your playlists.", manager.saveError.value)
    }

    /** deuc.6: a group for a playlist whose creation was not saved fails too, so there is still an error (now that it is gone: 70sd). */
    @Test
    fun `a group added alone to a playlist that was not saved keeps the error`() = runTest {
        var full = true
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers {
                if (full) throw IOException("full")
                onDisk = firstArg()
            }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())
        val playlist = CustomPlaylist(name = "Lost").also { manager.addPlaylist(it) }
        full = false

        manager.addGroup(CustomPlaylistGroup(name = "Group"), playlist.id)
        assertEquals(CustomPlaylistManager.GONE_ERROR, manager.saveError.value)
        assertEquals(listOf(old), onDisk)
    }
}
