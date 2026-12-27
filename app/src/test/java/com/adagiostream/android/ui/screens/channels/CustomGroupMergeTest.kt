package com.adagiostream.android.ui.screens.channels

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import com.adagiostream.android.ui.screens.groups.GroupManagementViewModel
import com.adagiostream.android.ui.screens.guide.GuideViewModel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A custom playlist group named like a provider group is one group, as on iOS (a name is a list key). */
@RunWith(RobolectricTestRunner::class)
class CustomGroupMergeTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private val persistence = mockk<PersistenceService>(relaxed = true)
    /** Added to a.m3u on its next download. */
    @Volatile private var extraEntries = emptyList<Pair<String, String>>()
    private val playlists = MutableStateFlow(
        listOf(
            playlist("News" to "Beta", "Mine" to "Own 1"),
            playlist("Mine" to "Own 2"),
        ),
    )
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns this@CustomGroupMergeTest.playlists
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    private fun playlist(vararg groups: Pair<String, String>) = CustomPlaylist(
        name = "P",
        groups = groups.map { (group, channel) ->
            CustomPlaylistGroup(name = group, entries = listOf(CustomPlaylistEntry(name = channel, streamURL = "https://c.example/$channel")))
        },
    )

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val entries = when (request.url.encodedPath) {
                    "/a.m3u" -> listOf("News" to "Alpha", "News" to "Gamma", "Sport" to "Goal") + extraEntries
                    else -> listOf("Mine" to "Theirs", "Extra" to "More")
                }
                return MockResponse.Builder().body(
                    entries.joinToString("\n", "#EXTM3U\n") { (g, n) -> "#EXTINF:-1 group-title=\"$g\",$n\nhttps://s.example/$n" },
                ).build()
            }
        }
        server.start()
        // Saved by an older version, by `name|stream address` (beads_adagio-bxtw).
        coEvery { persistence.favoritesNeedConversion() } returns true
        coEvery { persistence.loadFavoriteIds() } returns listOf("Beta|https://c.example/Beta")
        coEvery { persistence.convertFavorites(any()) } answers { firstArg() }
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettings() } returns AppSettings()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
        coEvery { persistence.loadAccounts() } returns listOf(account("a"))
    }

    @After
    fun tearDown() = server.close()

    private fun account(id: String) =
        Account(id = id, name = id, type = AccountType.M3U(url = server.url("/$id.m3u").toString()))

    private suspend fun manager(): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        return AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
            .also { withTimeout(10_000) { it.awaitInitialLoad() } }
    }

    private suspend fun live(manager: AccountManager) = withTimeout(10_000) {
        mainDispatcherRule.track(ChannelsViewModel(manager, mockk(relaxed = true), custom, persistence))
            .filteredGroups.first { it.isNotEmpty() }
    }

    private suspend fun guide(manager: AccountManager) = withTimeout(10_000) {
        mainDispatcherRule.track(GuideViewModel(manager, mockk(relaxed = true))).groups.first { it.isNotEmpty() }
    }

    @Test
    fun `Live shows one group per name, sorted together, with favourites marked`() = runBlocking {
        val groups = live(manager())
        assertEquals(
            listOf("News" to listOf("Alpha", "Beta", "Gamma"), "Sport" to listOf("Goal"), "Mine" to listOf("Own 1", "Own 2")),
            groups.map { g -> g.name to g.channels.map { it.name } },
        )
        assertEquals(listOf("Beta"), groups.flatMap { it.channels }.filter { it.isFavorite }.map { it.name })
    }

    @Test
    fun `the Guide shows the same groups as Live`() = runBlocking {
        val manager = manager()
        assertEquals(
            live(manager).map { g -> g.name to g.channels.map { it.name } },
            guide(manager).map { g -> g.name to g.channels.map { it.channel.name } },
        )
    }

    @Test
    fun `Group Management counts and hides only the provider's channels`() = runBlocking {
        val manager = manager()
        val items = withTimeout(10_000) {
            mainDispatcherRule.track(GroupManagementViewModel(manager)).groupItems.first { it.isNotEmpty() }
        }
        assertEquals(listOf("Mine" to 2, "News" to 2, "Sport" to 1), items.map { it.name to it.channelCount })

        manager.toggleGroupEnabled("News")
        assertGroups(manager, "Sport" to listOf("Goal"), "News" to listOf("Beta"), "Mine" to listOf("Own 1", "Own 2"))
        manager.toggleGroupEnabled("News")
        assertEquals(listOf("News", "Sport", "Mine"), live(manager).map { it.name })
    }

    // beads_adagio-hma, PO decision parity-t68.49: hiding hides only the provider's channels, so a custom-only group has no Hide.
    @Test
    fun `custom-only groups are in Group Management with no Hide, and Live offers Hide only for provider channels`() = runBlocking {
        val manager = manager()
        val groups = mainDispatcherRule.track(GroupManagementViewModel(manager))
        val items = withTimeout(10_000) { groups.groupItems.first { it.isNotEmpty() } }
        assertEquals(
            listOf(Triple("Mine", 2, true), Triple("News", 2, false), Triple("Sport", 1, false)),
            items.map { Triple(it.name, it.channelCount, it.isCustomOnly) },
        )
        assertEquals(true, items.first { it.name == "Mine" }.isEnabled) // shown, and nothing can hide it
        groups.toggleEnabled("Mine")
        groups.setAllEnabled(false) // Disable All
        assertGroups(manager, "News" to listOf("Beta"), "Mine" to listOf("Own 1", "Own 2"))
        groups.setAllEnabled(true)

        val live = mainDispatcherRule.track(ChannelsViewModel(manager, mockk(relaxed = true), custom, persistence))
        withTimeout(10_000) { live.filteredGroups.first { it.isNotEmpty() } }
        assertEquals(listOf("News" to true, "Sport" to true, "Mine" to false), live.filteredGroups.value.map { it.name to live.canHideGroup(it.name) })
        live.hideGroup("Mine")
        manager.toggleGroupEnabled("News") // only its custom channel is left, which Hide can't hide
        assertEquals(false, live.canHideGroup("News"))
        assertGroups(manager, "Sport" to listOf("Goal"), "News" to listOf("Beta"), "Mine" to listOf("Own 1", "Own 2"))
    }

    /** Live and the Guide show exactly [expected], in this order, with each name once. */
    private suspend fun assertGroups(manager: AccountManager, vararg expected: Pair<String, List<String>>) {
        assertEquals(expected.toList(), live(manager).map { g -> g.name to g.channels.map { it.name } })
        assertEquals(expected.toList(), guide(manager).map { g -> g.name to g.channels.map { it.channel.name } })
    }

    private fun savedGroups(vararg enabled: String) {
        coEvery { persistence.loadSettingsResult() } returns
            SettingsLoadResult.MigrationUninitialized(AppSettings(enabledGroups = enabled.toSet()))
    }

    @Test
    fun `a custom group stays when the provider group was already hidden`() = runBlocking {
        savedGroups("Sport")
        val manager = manager()
        val expected = arrayOf("Sport" to listOf("Goal"), "News" to listOf("Beta"), "Mine" to listOf("Own 1", "Own 2"))
        assertGroups(manager, *expected)
        manager.loadAllChannels()
        assertGroups(manager, *expected)
    }

    @Test
    fun `a refresh that brings in a hidden provider group keeps the custom group`() = runBlocking {
        savedGroups("News", "Sport")
        val manager = manager()
        extraEntries = listOf("Mine" to "Theirs")
        manager.loadAllChannels()
        assertGroups(
            manager,
            "News" to listOf("Alpha", "Beta", "Gamma"), "Sport" to listOf("Goal"), "Mine" to listOf("Own 1", "Own 2"),
        )
    }

    @Test
    fun `a new custom group named like a hidden provider group shows`() = runBlocking {
        savedGroups("News")
        val manager = manager()
        playlists.value = listOf(playlist("Sport" to "My Match"))
        assertGroups(manager, "News" to listOf("Alpha", "Gamma"), "Sport" to listOf("My Match"))
    }

    @Test
    fun `an added account's group with a custom group's name is not new`() = runBlocking {
        val manager = manager()
        assertEquals(1, manager.addAccount(account("b")).newGroupCount) // Extra; Mine is not new
        assertEquals(listOf("Mine", "News", "Sport"), live(manager).map { it.name })
    }

    @Test
    fun `the same with groups already chosen`() = runBlocking {
        val manager = manager()
        manager.toggleGroupEnabled("Sport")
        manager.addAccount(account("b"))
        assertEquals(listOf("Mine", "News"), live(manager).map { it.name })
    }

    @Test
    fun `playlist changes reach Live`() = runBlocking {
        val manager = manager()
        playlists.value = emptyList()
        assertEquals(listOf("News", "Sport"), live(manager).map { it.name })
        playlists.value = listOf(playlist("News" to "Late"))
        assertEquals(listOf("Alpha", "Gamma", "Late"), live(manager).first().channels.map { it.name })
    }
}
