package com.adagiostream.android.service.playlist

import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/** beads_adagio-aeie: groups and entries of a custom playlist reorder as on iOS, and the order is stored. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CustomPlaylistReorderTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val context = RuntimeEnvironment.getApplication()
    private fun persistence() = PersistenceService(context, Json { ignoreUnknownKeys = true }, isUpgradeInstall = { false })

    private fun entry(n: Int) = CustomPlaylistEntry(name = "E$n", streamURL = "https://a.example/$n", sourceChannelID = "src$n")
    private val a = CustomPlaylistGroup(name = "A", entries = listOf(entry(1), entry(2), entry(3)))
    private val b = CustomPlaylistGroup(name = "B", entries = listOf(entry(4)))
    private val c = CustomPlaylistGroup(name = "C")
    private val playlist = CustomPlaylist(name = "P", groups = listOf(a, b, c))

    private suspend fun seeded(): CustomPlaylistManager {
        persistence().saveCustomPlaylists(listOf(playlist))
        return reread()
    }

    /** As at a restart: a new manager reading the stored file. */
    private suspend fun reread() = CustomPlaylistManager(persistence(), context).also { m -> m.isLoaded.first { it } }

    @Test
    fun `moving groups keeps their order after a restart`() = runTest {
        seeded().moveGroups(2, 0, playlist.id).await()

        val reread = reread().playlists.value.single()
        assertEquals(listOf(c, a, b), reread.groups)
    }

    @Test
    fun `moving entries keeps their order after a restart, with the same ids and channels`() = runTest {
        seeded().orderEntries(listOf(a.entries[1].id, a.entries[2].id, a.entries[0].id), a.id, playlist.id).await()

        val reread = reread().playlists.value.single()
        assertEquals(listOf(a.entries[1], a.entries[2], a.entries[0]), reread.groups[0].entries)
        assertEquals(listOf(b, c), reread.groups.drop(1))
    }

    @Test
    fun `the export lists groups and entries in the new order`() = runTest {
        val manager = seeded()
        manager.moveGroups(1, 0, playlist.id).await()
        manager.orderEntries(listOf(a.entries[2].id, a.entries[0].id, a.entries[1].id), a.id, playlist.id).await()

        val names = manager.exportAsM3U(playlist.id).lines().filter { it.startsWith("#EXTINF") }.map { it.substringAfterLast(',') }
        assertEquals(listOf("E4", "E3", "E1", "E2"), names)
    }

    @Test
    fun `a group move past either end, to the same place, or the same entry order stores nothing and is not an error`() = runTest {
        val manager = seeded()
        val before = manager.playlists.value

        manager.moveGroups(0, 3, playlist.id).await()
        manager.moveGroups(-1, 0, playlist.id).await()
        manager.moveGroups(1, 1, playlist.id).await()
        manager.orderEntries(a.entries.map { it.id }, a.id, playlist.id).await()
        manager.orderEntries(listOf(a.entries[1].id), "gone", playlist.id).await()

        assertNull(manager.saveError.value)
        assertSame(before, manager.playlists.value)
        // The groups: a timestamp written in the same millisecond as its default is read back as a new one.
        assertEquals(before.single().groups, reread().playlists.value.single().groups)
    }

    @Test
    fun `an entry order from before a change stored meanwhile loses and brings back nothing`() = runTest {
        val manager = seeded()
        val (e1, e2, e3) = a.entries
        // The order dragged, from the list as it was: then, before it is stored, E2 is removed and E5 added.
        val dragged = listOf(e3.id, e2.id, e1.id)
        manager.removeEntry(e2.id, a.id, playlist.id) // changes run in call order
        val e5 = entry(5)
        manager.addEntry(e5, a.id, playlist.id).await()

        manager.orderEntries(dragged, a.id, playlist.id).await()

        assertEquals(listOf(e3, e1, e5), reread().playlists.value.single().groups[0].entries)
    }
}
