package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * beads_adagio-98h: on-demand `get_short_epg` must go to the Xtream account
 * that owns the channel — never to whichever Xtream account happens to be first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountManagerXtreamShortEpgTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val espn = mockk<ESPNScoreService>(relaxed = true)
    private val custom = mockk<CustomPlaylistManager> {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }
    private lateinit var server1: MockWebServer
    private lateinit var server2: MockWebServer
    private val shortEpg1 = CopyOnWriteArrayList<RecordedRequest>()
    private val shortEpg2 = CopyOnWriteArrayList<RecordedRequest>()

    private fun recordingDispatcher(sink: MutableList<RecordedRequest>) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.url.queryParameter("action") != "get_short_epg") {
                return MockResponse.Builder().code(404).build()
            }
            sink.add(request)
            return MockResponse.Builder().code(200).body(
                """{"epg_listings":[{"title":"Show","epg_id":"ch","start_timestamp":1,"stop_timestamp":2}]}""",
            ).build()
        }
    }

    @Before
    fun setUp() {
        server1 = MockWebServer().apply { dispatcher = recordingDispatcher(shortEpg1); start() }
        server2 = MockWebServer().apply { dispatcher = recordingDispatcher(shortEpg2); start() }
        every { espn.gamesByChannel } returns MutableStateFlow(emptyMap())
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
    }

    @After
    fun tearDown() {
        server1.close()
        server2.close()
    }

    private fun xtream(id: String, server: MockWebServer, user: String, enabled: Boolean = true) = Account(
        id = id,
        name = id,
        type = AccountType.XtreamCodes(
            host = server.url("/").toString().trimEnd('/'),
            username = user,
            password = "$user-pass",
        ),
        isEnabled = enabled,
    )

    private fun manager(accounts: List<Account>): AccountManager {
        coEvery { persistence.loadAccounts() } returns accounts
        return AccountManager(
            persistenceService = persistence,
            client = OkHttpClient(),
            sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
            espnScoreService = espn,
            customPlaylistManager = custom,
            audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
        )
    }

    private fun channel(accountId: String?) = Channel(
        id = "${accountId ?: "x"}:42",
        name = "News",
        streamURL = "http://example/live/42.ts",
        group = "News",
        epgChannelID = "ch",
        xtreamStreamId = 42,
        accountId = accountId,
    )

    @Test
    fun `short EPG uses the owning Xtream account, not the first one`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(channel("two"))

        assertTrue("first account must not be queried", shortEpg1.isEmpty())
        assertEquals(1, shortEpg2.size)
        val url = shortEpg2.single().url
        assertEquals("user2", url.queryParameter("username"))
        assertEquals("user2-pass", url.queryParameter("password"))
        assertEquals("42", url.queryParameter("stream_id"))
        assertEquals("Show", manager.epgEntries.value["ch"]?.single()?.title)
    }

    @Test
    fun `short EPG makes no request when the owning account is missing, disabled, or unknown`() = runTest {
        val manager = manager(
            listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2", enabled = false)),
        )
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(channel("ghost"))
        manager.loadXtreamEPGForChannel(channel("two"))
        manager.loadXtreamEPGForChannel(channel(null))

        assertTrue(shortEpg1.isEmpty())
        assertTrue(shortEpg2.isEmpty())
    }
}
