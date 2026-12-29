package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** parity-409 / parity-2mr: an account's load is retried once after a pause; what still fails is listed for the banner. */
@RunWith(RobolectricTestRunner::class)
class AccountLoadRetryTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var storedFavorites = listOf<String>()

    /** How many more requests of an account fail, and with which code; absent: it answers. */
    private val failures = ConcurrentHashMap<String, Pair<Int, Int>>()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.url.encodedPath.removePrefix("/").removeSuffix(".m3u")
                requests.add(id)
                failures[id]?.let { (left, code) ->
                    if (left > 0) {
                        failures[id] = left - 1 to code
                        return MockResponse.Builder().code(code).build()
                    }
                }
                return MockResponse.Builder()
                    .body("#EXTM3U\n#EXTINF:-1 group-title=\"G-$id\",$id\nhttps://stream.example/$id\n").build()
            }
        }
        server.start()
        coEvery { persistence.loadFavoriteIds() } answers { storedFavorites }
        coEvery { persistence.saveFavoriteIds(any()) } answers { storedFavorites = firstArg() }
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
        coEvery { persistence.loadAccounts() } returns
            listOf(account("a"), account("b"), account("c"), account("d", enabled = false))
    }

    @After
    fun tearDown() = server.close()

    private fun account(id: String, enabled: Boolean = true) =
        Account(id = id, name = "Name $id", type = AccountType.M3U(url = server.url("/$id.m3u").toString()), isEnabled = enabled)

    private suspend fun manager(retryDelayMs: Long = 200): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        val manager = AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
        withTimeout(10_000) { manager.awaitInitialLoad() }
        assertEquals(listOf("a", "b", "c"), manager.names())
        manager.channelRetryDelayMs = retryDelayMs
        requests.clear()
        return manager
    }

    private fun AccountManager.names() = channels.value.map { it.name }

    @Test
    fun `an account that fails once loads on the retry after the pause`() = runBlocking {
        val manager = manager()
        failures["b"] = 1 to 503
        val start = System.nanoTime()
        withTimeout(10_000) { manager.loadAllChannels() }
        assertTrue("waits the pause before the retry", (System.nanoTime() - start) / 1_000_000 >= 200)
        assertEquals(listOf("a", "b", "c"), manager.names())
        assertEquals(2, requests.count { it == "b" })
        assertEquals(emptyList<String>(), manager.failedAccountErrors.value)
    }

    @Test
    fun `an account that fails twice is in the banner and the others still load`() = runBlocking {
        val manager = manager()
        failures["c"] = 99 to 404
        failures["d"] = 99 to 500 // off: never fetched (parity-0l4), so never listed
        withTimeout(10_000) { manager.loadAllChannels() }
        assertEquals(listOf("a", "b"), manager.names())
        assertEquals(listOf("Name c: Server error (HTTP 404)"), manager.failedAccountErrors.value)
        assertNull("the red nothing-loaded error stays for when nothing loaded", manager.error.value)
        assertEquals(2, requests.count { it == "c" })
        assertEquals(0, requests.count { it == "d" })
    }

    @Test
    fun `Retry loads the failed account again without duplicating the others`() = runBlocking {
        val manager = manager()
        failures["c"] = 2 to 500
        withTimeout(10_000) { manager.loadAllChannels() }
        assertEquals(listOf("Name c: Server error (HTTP 500)"), manager.failedAccountErrors.value)

        withTimeout(10_000) { manager.loadAllChannels() } // the banner's Retry
        assertEquals(listOf("a", "b", "c"), manager.names())
        assertEquals(emptyList<String>(), manager.failedAccountErrors.value)
    }

    @Test
    fun `when nothing loads the banner list is set and the red error names the first`() = runBlocking {
        val manager = manager(retryDelayMs = 0)
        listOf("a", "b", "c").forEach { failures[it] = 99 to 500 }
        withTimeout(10_000) { manager.loadAllChannels() }
        assertEquals(3, manager.failedAccountErrors.value.size)
        assertEquals("Failed to load Name a: Server error (HTTP 500)", manager.error.value)
    }

    @Test
    fun `a load replaced during the pause does not retry`() = runBlocking {
        val manager = manager(retryDelayMs = 1_000)
        failures["b"] = 99 to 500
        val old = CoroutineScope(Dispatchers.Default + Job()).launch { manager.loadAllChannels() }
        withTimeout(10_000) { while (requests.none { it == "c" }) delay(10) } // the first pass is done
        withTimeout(10_000) { manager.deleteAccount("b") }
        withTimeout(10_000) { old.join() }
        delay(1_200)
        assertEquals(1, requests.count { it == "b" })
        assertEquals(listOf("a", "c"), manager.names())
    }

    // beads_adagio-6xcy: a down account never holds up the others' channels.
    @Test
    fun `the healthy accounts' channels are shown during the pause, the retried one joins in its place`() = runBlocking {
        val manager = manager(retryDelayMs = 2_000)
        failures["b"] = 1 to 503
        val load = CoroutineScope(Dispatchers.Default + Job()).launch { manager.loadAllChannels() }
        withTimeout(1_500) { while (manager.names() != listOf("a", "c")) delay(10) }
        assertTrue("still loading the retried account", manager.isLoading.value)
        assertTrue(manager.accountsRetrying.value)
        assertEquals("no banner before the retry", emptyList<String>(), manager.failedAccountErrors.value)
        withTimeout(10_000) { load.join() }
        assertEquals(listOf("a", "b", "c"), manager.names())
        assertEquals(false, manager.accountsRetrying.value)
        assertEquals(emptyList<String>(), manager.failedAccountErrors.value)
    }

    @Test
    fun `an account that fails its retry too is in the banner only after it`() = runBlocking {
        val manager = manager(retryDelayMs = 2_000)
        failures["a"] = 99 to 500
        val load = CoroutineScope(Dispatchers.Default + Job()).launch { manager.loadAllChannels() }
        withTimeout(1_500) { while (manager.names() != listOf("b", "c")) delay(10) }
        assertEquals(emptyList<String>(), manager.failedAccountErrors.value)
        withTimeout(10_000) { load.join() }
        assertEquals(listOf("b", "c"), manager.names())
        assertEquals(listOf("Name a: Server error (HTTP 500)"), manager.failedAccountErrors.value)
        assertNull(manager.error.value)
        assertEquals(false, manager.accountsRetrying.value)
    }

    @Test
    fun `a favourite of the retried account stays saved and comes back in its place`() = runBlocking {
        val manager = manager(retryDelayMs = 2_000)
        listOf("c", "b").forEach { name -> manager.toggleFavorite(manager.channels.value.single { it.name == name }) }
        val saved = storedFavorites
        assertEquals(listOf("c", "b"), manager.favoriteChannels().map { it.name })
        failures["b"] = 1 to 503
        val load = CoroutineScope(Dispatchers.Default + Job()).launch { manager.loadAllChannels() }
        withTimeout(1_500) { while (manager.names() != listOf("a", "c")) delay(10) }
        assertEquals("the early publish saves no favourite change", saved, storedFavorites)
        withTimeout(10_000) { load.join() }
        assertEquals(saved, storedFavorites)
        assertEquals(listOf("c", "b"), manager.favoriteChannels().map { it.name })
        assertTrue(manager.channels.value.single { it.name == "b" }.isFavorite)
    }
}
