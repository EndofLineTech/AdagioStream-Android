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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** beads_adagio-cyh: leaving the screen during a channel load must not leave Live empty or half updated. */
@RunWith(RobolectricTestRunner::class)
class AccountManagerCancelledLoadTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    /** Set to make the next a.m3u download wait for [release]. */
    @Volatile private var hold = false
    private val requests = CopyOnWriteArrayList<String>()
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.url.encodedPath.removePrefix("/").removeSuffix(".m3u")
                requests.add(id)
                if (hold && id == "a") {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                return MockResponse.Builder()
                    .body("#EXTM3U\n#EXTINF:-1 group-title=\"G-$id\",$id\nhttps://stream.example/$id\n").build()
            }
        }
        server.start()
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
        coEvery { persistence.loadAccounts() } returns listOf(account("a"), account("b"))
    }

    @After
    fun tearDown() {
        release.countDown()
        server.close()
    }

    private fun account(id: String) =
        Account(id = id, name = id, type = AccountType.M3U(url = server.url("/$id.m3u").toString()))

    private suspend fun manager(): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        val manager = AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
        withTimeout(10_000) { manager.awaitInitialLoad() }
        assertEquals(listOf("a", "b"), manager.names())
        return manager
    }

    private fun AccountManager.names() = channels.value.map { it.name }

    /** Runs [block] in a screen's scope, cancels it while a.m3u is downloading, then lets the server answer. */
    private suspend fun cancelHalfway(manager: AccountManager, block: suspend () -> Unit) {
        hold = true
        val screen = CoroutineScope(Dispatchers.Main + Job())
        val job = screen.launch { block() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        job.cancel()
        delay(100)
        assertEquals("Live must keep its channels while the load is cancelled", listOf("a", "b"), manager.names())
        release.countDown()
        withTimeout(10_000) {
            job.join()
            manager.isLoading.first { !it }
        }
    }

    @Test
    fun `a refresh cancelled halfway does not empty Live`() = runBlocking {
        val manager = manager()
        cancelHalfway(manager) { manager.loadAllChannels() }
        assertEquals(listOf("a", "b"), manager.names())
        assertTrue(manager.rawChannelGroupInventory.value is RawChannelGroupInventory.Complete)
    }

    @Test
    fun `an account deleted as the screen closes leaves Live with the others`() = runBlocking {
        val manager = manager()
        cancelHalfway(manager) { manager.deleteAccount("b") }
        assertEquals(listOf("a"), manager.names())
    }

    @Test
    fun `a replaced load stops fetching the remaining accounts`() = runBlocking {
        val manager = manager()
        hold = true
        val replaced = CoroutineScope(Dispatchers.Main + Job()).launch { manager.loadAllChannels() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        hold = false
        withTimeout(10_000) { manager.loadAllChannels() }
        requests.clear()
        release.countDown()
        withTimeout(10_000) { replaced.join() }
        assertEquals(emptyList<String>(), requests.toList())
        assertEquals(listOf("a", "b"), manager.names())
    }

    @Test
    fun `a reset during a load is not undone when the load finishes`() = runBlocking {
        val manager = manager()
        hold = true
        val job = CoroutineScope(Dispatchers.Main + Job()).launch { manager.loadAllChannels() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        manager.deleteAllData()
        release.countDown()
        withTimeout(10_000) { job.join() }
        assertEquals(emptyList<String>(), manager.names())
        assertEquals(false, manager.isLoading.value)
    }

    @Test
    fun `a reset clears the favourite groups`() = runBlocking {
        val manager = manager()
        manager.toggleGroupFavorite("G-a")
        manager.deleteAllData()
        assertEquals(emptyList<String>(), manager.favoriteGroupNames.value)
    }

    @Test
    fun `an added account's groups start hidden when a refresh replaces its load`() = runBlocking {
        val manager = manager()
        hold = true
        val added = CoroutineScope(Dispatchers.Main + Job()).async { manager.addAccount(account("c")) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        // The refresh is held too, so the replaced load returns first.
        val refresh = CoroutineScope(Dispatchers.Main + Job()).launch { manager.loadAllChannels() }
        release.countDown()
        withTimeout(10_000) { refresh.join() }

        assertEquals(1, withTimeout(10_000) { added.await() }.newGroupCount)
        assertEquals(listOf("G-a", "G-b"), manager.groups.value.map { it.name })
    }
}
