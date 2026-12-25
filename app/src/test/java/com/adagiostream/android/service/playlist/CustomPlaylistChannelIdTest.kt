package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/** beads_adagio-fgnl: entries' sourceChannelID follows its channel's new ID. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CustomPlaylistChannelIdTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun entry(id: String, source: String?) = CustomPlaylistEntry(id = id, name = id, streamURL = "https://a.example/$id", sourceChannelID = source)
    private val playlist = CustomPlaylist(
        id = "p", name = "P", createdAt = 1, updatedAt = 1,
        groups = listOf(CustomPlaylistGroup(id = "g", name = "G", entries = listOf(entry("e1", "a:L"), entry("e2", "u:other"), entry("e3", null)))),
    )
    private val ids = mapOf("a:L" to "a:N")

    @Test
    fun `mapped sources change, the rest stays, and a second run writes nothing`() = runTest {
        var onDisk = listOf(playlist)
        val persistence = mockk<PersistenceService> {
            coEvery { loadCustomPlaylistsResult() } answers { Result.success(onDisk) }
            coEvery { pendingOldFavorites() } returns emptyList()
            coEvery { saveCustomPlaylists(any()) } answers { onDisk = firstArg() }
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        assertEquals(1, manager.renameSourceChannelIds(ids))
        assertEquals(listOf("a:N", "u:other", null), onDisk.single().groups.single().entries.map { it.sourceChannelID })
        assertEquals(listOf("e1", "e2", "e3"), onDisk.single().groups.single().entries.map { it.id })
        assertEquals(onDisk, manager.playlists.value)

        assertEquals(0, manager.renameSourceChannelIds(ids))
        coVerify(exactly = 1) { persistence.saveCustomPlaylists(any()) }
    }

    @Test
    fun `playlists that can't be read are never written`() = runTest {
        val persistence = mockk<PersistenceService>(relaxed = true) {
            coEvery { loadCustomPlaylistsResult() } returns Result.failure(IOException("busy"))
        }
        val manager = CustomPlaylistManager(persistence, RuntimeEnvironment.getApplication())

        assertEquals(0, manager.renameSourceChannelIds(ids))
        coVerify(exactly = 0) { persistence.saveCustomPlaylists(any()) }
    }
}
