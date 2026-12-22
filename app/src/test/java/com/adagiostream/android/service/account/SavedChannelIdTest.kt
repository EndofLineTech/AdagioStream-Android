package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.TimeUnit

/**
 * beads_adagio-t5c6: up to v1.0.98 channel IDs weren't scoped by account (c636b60 scoped them), so a startup stream
 * or last played saved then holds a bare provider ID. It finds its channel only when exactly one account has it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SavedChannelIdTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val espn = mockk<ESPNScoreService>(relaxed = true)
    private val custom = mockk<CustomPlaylistManager> {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
        coEvery { resetAll() } returns Unit
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/jazz.m3u", "/jazz-copy.m3u" -> ok(m3u("jazz", "Jazz"))
                "/news.m3u" -> ok(m3u("news", "News"))
                "/numbered.m3u" -> ok(m3u("1234", "Numbered"))
                else -> MockResponse.Builder().code(500).build()
            }
        }
        every { espn.gamesByChannel } returns MutableStateFlow(emptyMap())
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun m3u(tvgId: String, name: String) = """
        #EXTM3U
        #EXTINF:-1 tvg-id="$tvgId" group-title="Music",$name
        https://stream.example/$tvgId
    """.trimIndent()

    private fun ok(body: String) = MockResponse.Builder().code(200).body(body).build()

    private fun account(id: String, path: String, enabled: Boolean = true) =
        Account(id = id, name = "Provider", type = AccountType.M3U(server.url(path).toString()), isEnabled = enabled)

    private suspend fun loaded(vararg accounts: Account): AccountManager {
        coEvery { persistence.loadAccounts() } returns accounts.toList()
        return AccountManager(
            persistenceService = persistence,
            client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
            sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
            espnScoreService = espn,
            customPlaylistManager = custom,
            audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
            bookPlaces = { mockk(relaxed = true) },
        ).also { it.awaitInitialLoad() }
    }

    @Test
    fun `an ID from before scoping finds its channel when one account has it`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"), account("b", "/news.m3u"))
        advanceUntilIdle()
        assertEquals("a:jazz", manager.currentChannelId("jazz"))
        assertEquals("b:news", manager.currentChannelId("news"))
    }

    @Test
    fun `an ID of today stays as it is`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"))
        advanceUntilIdle()
        assertEquals("a:jazz", manager.currentChannelId("a:jazz"))
        assertEquals("gone:jazz", manager.currentChannelId("gone:jazz"))
    }

    @Test
    fun `two accounts with the ID leave it unmatched`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"), account("b", "/jazz-copy.m3u"))
        advanceUntilIdle()
        assertEquals("jazz", manager.currentChannelId("jazz"))
    }

    @Test
    fun `an account that is off still counts`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"), account("b", "/jazz-copy.m3u", enabled = false))
        advanceUntilIdle()
        assertEquals("jazz", manager.currentChannelId("jazz"))
    }

    @Test
    fun `an account that failed to load could have it, so nothing matches`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"), account("b", "/broken.m3u"))
        advanceUntilIdle()
        assertEquals("jazz", manager.currentChannelId("jazz"))
    }

    // An old Xtream ID is a bare stream number, the same on many providers: one from an account deleted since could
    // otherwise find another login's channel. So an ID of only digits never matches, whatever account has it now.
    @Test
    fun `an ID of only digits stays unmatched, as an old Xtream ID could be another login's`() = runTest {
        val manager = loaded(account("a", "/numbered.m3u"))
        advanceUntilIdle()
        assertEquals("1234", manager.currentChannelId("1234"))
    }

    @Test
    fun `an unknown ID stays unmatched`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"))
        advanceUntilIdle()
        assertEquals("rock", manager.currentChannelId("rock"))
    }

    // Pins today's behaviour (reported, not changed here): identical accounts list their channels twice, and a
    // favourite (keyed name|stream address, not by account) shows on both copies.
    @Test
    fun `identical accounts list a channel twice, and a favourite marks both`() = runTest {
        val manager = loaded(account("a", "/jazz.m3u"), account("b", "/jazz-copy.m3u"))
        advanceUntilIdle()
        assertEquals(listOf("a:jazz", "b:jazz"), manager.channels.value.map { it.id })
        manager.toggleFavorite(manager.channels.value.first())
        advanceUntilIdle()
        assertEquals(listOf(true, true), manager.channels.value.map { it.isFavorite })
    }
}
