package com.adagiostream.android.ui.screens.channels

import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.VLCPlayerWrapper
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Expand-state mutation guard (beads_adagio-59p.4.1): while a search is
 * active every section renders expanded regardless of stored state, so
 * toggle / Expand All / Collapse All must all be no-ops — otherwise
 * Collapse All would invisibly wipe the persisted set and Expand All would
 * persist only the search-filtered subset of groups.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val savedSettings = mutableListOf<AppSettings>()
    private var stored = AppSettings()
    private var readable = true

    private fun buildViewModel(
        player: VLCPlayerWrapper = mockk(relaxed = true),
        mode: com.adagiostream.android.model.ChannelGroupingMode = com.adagiostream.android.model.ChannelGroupingMode.ALL_GROUPS,
    ): ChannelsViewModel {
        val accountManager = mockk<AccountManager> {
            every { groupsWithCustom } returns MutableStateFlow(
                listOf(
                    ChannelGroup(name = "Rock", channels = listOf(Channel(id = "1", name = "Rock One", streamURL = "http://r", group = "Rock"))),
                    ChannelGroup(name = "Jazz", channels = listOf(Channel(id = "2", name = "Jazz One", streamURL = "http://j", group = "Jazz"))),
                )
            )
            every { isLoading } returns MutableStateFlow(false)
            every { error } returns MutableStateFlow(null)
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { espnGames } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns MutableStateFlow(emptyMap())
            every { groupChannelCounts } returns MutableStateFlow(emptyMap())
            every { loadError } returns MutableStateFlow(null)
            every { failedAccountErrors } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(emptyList())
            every { groupingMode } returns mode
        }
        val playlistManager = mockk<CustomPlaylistManager> {
            every { playlists } returns MutableStateFlow(emptyList())
        }
        val persistenceService = mockk<PersistenceService> {
            // As the real one: defaults when the stored settings can't be read.
            coEvery { loadSettings() } answers { if (readable) stored else AppSettings() }
            coEvery { updateSettings(any()) } coAnswers {
                if (!readable) throw java.io.IOException("busy")
                firstArg<(AppSettings) -> AppSettings>().invoke(stored).also { stored = it; savedSettings += it }
            }
        }
        return ChannelsViewModel(
            accountManager = accountManager,
            vlcPlayer = player,
            playlistManager = playlistManager,
            persistenceService = persistenceService,
        )
    }

    @Test
    fun `toggle expands, persists, and round-trips back`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()

        viewModel.toggleGroupExpanded("Rock")
        advanceUntilIdle()
        assertEquals(setOf("Rock"), viewModel.expandedGroups.value)
        assertEquals(setOf("Rock"), savedSettings.last().expandedGroups)

        viewModel.toggleGroupExpanded("Rock")
        advanceUntilIdle()
        assertTrue(viewModel.expandedGroups.value.isEmpty())
        assertTrue(savedSettings.last().expandedGroups.isEmpty())
    }

    @Test
    fun `toggle, expandAll, and collapseAll are no-ops during an active search`() = runTest {
        val viewModel = buildViewModel()
        advanceUntilIdle()
        viewModel.toggleGroupExpanded("Rock")
        advanceUntilIdle()
        val before = viewModel.expandedGroups.value
        val savedCount = savedSettings.size

        viewModel.updateSearch("jazz")
        viewModel.toggleGroupExpanded("Jazz")
        viewModel.expandAllGroups()
        viewModel.collapseAllGroups()
        advanceUntilIdle()

        assertEquals(before, viewModel.expandedGroups.value)
        assertEquals(savedCount, savedSettings.size)
    }

    @Test
    fun `expandAll after clearing search covers every group plus the favorites sentinel`() = runTest {
        val viewModel = buildViewModel()
        // filteredGroups is stateIn(WhileSubscribed) — needs a live collector
        // before .value reflects the combine.
        backgroundScope.launch { viewModel.filteredGroups.collect {} }
        advanceUntilIdle()

        viewModel.expandAllGroups()
        advanceUntilIdle()

        assertEquals(setOf(FAVORITES_EXPAND_KEY, "Rock", "Jazz"), viewModel.expandedGroups.value)
        assertEquals(setOf(FAVORITES_EXPAND_KEY, "Rock", "Jazz"), savedSettings.last().expandedGroups)
    }

    // parity-t68.38: next/previous must use the tapped group (By Provider / By Source / custom
    // groups sharing a provider group's name), not a lookup by channel.group.
    @Test
    fun `Hide group is offered only in All Groups mode`() {
        val modes = com.adagiostream.android.model.ChannelGroupingMode.entries.associateBy { it.name }
        assertTrue(buildViewModel(mode = modes.getValue("ALL_GROUPS")).canHideGroups)
        assertFalse(buildViewModel(mode = modes.getValue("BY_PROVIDER")).canHideGroups)
        assertFalse(buildViewModel(mode = modes.getValue("BY_SOURCE")).canHideGroups)
    }

    @Test
    fun `playChannel hands the player the tapped group's channels`() {
        val player = mockk<VLCPlayerWrapper>(relaxed = true)
        val viewModel = buildViewModel(player)
        val a = Channel(id = "a", name = "A", streamURL = "http://a", group = "Rock")
        val b = Channel(id = "b", name = "B", streamURL = "http://b", group = "Jazz")
        val tapped = listOf(a, b) // e.g. a provider group whose name matches no channel.group

        viewModel.playChannel(b, tapped)

        verify { player.setChannelList(tapped) }
        verify { player.play(b) }
    }

    /** beads_adagio-8c9 */
    @Test
    fun `expanding a group after a failed settings read keeps the stored ones`() = runTest {
        stored = AppSettings(expandedGroups = setOf("Rock", "Blues"))
        readable = false
        val viewModel = buildViewModel()
        advanceUntilIdle()
        viewModel.toggleGroupExpanded("Jazz") // can't be stored, but opens
        advanceUntilIdle()
        assertEquals(setOf("Jazz"), viewModel.expandedGroups.value)

        readable = true
        viewModel.toggleGroupExpanded("Rock") // shown closed, so this opens it
        advanceUntilIdle()
        assertEquals(setOf("Rock", "Blues"), stored.expandedGroups)
        assertEquals(stored.expandedGroups, viewModel.expandedGroups.value)
    }
}
