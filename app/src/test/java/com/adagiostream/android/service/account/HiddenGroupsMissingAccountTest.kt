package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.AccountsUnreadableException
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap

/** parity-t68.44: hiding one group must not hide the groups of an account that is off or failing. */
@RunWith(RobolectricTestRunner::class)
class HiddenGroupsMissingAccountTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    /** Account id to its groups; null fails. */
    private val groupsOf = ConcurrentHashMap<String, List<String>>()
    private var accounts = emptyList<Account>()
    private var storedSettings = AppSettings()

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } answers { SettingsLoadResult.Loaded(storedSettings) }
        coEvery { updateSettings(any()) } answers {
            firstArg<(AppSettings) -> AppSettings>()(storedSettings).also { storedSettings = it }
        }
        coEvery { loadAccounts() } answers { accounts }
        coEvery { saveAccounts(any()) } answers { accounts = firstArg() }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.url.encodedPath.removePrefix("/").removeSuffix(".m3u")
                val groups = groupsOf[id] ?: return MockResponse.Builder().code(404).build()
                return MockResponse.Builder().body(
                    groups.joinToString("\n", "#EXTM3U\n") { "#EXTINF:-1 group-title=\"$it\",$id $it\nhttps://s.example/$id/$it" },
                ).build()
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private fun account(id: String, enabled: Boolean = true) =
        Account(id, id, AccountType.M3U(url = server.url("/$id.m3u").toString()), enabled)

    /** A new one is an app launch: it starts from what the last one stored. */
    private suspend fun launchApp() = newManager().also { withTimeout(10_000) { it.awaitInitialLoad() } }

    private fun newManager(): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        return AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
            // The launch load runs on the test Main dispatcher, whose clock runBlocking never moves (parity-409 retry).
            .also { it.channelRetryDelayMs = 0 }
    }

    private fun AccountManager.shown() = groups.value.map { it.name }.sorted()

    @Test
    fun `hiding a group keeps the groups of an account that is off`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"), "b" to listOf("B1"))
        accounts = listOf(account("a"), account("b", enabled = false))
        launchApp().toggleGroupEnabled("A1")

        val manager = launchApp()
        assertEquals(listOf("A2"), manager.shown())
        manager.toggleAccountEnabled("b")
        assertEquals(listOf("A2", "B1"), manager.shown())
        // b is back, so from here on its groups are part of the choice like all others.
        manager.toggleGroupEnabled("B1")
        manager.loadAllChannels()
        assertEquals(listOf("A2"), manager.shown())
        assertEquals(listOf("A2"), launchApp().shown())
        assertEquals(setOf("A2"), storedSettings.enabledGroups)
    }

    @Test
    fun `hiding a group keeps the groups of an account that fails`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"))
        accounts = listOf(account("a"), account("b"))
        val manager = launchApp()
        manager.toggleGroupEnabled("A1")
        manager.loadAllChannels() // still failing
        groupsOf["b"] = listOf("B1", "B2")
        manager.loadAllChannels()
        assertEquals(listOf("A2", "B1", "B2"), manager.shown())
    }

    @Test
    fun `a hidden name stays hidden in an account that was off`() = runBlocking {
        groupsOf += mapOf("a" to listOf("Sports", "Kids"), "b" to listOf("Sports", "Kids", "News"))
        accounts = listOf(account("a"), account("b", enabled = false))
        val manager = launchApp()
        manager.toggleGroupEnabled("Sports")
        manager.toggleGroupEnabled("Kids")
        manager.toggleGroupEnabled("Kids") // and back
        manager.toggleAccountEnabled("a")
        manager.toggleAccountEnabled("b")
        assertEquals(listOf("Kids", "News"), manager.shown())
    }

    @Test
    fun `hiding every group also covers an account that is off`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"), "b" to listOf("B1"))
        accounts = listOf(account("a"), account("b", enabled = false))
        val manager = launchApp()
        manager.toggleGroupEnabled("A1")
        manager.setAllGroupsEnabled(false)
        manager.toggleAccountEnabled("b")
        assertEquals(emptyList<String>(), manager.shown())
    }

    @Test
    fun `adding an account hides only its own groups`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1"), "b" to listOf("B1"), "c" to listOf("C1"), "d" to listOf("D1"))
        accounts = listOf(account("a"), account("b", enabled = false), account("d"))
        val downD = groupsOf.remove("d")!!
        val manager = launchApp()
        groupsOf["d"] = downD // back during the reload that adding c starts
        assertEquals(1, manager.addAccount(account("c")).newGroupCount)
        assertEquals(listOf("A1", "D1"), manager.shown())
        manager.toggleAccountEnabled("b")
        assertEquals(listOf("A1", "B1", "D1"), manager.shown())
    }

    @Test
    fun `adding an account while another fails keeps that one's groups`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1"), "c" to listOf("C1"))
        accounts = listOf(account("a"))
        val manager = launchApp()
        val groupsOfA = groupsOf.remove("a")!!
        manager.addAccount(account("c"))
        groupsOf["a"] = groupsOfA + "A2"
        manager.loadAllChannels()
        assertEquals(listOf("A1", "A2"), manager.shown())
    }

    /** beads_adagio-8c9: the defaults that stood in for unreadable settings must not be saved over them. */
    @Test
    fun `a group change on top of settings that could not be read shows the stored choice instead`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2", "A3"))
        accounts = listOf(account("a"))
        storedSettings = AppSettings(enabledGroups = setOf("A1", "A2"), favoriteGroupOrder = listOf("A2"))
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.Failure(java.io.IOException())
        val manager = launchApp()
        coEvery { persistence.loadSettingsResult() } answers { SettingsLoadResult.Loaded(storedSettings) }

        manager.toggleGroupFavorite("A3")
        assertEquals(setOf("A1", "A2"), storedSettings.enabledGroups)
        assertEquals(listOf("A2"), storedSettings.favoriteGroupOrder)
        assertEquals(listOf("A1", "A2"), manager.shown())
        assertEquals("Could not save channel group settings.", manager.error.value)

        manager.toggleGroupFavorite("A1")
        assertEquals(listOf("A2", "A1"), storedSettings.favoriteGroupOrder)
        assertEquals(setOf("A1", "A2"), storedSettings.enabledGroups)
    }

    @Test
    fun `deleting the account that was off leaves no entries for it`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"), "b" to listOf("B1"))
        accounts = listOf(account("a"), account("b", enabled = false))
        val manager = launchApp()
        manager.toggleGroupEnabled("A1")
        manager.deleteAccount("b")
        assertEquals(setOf("A2"), storedSettings.enabledGroups)
        assertEquals(listOf("A2"), manager.shown())
    }

    /** beads_adagio-c0g: which groups the unreadable accounts have is not known, so "all but this one" can't be stored. */
    @Test
    fun `while accounts can't be read no group can be hidden, and all show once they can`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"))
        val unreadable = AccountsUnreadableException()
        coEvery { persistence.loadAccounts() } throws unreadable
        coEvery { persistence.saveFavoriteIds(any()) } throws java.io.IOException()
        val x = Channel(id = "x", name = "X", streamURL = "https://s.example/x", group = "Mine")
        val manager = launchApp()

        val hiding = listOf<suspend () -> Unit>({ manager.toggleGroupEnabled("Mine") }, { manager.setAllGroupsEnabled(false) })
        for (hide in hiding) {
            manager.toggleFavorite(x) // fails, so another message shows
            hide()
            assertEquals(unreadable.message, manager.error.value)
            assertNull(manager.enabledGroupNames.value)
            assertNull(storedSettings.enabledGroups)
        }
        // These lose nothing.
        manager.toggleGroupFavorite("Mine")
        assertEquals(listOf("Mine"), storedSettings.favoriteGroupOrder)

        accounts = listOf(account("a"))
        coEvery { persistence.loadAccounts() } answers { accounts }
        manager.loadAllChannels()
        assertEquals(listOf("A1", "A2"), manager.shown())
    }

    @Test
    fun `with a stored choice groups can be hidden and shown while accounts can't be read`() = runBlocking {
        storedSettings = AppSettings(enabledGroups = setOf("A1", "A2"))
        coEvery { persistence.loadAccounts() } throws AccountsUnreadableException()
        val manager = launchApp()
        manager.toggleGroupEnabled("A1")
        assertEquals(setOf("A2"), storedSettings.enabledGroups)
        manager.toggleGroupEnabled("A1")
        assertEquals(setOf("A1", "A2"), storedSettings.enabledGroups)
        manager.setAllGroupsEnabled(true)
        assertNull(storedSettings.enabledGroups)
    }

    /** parity-t68.69: custom groups are listed before the read at launch is over. */
    @Test
    fun `group changes made while the settings are being read are made on the stored ones`() = runBlocking {
        val stored = AppSettings(enabledGroups = setOf("A1", "A2"), favoriteGroupOrder = listOf("A1", "A2"))
        val changes = mapOf<String, Pair<suspend (AccountManager) -> Unit, AppSettings>>(
            "hide" to Pair({ it.toggleGroupEnabled("A1") }, stored.copy(enabledGroups = setOf("A2"))),
            "hide one that is hidden" to Pair({ it.toggleGroupEnabled("B1") }, stored),
            "favorite" to Pair({ it.toggleGroupFavorite("B1") }, stored.copy(favoriteGroupOrder = listOf("A1", "A2", "B1"))),
            "favorite one that is" to Pair({ it.toggleGroupFavorite("A1") }, stored),
            "order" to Pair({ it.updateFavoriteGroupOrder(listOf("A2", "A1")) }, stored.copy(favoriteGroupOrder = listOf("A2", "A1"))),
            "hide all" to Pair({ it.setAllGroupsEnabled(false) }, stored.copy(enabledGroups = emptySet())),
            "show all" to Pair({ it.setAllGroupsEnabled(true) }, stored.copy(enabledGroups = null)),
        )
        for ((name, case) in changes) {
            storedSettings = stored
            val read = CompletableDeferred<Unit>()
            coEvery { persistence.loadSettingsResult() } coAnswers {
                val found = storedSettings
                read.await()
                SettingsLoadResult.Loaded(found)
            }
            val manager = newManager()
            // Main is unconfined: the change has gone as far as it can when launch returns.
            val change = launch(mainDispatcherRule.dispatcher) { case.first(manager) }
            read.complete(Unit)
            change.join()
            withTimeout(10_000) { manager.awaitInitialLoad() }
            assertEquals(name, case.second, storedSettings)
            assertEquals(name, case.second.enabledGroups, manager.enabledGroupNames.value)
            assertEquals(name, case.second.favoriteGroupOrder, manager.favoriteGroupNames.value)
        }
    }

    @Test
    fun `hiding a group while the accounts are being read keeps their other groups`() = runBlocking {
        groupsOf += mapOf("a" to listOf("A1", "A2"))
        accounts = listOf(account("a"))
        val read = CompletableDeferred<Unit>()
        coEvery { persistence.loadAccounts() } coAnswers { read.await(); accounts }
        val manager = newManager()
        val change = launch(mainDispatcherRule.dispatcher) { manager.toggleGroupEnabled("A1") }
        read.complete(Unit)
        change.join()
        withTimeout(10_000) { manager.awaitInitialLoad() }
        assertEquals(listOf("A2"), manager.shown())
        assertEquals(setOf("A2"), storedSettings.enabledGroups)
    }
}
