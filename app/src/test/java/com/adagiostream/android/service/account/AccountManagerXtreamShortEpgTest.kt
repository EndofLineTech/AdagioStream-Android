package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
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

    /** Follows virtual time, for the server and the app: the short guide's expiry waits with delay(). */
    private val start = System.currentTimeMillis()
    private fun now() = start + mainDispatcherRule.dispatcher.scheduler.currentTime

    private lateinit var server1: MockWebServer
    private lateinit var server2: MockWebServer
    private val shortEpg1 = CopyOnWriteArrayList<RecordedRequest>()
    private val shortEpg2 = CopyOnWriteArrayList<RecordedRequest>()

    private fun recordingDispatcher(
        sink: MutableList<RecordedRequest>,
        guideTitle: String? = null,
        guideId: String = "\"ch\"",
        guideChannel: String = "ch",
        shortEndsInSec: Long = 3_600,
    ) = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.url.encodedPath == "/xmltv.php" && guideTitle != null) {
                val now = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC)
                val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss +0000")
                return MockResponse.Builder().code(200).body(
                    """<tv><programme channel="$guideChannel" start="${fmt.format(now.minusHours(1))}" stop="${fmt.format(now.plusHours(1))}"><title>$guideTitle</title></programme></tv>""",
                ).build()
            }
            return when (request.url.queryParameter("action")) {
                // Real loadAllChannels path, so Channel.accountId comes from production code.
                "get_live_streams" -> MockResponse.Builder().code(200).body(
                    """[{"stream_id":42,"name":"News","category_id":"1","epg_channel_id":$guideId}]""",
                ).build()
                "get_short_epg" -> {
                    sink.add(request)
                    val nowSec = now() / 1000
                    MockResponse.Builder().code(200).body(
                        """{"epg_listings":[{"title":"Show","epg_id":$guideId,"start_timestamp":${nowSec - 7_200},"stop_timestamp":${nowSec + shortEndsInSec}}]}""",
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
            bookPlaces = { io.mockk.mockk(relaxed = true) },
        ).also {
            it.clock = ::now
            it.epgDispatcher = mainDispatcherRule.dispatcher // so advancing time also runs the rebuilds
        }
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

    // parity-t68.43: channels without a guide id use "<account>:stream:<streamId>".
    @Test
    fun `short EPG of a channel without a guide id is its own and never shared`() = runTest {
        for (missing in listOf("\"\"", "null")) {
            server1.dispatcher = recordingDispatcher(shortEpg1, guideId = missing)
            server2.dispatcher = recordingDispatcher(shortEpg2, guideId = missing)
            val manager = manager(listOf(xtream("one", server1, "user1"), xtream("two", server2, "user2")))
            manager.awaitInitialLoad()

            manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

            val epg = manager.epgEntries.value
            assertEquals("Show", epg.epgFor(liveChannel(manager, "one"))?.single()?.title)
            assertEquals(null, epg.epgFor(liveChannel(manager, "two")))
            assertEquals(setOf("one:stream:42"), epg.keys)
        }
    }

    @Test
    fun `a channel without a guide id does not show the guide whose id is its stream number`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Other", guideId = "\"\"", guideChannel = "42")
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()

        assertEquals(null, manager.epgEntries.value.epgFor(liveChannel(manager, "one")))
    }

    @Test
    fun `a short EPG that has ended is ignored`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One", shortEndsInSec = -60)
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()

        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

        assertEquals("Guide One", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)
    }

    @Test
    fun `the full guide comes back when the short EPG ends`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))
        assertEquals("Show", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)

        advanceUntilIdle() // past the end of the short guide

        val epg = manager.epgEntries.value
        assertEquals("Guide One", epg.epgFor(liveChannel(manager, "one"))?.single()?.title)
        assertEquals("Guide One", epg.epgFor(channel(null))?.single()?.title)
    }

    @Test
    fun `an ended short EPG goes within a minute of waking from deep sleep`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One")
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

        manager.clock = { now() + 7_200_000 } // the wall clock moved on while delay() stood still
        advanceTimeBy(60_001)

        assertEquals("Guide One", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)
    }

    // Outlasts the virtual time a refresh spends waiting.
    private val LONG = 30L * 24 * 3_600

    // beads_adagio-4mc: a refresh drops only the short guides the new full guide covers (iOS setEPG).
    @Test
    fun `refresh keeps the short guide of a channel the full guide does not cover`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideId = "null", shortEndsInSec = LONG)
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

        manager.loadAllChannels()

        assertEquals("Show", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)
    }

    @Test
    fun `refresh replaces the short guide of a channel the full guide covers`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One", shortEndsInSec = LONG)
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))

        manager.loadAllChannels()

        assertEquals("Guide One", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)
    }

    @Test
    fun `edited or disabled accounts lose their short guides on refresh`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideId = "null", shortEndsInSec = LONG)
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))
        val ch = liveChannel(manager, "one")

        manager.updateAccount(xtream("one", server1, "user1b"))
        assertEquals(null, manager.epgEntries.value.epgFor(ch))

        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))
        assertEquals("Show", manager.epgEntries.value.epgFor(ch)?.single()?.title)
        manager.toggleAccountEnabled("one")
        assertEquals(null, manager.epgEntries.value.epgFor(ch))
    }

    // Review: a failed guide download must not let the old cached guide evict short guides.
    @Test
    fun `refresh keeps the short guide when the guide download fails`() = runTest {
        server1.dispatcher = recordingDispatcher(shortEpg1, guideTitle = "Guide One", shortEndsInSec = LONG)
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        manager.loadXtreamEPGForChannel(liveChannel(manager, "one"))
        val good = recordingDispatcher(shortEpg1, guideTitle = "Guide One", shortEndsInSec = LONG)
        server1.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.url.encodedPath == "/xmltv.php") MockResponse.Builder().code(500).build() else good.dispatch(request)
        }

        manager.loadAllChannels()

        assertEquals("Show", manager.epgEntries.value.epgFor(liveChannel(manager, "one"))?.single()?.title)
    }

    // Review: a reply that arrives after the account was disabled must not be stored.
    @Test
    fun `a late short EPG reply for a since disabled account is dropped`() = runTest {
        val good = recordingDispatcher(shortEpg1, shortEndsInSec = LONG, guideId = "null")
        val release = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.concurrent.CountDownLatch(1)
        server1.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.url.queryParameter("action") == "get_short_epg") {
                    asked.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                return good.dispatch(request)
            }
        }
        val manager = manager(listOf(xtream("one", server1, "user1")))
        manager.awaitInitialLoad()
        val ch = liveChannel(manager, "one")

        val pending = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            manager.loadXtreamEPGForChannel(ch)
        }
        assertTrue(asked.await(10, java.util.concurrent.TimeUnit.SECONDS))
        manager.toggleAccountEnabled("one")
        release.countDown()
        pending.join()

        assertEquals(null, manager.epgEntries.value.epgFor(ch))
    }

    // beads_adagio-nf54: the short guide is merged into the schedule (iOS mergeShortGuide / overlayShortGuides).

    /** Minutes from [start]; [end] too. */
    private fun p(title: String, from: Long, to: Long) =
        EPGEntry("ch", title, start = start + from * 60_000, end = start + to * 60_000)

    private fun merged(full: List<EPGEntry>, short: List<EPGEntry>) =
        AccountManager.mergeShortGuide(full, short).map { it.title }

    @Test
    fun `merge keeps what the short guide does not touch and lets it win overlaps`() {
        val full = listOf(p("old1", 0, 100), p("old2", 100, 200), p("old3", 200, 300), p("old4", 300, 400))
        assertEquals(listOf("old1", "new2", "old4"), merged(full, listOf(p("new2", 120, 220))))
    }

    @Test
    fun `merge treats a changed start as overlap and touching as not`() {
        assertEquals(listOf("a2", "b"), merged(listOf(p("a", 0, 100), p("b", 100, 200)), listOf(p("a2", 10, 100))))
    }

    @Test
    fun `merge sorts by start and handles empty sides`() {
        assertEquals(listOf("s1", "s2"), merged(emptyList(), listOf(p("s2", 50, 60), p("s1", 0, 50))))
        assertEquals(listOf("f"), merged(listOf(p("f", 0, 1)), emptyList()))
    }

    /** What one account's server answers now, minutes from [start]. */
    private class Guides(var full: List<EPGEntry> = emptyList(), var short: List<EPGEntry> = emptyList()) {
        var shortFails = false
    }

    private val one = Guides()
    private val two = Guides()
    private var minutes = 0L

    /** runTest waits for all pending delays at the end, so the standing clock must then pass every programme. */
    private fun guideTest(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            minutes = LONG
        }
    }

    /** Two Xtream accounts with the guides in [one] and [two]; the clock stands at [minutes]. */
    private suspend fun guideManager(order: List<String> = listOf("one", "two")): AccountManager {
        fun serve(server: MockWebServer, guides: Guides, sink: MutableList<RecordedRequest>) {
            val other = recordingDispatcher(sink)
            val format = java.time.format.DateTimeFormatter.ofPattern("yyyyMMddHHmmss +0000").withZone(java.time.ZoneOffset.UTC)
            fun time(ms: Long) = format.format(java.time.Instant.ofEpochMilli(ms))
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when {
                        request.url.encodedPath == "/xmltv.php" -> guides.full.joinToString("", "<tv>", "</tv>") {
                            """<programme channel="ch" start="${time(it.start)}" stop="${time(it.end)}"><title>${it.title}</title></programme>"""
                        }
                        request.url.queryParameter("action") == "get_short_epg" -> {
                            if (guides.shortFails) return MockResponse.Builder().code(500).build()
                            guides.short.joinToString(",", """{"epg_listings":[""", "]}") {
                                """{"title":"${it.title}","epg_id":"ch","start_timestamp":${it.start / 1000},"stop_timestamp":${it.end / 1000}}"""
                            }
                        }
                        else -> return other.dispatch(request)
                    }
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
        }
        serve(server1, one, shortEpg1)
        serve(server2, two, shortEpg2)
        val all = mapOf("one" to xtream("one", server1, "user1"), "two" to xtream("two", server2, "user2"))
        return manager(order.map(all::getValue)).also {
            it.clock = { start + minutes * 60_000 }
            it.awaitInitialLoad()
        }
    }

    private suspend fun AccountManager.tune(accountId: String) = loadXtreamEPGForChannel(liveChannel(this, accountId))

    /** What a channel of [accountId] with guide id "ch" shows; "m3u" has no guide of its own. */
    private fun AccountManager.titles(accountId: String) = epgEntries.value.epgFor(channel(accountId))?.map { it.title }

    private val bothOrders = listOf(listOf("one", "two"), listOf("two", "one"))

    @Test
    fun `tuning keeps the rest of the day`() = guideTest {
        one.full = listOf(p("old1", -50, 100), p("old2", 100, 200), p("old3", 200, 300))
        one.short = listOf(p("new2", 110, 200))
        val manager = guideManager()

        manager.tune("one")

        assertEquals(listOf("old1", "new2", "old3"), manager.titles("one"))
        assertEquals(listOf("old1", "new2", "old3"), manager.titles("m3u")) // the owner updates the shared entry
    }

    @Test
    fun `a short guide never changes another account's full day, in either order`() = guideTest {
        for (order in bothOrders) {
            one.short = listOf(p("A1", -50, 100))
            two.full = listOf(p("B1", -50, 100), p("B2", 100, 200), p("B3", 200, 300))
            two.short = listOf(p("B2 short", 100, 200))
            val manager = guideManager(order)

            manager.tune("one")
            assertEquals(listOf("A1", "B2", "B3"), manager.titles("one"))
            assertEquals(listOf("B1", "B2", "B3"), manager.titles("two"))
            assertEquals(listOf("B1", "B2", "B3"), manager.titles("m3u"))

            manager.tune("two")
            assertEquals(listOf("B1", "B2 short", "B3"), manager.titles("m3u"))
            assertEquals(listOf("A1", "B2 short", "B3"), manager.titles("one"))
        }
    }

    @Test
    fun `with no full guide the first account in the list supplies the shared entry, whoever was tuned first`() = guideTest {
        for (order in bothOrders) {
            one.short = listOf(p("A1", -50, 100))
            two.short = listOf(p("B1", -50, 100), p("B2", 100, 200))
            val manager = guideManager(order)

            manager.tune("two")
            assertEquals(listOf("B1", "B2"), manager.titles("m3u"))
            assertEquals(listOf("B1", "B2"), manager.titles("one"))

            manager.tune("one")
            val shared = if (order.first() == "one") listOf("A1") else listOf("B1", "B2")
            assertEquals(shared, manager.titles("m3u"))
            assertEquals(if (order.first() == "one") listOf("A1") else listOf("A1", "B2"), manager.titles("one"))
            assertEquals(listOf("B1", "B2"), manager.titles("two"))
        }
    }

    @Test
    fun `a full guide that arrives later takes over the shared entry`() = guideTest {
        for (order in bothOrders) {
            one.short = listOf(p("A1", -50, 100))
            two.full = emptyList()
            val manager = guideManager(order)
            manager.tune("one")
            assertEquals(listOf("A1"), manager.titles("m3u"))

            two.full = listOf(p("B1", -50, 100), p("B2", 100, 200))
            manager.loadAllChannels()

            assertEquals(listOf("B1", "B2"), manager.titles("m3u"))
            assertEquals(listOf("A1", "B2"), manager.titles("one"))
        }
    }

    @Test
    fun `the account's own later full guide replaces its short guide`() = guideTest {
        one.full = listOf(p("old1", -50, 100), p("old2", 100, 200))
        one.short = listOf(p("short1", -50, 100))
        val manager = guideManager()
        manager.tune("one")
        assertEquals(listOf("short1", "old2"), manager.titles("one"))

        one.full = listOf(p("fresh1", -50, 100), p("fresh2", 100, 200))
        manager.loadAllChannels()

        assertEquals(listOf("fresh1", "fresh2"), manager.titles("one"))
    }

    @Test
    fun `an empty or failed short guide keeps the merged schedule`() = guideTest {
        one.full = listOf(p("old1", -50, 100), p("old2", 100, 200))
        one.short = listOf(p("short1", -50, 100))
        val manager = guideManager()
        manager.tune("one")

        one.short = emptyList()
        manager.tune("one")
        assertEquals(listOf("short1", "old2"), manager.titles("one"))

        one.shortFails = true
        manager.tune("one")
        assertEquals(listOf("short1", "old2"), manager.titles("one"))
    }

    @Test
    fun `ended short programmes stop hiding other listings`() = guideTest {
        for (order in bothOrders) {
            minutes = 0
            // A2 overlaps the start of B2, then ends while B2 is still on.
            one.short = listOf(p("A1", -50, 100), p("A2", 100, 150))
            two.full = listOf(p("B1", -50, 100), p("B2", 100, 400))
            val manager = guideManager(order)
            manager.tune("one")
            assertEquals(listOf("A1", "A2"), manager.titles("one"))

            minutes = 100
            advanceTimeBy(60_001)
            assertEquals(listOf("B1", "A2"), manager.titles("one"))

            minutes = 150
            advanceTimeBy(60_001)
            assertEquals(listOf("B1", "B2"), manager.titles("one"))
            assertEquals(null, manager.epgEntries.value["one:ch"])
            assertEquals(listOf("B1", "B2"), manager.titles("m3u"))
        }
    }

    // iOS parseShortEPG skips these; merged, one without a length would show twice.
    @Test
    fun `a short programme that does not end after it starts is ignored`() = guideTest {
        one.short = listOf(p("none", 30, 30), p("backwards", 60, 40), p("ok", 100, 200))
        val manager = guideManager()

        manager.tune("one")

        assertEquals(listOf("ok"), manager.titles("one"))
    }

    @Test
    fun `tuning rebuilds the guide off the main thread and leaves other schedules alone`() = guideTest {
        one.full = listOf(p("old1", -50, 100), p("old2", 100, 200))
        two.full = listOf(p("B1", -50, 100))
        one.short = listOf(p("short1", -50, 100))
        val manager = guideManager()
        val before = manager.epgEntries.value
        val held = mutableListOf<Runnable>()
        manager.epgDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                synchronized(held) { held.add(block) }
            }
        }

        val tuning = launch { manager.tune("one") }
        val deadline = System.nanoTime() + 10_000_000_000
        while (synchronized(held) { held.isEmpty() } && System.nanoTime() < deadline) {
            testScheduler.runCurrent()
            Thread.sleep(5)
        }
        assertEquals(1, held.size)
        assertSame("nothing changes until the background work ran", before, manager.epgEntries.value)

        // A tune left meanwhile must not lose the result.
        tuning.cancel()
        held.single().run()
        assertEquals(listOf("short1", "old2"), manager.titles("one"))
        assertSame(before["two:ch"], manager.epgEntries.value["two:ch"])
    }

    // beads_adagio-b4ud: Delete All My Data leaves no guide in memory, and a rebuild already running doesn't put it back.
    @Test
    fun `delete all my data clears the guide and a rebuild in flight does not bring it back`() = guideTest {
        coEvery { custom.resetAll() } returns Unit
        one.full = listOf(p("old1", 40, 100))
        one.short = listOf(p("short1", -50, 30))
        val manager = guideManager()
        manager.tune("one")
        assertEquals(listOf("short1", "old1"), manager.titles("one"))

        // The short guide ends: its rebuild is held on the background dispatcher when the data is deleted.
        val held = mutableListOf<Runnable>()
        manager.epgDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                synchronized(held) { held.add(block) }
            }
        }
        minutes = 31
        advanceTimeBy(60_001)
        assertEquals(1, held.size)

        manager.deleteAllData()
        assertEquals(emptyMap<String, List<EPGEntry>>(), manager.epgEntries.value)

        while (true) {
            val block = synchronized(held) { held.removeFirstOrNull() } ?: break
            block.run()
            testScheduler.runCurrent()
        }
        minutes = LONG
        advanceUntilIdle()
        assertEquals(emptyMap<String, List<EPGEntry>>(), manager.epgEntries.value)
    }
}
