package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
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
 * beads_adagio-adng (parity-w9j): a group only in the user's custom playlists is ordered like any
 * other group, as on iOS: favourites first, then the group sort (playlist order after the
 * provider's groups in account order); the channel sort applies inside it. A hidden group's custom
 * part still goes last.
 */
@RunWith(RobolectricTestRunner::class)
class CustomOnlyGroupOrderTest {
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
        every { playlists } returns this@CustomOnlyGroupOrderTest.playlists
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

    @Test
    fun `in account order an unstarred custom-only group follows the provider groups in playlist order`() = runBlocking {
        storedSettings = AppSettings(groupSortMode = SortMode.ACCOUNT_ORDER)
        assertEquals(listOf("B", "D", "Z Mine", "C Mine"), launchApp().order())
    }

    @Test
    fun `a starred custom-only group moves up with the favourites`() = runBlocking {
        storedSettings = AppSettings(groupSortMode = SortMode.ACCOUNT_ORDER, favoriteGroupOrder = listOf("C Mine", "D"))
        val manager = launchApp()
        assertEquals(listOf("C Mine", "D", "B", "Z Mine"), manager.order())
        // Provider groups alone keep their order.
        assertEquals(listOf("D", "B"), manager.groups.value.map { it.name })
    }

    @Test
    fun `starring a custom-only group moves it up at once`() = runBlocking {
        storedSettings = AppSettings(groupSortMode = SortMode.ACCOUNT_ORDER)
        val manager = launchApp()
        manager.toggleGroupFavorite("Z Mine")
        assertEquals(listOf("Z Mine", "B", "D", "C Mine"), manager.order())
    }

    @Test
    fun `a sorted group list places custom-only groups by name`() = runBlocking {
        storedSettings = AppSettings(groupSortMode = SortMode.ALPHABETICAL)
        assertEquals(listOf("B", "C Mine", "D", "Z Mine"), launchApp().order())
    }

    /** parity-k7r: as iOS (localizedCaseInsensitiveCompare / localizedStandardCompare), case never decides. */
    @Test
    fun `group sorts ignore case`() = runBlocking {
        playlists.value = listOf(
            CustomPlaylist(
                name = "Case",
                groups = listOf(
                    CustomPlaylistGroup(name = "Zee TV", entries = listOf(entry("Z1"))),
                    CustomPlaylistGroup(name = "movies", entries = listOf(entry("M1"))),
                ),
            ),
        )
        for (mode in listOf(SortMode.ALPHABETICAL, SortMode.NATURAL)) {
            storedSettings = AppSettings(groupSortMode = mode)
            assertEquals("$mode", listOf("B", "D", "movies", "Zee TV"), launchApp().order())
        }
    }

    @Test
    fun `the channel sort applies inside a custom-only group`() = runBlocking {
        storedSettings = AppSettings(sortMode = SortMode.ALPHABETICAL)
        val group = launchApp().groupsWithCustom.value.single { it.name == "Z Mine" }
        assertEquals(listOf("Alpha", "Zed"), group.channels.map { it.name })
    }

    /** As iOS (localizedCaseInsensitiveCompare): the alphabetical channel sort ignores case. */
    @Test
    fun `the alphabetical channel sort ignores case`() = runBlocking {
        playlists.value = listOf(
            CustomPlaylist(name = "Case", groups = listOf(CustomPlaylistGroup(name = "Mine", entries = listOf(entry("Zee TV"), entry("movies"))))),
        )
        storedSettings = AppSettings(sortMode = SortMode.ALPHABETICAL)
        val group = launchApp().groupsWithCustom.value.single { it.name == "Mine" }
        assertEquals(listOf("movies", "Zee TV"), group.channels.map { it.name })
    }

    @Test
    fun `a hidden group's custom part stays last even when starred`() = runBlocking {
        storedSettings = AppSettings(
            groupSortMode = SortMode.ACCOUNT_ORDER,
            enabledGroups = setOf("D"),
            favoriteGroupOrder = listOf("B"),
        )
        assertEquals(listOf("D", "Z Mine", "C Mine", "B"), launchApp().order())
    }

    /**
     * parity-efn: names compare in the device language's order, as iOS. A-Z is localizedCaseInsensitiveCompare
     * ("Télé" between "Tango" and "Zulu", "Channel 10" before "Channel 2"); Natural is localizedStandardCompare
     * ("Channel 2" before "Channel 10"). The sort prefix is still skipped.
     */
    @Test
    fun `channel sorts follow the device language`() = runBlocking {
        val names = listOf("Zulu", "Télé", "Radio: Channel 2", "Tango", "Channel 10", "éclair", "Echo")
        playlists.value = listOf(
            CustomPlaylist(name = "L", groups = listOf(CustomPlaylistGroup(name = "Mine", entries = names.map(::entry)))),
        )
        val expected = mapOf(
            SortMode.ALPHABETICAL to listOf("Channel 10", "Radio: Channel 2", "Echo", "éclair", "Tango", "Télé", "Zulu"),
            SortMode.NATURAL to listOf("Radio: Channel 2", "Channel 10", "Echo", "éclair", "Tango", "Télé", "Zulu"),
        )
        for ((mode, order) in expected) {
            storedSettings = AppSettings(sortMode = mode)
            assertEquals("$mode", order, launchApp().groupsWithCustom.value.single { it.name == "Mine" }.channels.map { it.name })
        }
    }

    @Test
    fun `group sorts follow the device language`() = runBlocking {
        val names = listOf("Zulu", "Télé", "Group 2", "Tango", "Group 10")
        playlists.value = listOf(
            CustomPlaylist(name = "L", groups = names.map { CustomPlaylistGroup(name = it, entries = listOf(entry(it))) }),
        )
        val expected = mapOf(
            SortMode.ALPHABETICAL to listOf("B", "D", "Group 10", "Group 2", "Tango", "Télé", "Zulu"),
            SortMode.NATURAL to listOf("B", "D", "Group 2", "Group 10", "Tango", "Télé", "Zulu"),
        )
        for ((mode, order) in expected) {
            storedSettings = AppSettings(groupSortMode = mode)
            assertEquals("$mode", order, launchApp().order())
        }
    }

    /** The sort prefix is skipped whatever its case. */
    @Test
    fun `a sort prefix in another case is skipped`() = runBlocking {
        playlists.value = listOf(
            CustomPlaylist(name = "P", groups = listOf(CustomPlaylistGroup(name = "Mine", entries = listOf(entry("Bravo"), entry("radio: Alpha"))))),
        )
        storedSettings = AppSettings(sortMode = SortMode.ALPHABETICAL)
        assertEquals(listOf("radio: Alpha", "Bravo"), launchApp().groupsWithCustom.value.single { it.name == "Mine" }.channels.map { it.name })
    }

    /** parity-74c: settings that could not be read are an existing install's, so A-Z as before. */
    @Test
    fun `settings that can't be read sort A-Z`() = runBlocking {
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.Failure(java.io.IOException("busy"))
        val manager = launchApp()
        assertEquals(SortMode.ALPHABETICAL, manager.sortMode)
        assertEquals(SortMode.ALPHABETICAL, manager.groupSortMode)
    }

    /** parity-74c: as iOS Delete All, a new install's sort. */
    @Test
    fun `Delete All resets both sorts to provider order`() = runBlocking {
        storedSettings = AppSettings(sortMode = SortMode.ALPHABETICAL, groupSortMode = SortMode.NATURAL)
        val manager = launchApp()
        manager.deleteAllData()
        assertEquals(SortMode.ACCOUNT_ORDER, manager.sortMode)
        assertEquals(SortMode.ACCOUNT_ORDER, manager.groupSortMode)
    }
}
