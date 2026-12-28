package com.adagiostream.android.ui.screens.m3us

import androidx.lifecycle.SavedStateHandle
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.IOException

/** beads_adagio-aeie: a drag is shown as it goes, stored once on drop, and undone on screen when that fails. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaylistDetailDragTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val e = (1..3).map { CustomPlaylistEntry(name = "E$it", streamURL = "https://a.example/$it") }
    private val group = CustomPlaylistGroup(name = "A", entries = e)
    private val playlist = CustomPlaylist(name = "P", groups = listOf(group))
    private var onDisk = listOf(playlist)
    private var full = false
    private var saves = 0

    private fun viewModel(): Pair<PlaylistDetailViewModel, CustomPlaylistManager> {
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
        val vm = PlaylistDetailViewModel(SavedStateHandle(mapOf("playlistId" to playlist.id)), manager, mockk(relaxed = true))
        return vm to manager
    }

    private fun shown(vm: PlaylistDetailViewModel) = vm.groups.value.single().entries.map { it.name }

    @Test
    fun `a drag is stored once, on drop, in the order shown`() = runTest {
        val (vm, _) = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.groups.collect {} }

        vm.startDrag()
        vm.dragEntry(e[0].id, e[1].id)
        vm.dragEntry(e[0].id, e[2].id)
        assertEquals(listOf("E2", "E3", "E1"), shown(vm))
        assertEquals(0, saves)

        vm.endDrag(group.id)
        assertEquals(1, saves)
        assertEquals(listOf("E2", "E3", "E1"), onDisk.single().groups.single().entries.map { it.name })
        assertEquals(listOf("E2", "E3", "E1"), shown(vm))
    }

    @Test
    fun `a drop that could not be stored shows the stored order again`() = runTest {
        val (vm, manager) = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.groups.collect {} }
        full = true

        vm.startDrag()
        vm.dragEntry(e[2].id, e[0].id)
        vm.endDrag(group.id)

        assertEquals(listOf("E1", "E2", "E3"), shown(vm))
        assertEquals(CustomPlaylistManager.SAVE_ERROR, manager.saveError.value)
    }

    @Test
    fun `a change stored during a drag does not reset it`() = runTest {
        val (vm, manager) = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.groups.collect {} }

        vm.startDrag()
        vm.dragEntry(e[0].id, e[1].id)
        manager.renameGroup(group.id, "Renamed", playlist.id).await()
        assertEquals(listOf("E2", "E1", "E3"), shown(vm))

        vm.endDrag(group.id)
        val stored = onDisk.single().groups.single()
        assertEquals("Renamed", stored.name)
        assertEquals(listOf("E2", "E1", "E3"), stored.entries.map { it.name })
    }

    @Test
    fun `a drop in a group deleted during the drag shows the stored groups`() = runTest {
        val (vm, manager) = viewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.groups.collect {} }

        vm.startDrag()
        vm.dragEntry(e[0].id, e[1].id)
        manager.deleteGroup(group.id, playlist.id)
        vm.endDrag(group.id)

        assertEquals(emptyList<CustomPlaylistGroup>(), vm.groups.value)
    }
}
