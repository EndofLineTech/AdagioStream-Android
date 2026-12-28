package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.ChannelGroupingMode
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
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

/**
 * beads_adagio-vlmp (parity-2vo): By Provider and By Source group as on iOS (Channel.providerGroupKey /
 * sourceGroupKey): a custom channel's provider is its playlist; By Source is "Provider \u2014 Group".
 */
@RunWith(RobolectricTestRunner::class)
class GroupingModeTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private var storedSettings = AppSettings()
    private val providerGroups = listOf("B", "D")

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } answers { SettingsLoadResult.Loaded(storedSettings) }
        coEvery { updateSettings(any()) } answers {
            firstArg<(AppSettings) -> AppSettings>()(storedSettings).also { storedSettings = it }
        }
        coEvery { loadAccounts() } answers { listOf(Account("a", "a", AccountType.M3U(url = server.url("/a.m3u").toString()))) }
    }
    private val playlists = MutableStateFlow(
        listOf(
            CustomPlaylist(
                name = "Mine",
                groups = listOf(
                    CustomPlaylistGroup(name = "Z Mine", entries = listOf(entry("Zed"), entry("Alpha"))),
                    CustomPlaylistGroup(name = "C Mine", entries = listOf(entry("Solo"))),
                    CustomPlaylistGroup(name = "B", entries = listOf(entry("Extra"))),
                ),
            ),
        ),
    )
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns this@GroupingModeTest.playlists
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    private fun entry(name: String) = CustomPlaylistEntry(name = name, streamURL = "https://c.example/$name")

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body(
                providerGroups.joinToString("\n", "#EXTM3U\n") { "#EXTINF:-1 group-title=\"$it\",a $it\nhttps://s.example/$it" },
            ).build()
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private suspend fun launchApp(): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        return AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
            .also { withTimeout(10_000) { it.awaitInitialLoad() } }
    }

    private fun AccountManager.order() = groupsWithCustom.value.map { it.name }

    private fun settings(mode: ChannelGroupingMode, vararg favorites: String, enabled: Set<String>? = null) =
        AppSettings(channelGroupingMode = mode, sortMode = SortMode.ACCOUNT_ORDER, groupSortMode = SortMode.ACCOUNT_ORDER, favoriteGroupOrder = favorites.toList(), enabledGroups = enabled)

    @Test
    fun `by provider puts custom channels under their playlist name`() = runBlocking {
        storedSettings = settings(ChannelGroupingMode.BY_PROVIDER)
        val groups = launchApp().groupsWithCustom.value
        assertEquals(listOf("a", "Mine"), groups.map { it.name })
        assertEquals(listOf("Zed", "Alpha", "Solo", "Extra"), groups.single { it.name == "Mine" }.channels.map { it.name })
    }

    @Test
    fun `by source groups by provider and group`() = runBlocking {
        storedSettings = settings(ChannelGroupingMode.BY_SOURCE)
        assertEquals(listOf("a \u2014 B", "a \u2014 D", "Mine \u2014 Z Mine", "Mine \u2014 C Mine", "Mine \u2014 B"), launchApp().order())
    }

    @Test
    fun `a starred playlist or source moves up with the favourites`() = runBlocking {
        storedSettings = settings(ChannelGroupingMode.BY_PROVIDER, "Mine")
        assertEquals(listOf("Mine", "a"), launchApp().order())
        storedSettings = settings(ChannelGroupingMode.BY_SOURCE, "Mine \u2014 C Mine")
        assertEquals(listOf("Mine \u2014 C Mine", "a \u2014 B", "a \u2014 D", "Mine \u2014 Z Mine", "Mine \u2014 B"), launchApp().order())
    }

    @Test
    fun `hiding a group hides only its provider channels and adds no trailing part`() = runBlocking {
        storedSettings = settings(ChannelGroupingMode.BY_SOURCE, enabled = setOf("D"))
        assertEquals(listOf("a \u2014 D", "Mine \u2014 Z Mine", "Mine \u2014 C Mine", "Mine \u2014 B"), launchApp().order())
        storedSettings = settings(ChannelGroupingMode.BY_PROVIDER, enabled = setOf("D"))
        assertEquals(listOf("a" to 1, "Mine" to 4), launchApp().groupsWithCustom.value.map { it.name to it.channels.size })
    }

    @Test
    fun `a playlist named like an account shares its group`() = runBlocking {
        playlists.value = listOf(CustomPlaylist(name = "a", groups = listOf(CustomPlaylistGroup(name = "B", entries = listOf(entry("Extra"))))))
        storedSettings = settings(ChannelGroupingMode.BY_PROVIDER)
        assertEquals(listOf("a" to 3), launchApp().groupsWithCustom.value.map { it.name to it.channels.size })
        storedSettings = settings(ChannelGroupingMode.BY_SOURCE)
        assertEquals(listOf("a \u2014 B" to 2, "a \u2014 D" to 1), launchApp().groupsWithCustom.value.map { it.name to it.channels.size })
    }

    /** parity-c9i: as CarPlay, the car lists real groups with same-name playlist channels in, whatever Live's grouping. */
    @Test
    fun `car groups are real groups with playlist channels merged in, in every grouping mode`() = runBlocking {
        for (mode in ChannelGroupingMode.values()) {
            storedSettings = settings(mode, enabled = setOf("B", "Z Mine", "C Mine"))
            assertEquals(
                "$mode",
                listOf("B" to listOf("a B", "Extra"), "Z Mine" to listOf("Zed", "Alpha"), "C Mine" to listOf("Solo")),
                launchApp().carGroups.value.map { g -> g.name to g.channels.map { it.name } },
            )
        }
    }
}
