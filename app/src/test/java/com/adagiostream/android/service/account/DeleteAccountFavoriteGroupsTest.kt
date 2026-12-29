package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.ChannelGroupingMode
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

/** parity-9f5: deleting an account drops its starred By Source groups; other accounts' stay. */
@RunWith(RobolectricTestRunner::class)
class DeleteAccountFavoriteGroupsTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private var stored = AppSettings(
        channelGroupingMode = ChannelGroupingMode.BY_SOURCE,
        favoriteGroupOrder = listOf("Gone \u2014 News", "Kept \u2014 News"),
    )
    private val server = MockWebServer()
    private lateinit var accounts: List<Account>

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse.Builder().body("#EXTM3U\n#EXTINF:-1 group-title=\"News\",One\nhttps://s.example/1").build()
        }
        server.start()
        accounts = listOf(
            Account("g", "Gone", AccountType.M3U(url = server.url("/g.m3u").toString())),
            Account("k", "Kept", AccountType.M3U(url = server.url("/k.m3u").toString())),
        )
    }

    @After
    fun tearDown() = server.close()

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } answers { SettingsLoadResult.Loaded(stored) }
        coEvery { updateSettings(any()) } answers { firstArg<(AppSettings) -> AppSettings>()(stored).also { stored = it } }
        coEvery { loadAccounts() } answers { accounts }
        coEvery { saveAccounts(any()) } answers { accounts = firstArg() }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    @Test
    fun `deleting an account drops only its starred groups`() = runBlocking {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        val manager = AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
        withTimeout(10_000) { manager.awaitInitialLoad() }

        manager.deleteAccount("g")

        assertEquals(listOf("Kept \u2014 News"), stored.favoriteGroupOrder)
        assertEquals(listOf("Kept \u2014 News"), manager.favoriteGroupNames.value)
    }

    @Test
    fun `a same-named account keeps the starred groups`() = runBlocking {
        accounts = listOf(
            Account("a1", "A", AccountType.M3U(url = server.url("/1.m3u").toString())),
            Account("a2", "A", AccountType.M3U(url = server.url("/2.m3u").toString())),
        )
        stored = stored.copy(favoriteGroupOrder = listOf("A \u2014 A1"))
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        val manager = AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
        withTimeout(10_000) { manager.awaitInitialLoad() }

        manager.deleteAccount("a1")

        assertEquals(listOf("A \u2014 A1"), stored.favoriteGroupOrder)
    }
}
