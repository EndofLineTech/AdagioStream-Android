package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.epgFor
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

    private fun recordingDispatcher(sink: MutableList<RecordedRequest>, guideTitle: String? = null) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.url.encodedPath == "/xmltv.php" && guideTitle != null) {
                val now = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
                val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss +0000")
                return MockResponse.Builder().code(200).body(
                    """<tv><programme channel="ch" start="${fmt.format(now.minusHours(1))}" stop="${fmt.format(now.plusHours(1))}"><title>$guideTitle</title></programme></tv>""",
                ).build()
            }
            return when (request.url.queryParameter("action")) {
                // Real loadAllChannels path, so Channel.accountId comes from production code.
                "get_live_streams" -> MockResponse.Builder().code(200).body(
                    """[{"stream_id":42,"name":"News","category_id":"1","epg_channel_id":"ch"}]""",
                ).build()
                "get_short_epg" -> {
                    sink.add(request)
                    MockResponse.Builder().code(200).body(
                        """{"epg_listings":[{"title":"Show","epg_id":"ch","start_timestamp":1,"stop_timestamp":2}]}""",
                    ).build()
                }
                "get_live_categories" -> MockResponse.Builder().code(200).body("[]").build()
                null -> MockResponse.Builder().code(200).body(
                    """{"user_info":{"username":"u","status":"Active","allowed_output_formats":["ts"]},"server_info":{"url":"host","port":"80"}}""",
                ).build()
                else -> MockResponse.Builder().code(404).build()
            }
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

    private fun liveChannel(manager: AccountManager, accountId: String) =
        manager.channels.value.single { it.accountId == accountId }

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
    fun `loadAllChannels stamps the owning account id on every channel`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        assertEquals(setOf("one", "two"), manager.channels.value.map { it.accountId }.toSet())
    }

    @Test
    fun `short EPG uses the owning Xtream account, not the first one`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(liveChannel(manager, "two"))

        assertTrue("first account must not be queried", shortEpg1.isEmpty())
        assertEquals(1, shortEpg2.size)
        val url = shortEpg2.single().url
        assertEquals("user2", url.queryParameter("username"))
        assertEquals("user2-pass", url.queryParameter("password"))
        assertEquals("42", url.queryParameter("stream_id"))
        assertEquals("Show", manager.epgEntries.value.epgFor(liveChannel(manager, "two"))?.single()?.title)
    }

    @Test
    fun `short EPG makes no request for an unknown account`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(channel("ghost"))

        assertTrue(shortEpg1.isEmpty())
    }

    @Test
    fun `short EPG makes no request for a channel without an account`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(channel(null))

        assertTrue(shortEpg1.isEmpty())
    }

    @Test
    fun `short EPG makes no request when the owning account is disabled`() = runTest {
        val manager = manager(
            listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2", enabled = false)),
        )
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(channel("two"))

        assertTrue(shortEpg1.isEmpty())
        assertTrue(shortEpg2.isEmpty())
    }

    // beads_adagio-lg2: two accounts sharing an epg_channel_id must keep their own programmes.
    @Test
    fun `full EPG with the same channel id stays per account`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        server2.dispatcher = recordingDispatcher(shortEpg2, guideTitle = "Guide Two")
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        val epg = manager.epgEntries.value
        assertEquals("Guide One", epg.epgFor(liveChannel(manager, "one"))?.single()?.title)
        assertEquals("Guide Two", epg.epgFor(liveChannel(manager, "two"))?.single()?.title)
    }

    @Test
    fun `short EPG for one account does not overwrite another account's same channel id`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(liveChannel(manager, "two"))

        val epg = manager.epgEntries.value
        assertEquals("Guide One", epg.epgFor(liveChannel(manager, "one"))?.single()?.title)
        assertEquals("Show", epg.epgFor(liveChannel(manager, "two"))?.single()?.title)
    }

    // Shared-entry rule: own account first, else the bare id; first account in list order owns it.
    private suspend fun twoGuides(order: List<String>): AccountManager {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        server2.dispatcher = recordingDispatcher(shortEpg2, guideTitle = "Guide Two")
        val all = mapOf("one" to xtream("one", server1, "user1"), "two" to xtream("two", server2, "user2"))
        return manager(order.map { all.getValue(it) }).also { it.awaitInitialLoad() }
    }

    @Test
    fun `M3U channel without an EPG URL reads Xtream data`() = runTest {
        val manager = twoGuides(listOf("one", "two"))
        advanceUntilIdle()

        assertEquals("Guide One", manager.epgEntries.value.epgFor(channel("m3u"))?.single()?.title)
    }

    @Test
    fun `account with an empty guide borrows the shared entries`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        assertEquals("Guide One", manager.epgEntries.value.epgFor(liveChannel(manager, "two"))?.single()?.title)
    }

    @Test
    fun `shared winner follows account order, not load order`() = runTest {
        val a = twoGuides(listOf("one", "two"))
        advanceUntilIdle()
        val b = twoGuides(listOf("two", "one"))
        advanceUntilIdle()

        assertEquals("Guide One", a.epgEntries.value.epgFor(channel(null))?.single()?.title)
        assertEquals("Guide Two", b.epgEntries.value.epgFor(channel(null))?.single()?.title)
    }

    @Test
    fun `channel without an account reads the shared entries`() = runTest {
        val manager = twoGuides(listOf("one", "two"))
        advanceUntilIdle()

        assertEquals("Guide One", manager.epgEntries.value.epgFor(channel(null))?.single()?.title)
    }

    @Test
    fun `short EPG updates shared entries only for the account that supplied them`() = runTest {
        val manager = twoGuides(listOf("one", "two"))
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(liveChannel(manager, "two"))
        assertEquals("Guide One", manager.epgEntries.value.epgFor(channel(null))?.single()?.title)

        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))
        assertEquals("Show", manager.epgEntries.value.epgFor(channel(null))?.single()?.title)
    }

    @Test
    fun `short EPG fills a shared gap`() = runTest {
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        advanceUntilIdle()

        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

        assertEquals("Show", manager.epgEntries.value.epgFor(channel(null))?.single()?.title)
    }
}
