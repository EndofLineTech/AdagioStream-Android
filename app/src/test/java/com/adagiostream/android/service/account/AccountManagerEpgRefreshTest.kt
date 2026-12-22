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
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** parity-t68.36: guide refresh rules, matching iOS #41 (ProviderManager.setEPG / pruneEPG). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class AccountManagerEpgRefreshTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var server: MockWebServer
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val espn = mockk<ESPNScoreService>(relaxed = true)
    private val custom = mockk<CustomPlaylistManager> {
        every { playlists } returns MutableStateFlow(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    /** guide path -> response body, absent for a 500. */
    private val guides = ConcurrentHashMap<String, String>()
    private val slowStarted = CountDownLatch(1)
    private val releaseSlow = CountDownLatch(1)
    private val guideRequests = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.url.encodedPath
                    if (path.endsWith(".m3u")) {
                        return MockResponse.Builder().code(200).body("#EXTM3U\n#EXTINF:-1,Ch\nhttps://stream.example/live\n").build()
                    }
                    guideRequests.add(path)
                    if (path == "/slow.xml") {
                        slowStarted.countDown()
                        releaseSlow.await(5, TimeUnit.SECONDS)
                    }
                    val body = guides[path] ?: return MockResponse.Builder().code(500).build()
                    return MockResponse.Builder().code(200).body(body).build()
                }
            }
            start()
        }
        every { espn.gamesByChannel } returns MutableStateFlow(emptyMap())
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
    }

    @After
    fun tearDown() = server.close()

    private fun epg(title: String) =
        """<tv><programme channel="ch" start="20250101120000 +0000" stop="20250101130000 +0000"><title>$title</title></programme></tv>"""

    private fun account(id: String, guidePath: String, enabled: Boolean = true) = Account(
        id = id,
        name = id,
        type = AccountType.M3U(url = server.url("/$id.m3u").toString(), epgUrl = server.url(guidePath).toString()),
        isEnabled = enabled,
    )

    private fun manager(accounts: List<Account>): AccountManager {
        coEvery { persistence.loadAccounts() } returns accounts
        return AccountManager(
            persistenceService = persistence,
            client = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
            sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
            espnScoreService = espn,
            customPlaylistManager = custom,
            audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
            bookPlaces = { io.mockk.mockk(relaxed = true) },
        )
    }

    private fun AccountManager.title(key: String) = epgEntries.value[key]?.single()?.title

    @Test
    fun `disabled account is not downloaded or shown`() = runTest {
        guides["/a.xml"] = epg("A")
        guides["/b.xml"] = epg("B")
        val manager = manager(listOf(account("a", "/a.xml", enabled = false), account("b", "/b.xml")))
        manager.awaitInitialLoad()

        assertEquals(listOf("/b.xml"), guideRequests.toList())
        assertNull(manager.title("a:ch"))
        assertEquals("B", manager.title("ch"))
    }

    @Test
    fun `failed refresh keeps the last good guide`() = runTest {
        guides["/a.xml"] = epg("Good")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        guides.remove("/a.xml")
        manager.loadAllChannels()

        assertEquals("Good", manager.title("a:ch"))
        assertEquals("Good", manager.title("ch"))
    }

    @Test
    fun `empty refresh keeps the last good guide`() = runTest {
        guides["/a.xml"] = epg("Good")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        guides["/a.xml"] = "<tv></tv>"
        manager.loadAllChannels()

        assertEquals("Good", manager.title("a:ch"))
    }

    @Test
    fun `successful refresh replaces the guide`() = runTest {
        guides["/a.xml"] = epg("Old")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        guides["/a.xml"] = epg("New")
        manager.loadAllChannels()

        assertEquals("New", manager.title("a:ch"))
    }

    @Test
    fun `editing the guide URL drops the old guide when the new download fails`() = runTest {
        guides["/a.xml"] = epg("Old")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        manager.updateAccount(account("a", "/moved.xml")) // /moved.xml answers 500
        assertNull(manager.title("a:ch"))
        assertNull(manager.title("ch"))
    }

    @Test
    fun `renaming an account keeps its guide through a failed refresh`() = runTest {
        guides["/a.xml"] = epg("Good")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        guides.remove("/a.xml")
        manager.updateAccount(account("a", "/a.xml").copy(name = "Renamed"))

        assertEquals("Good", manager.title("a:ch"))
    }

    @Test
    fun `disabling an account drops its guide`() = runTest {
        guides["/a.xml"] = epg("Good")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()

        manager.toggleAccountEnabled("a")
        assertNull(manager.title("a:ch"))
    }

    @Test
    fun `deleting an account drops its guide`() = runTest {
        guides["/a.xml"] = epg("Good")
        guides["/b.xml"] = epg("Other")
        val manager = manager(listOf(account("a", "/a.xml"), account("b", "/b.xml")))
        manager.awaitInitialLoad()

        manager.deleteAccount("a")

        assertNull(manager.title("a:ch"))
        assertEquals("Other", manager.title("ch"))
    }

    @Test
    fun `an account with an empty guide does not claim the shared entry`() = runTest {
        guides["/a.xml"] = "<tv></tv>"
        guides["/b.xml"] = epg("B")
        val manager = manager(listOf(account("a", "/a.xml"), account("b", "/b.xml")))
        manager.awaitInitialLoad()

        assertEquals("B", manager.title("ch"))
        assertNull(manager.title("a:ch"))
    }

    @Test
    fun `a download that finishes after its account was disabled is ignored`() = runTest {
        guides["/slow.xml"] = epg("Late")
        guides["/a.xml"] = epg("Early")
        val manager = manager(listOf(account("a", "/a.xml")))
        manager.awaitInitialLoad()
        // Stored only: no reload, so the generation guard alone would not catch it.
        manager.changeAccounts { listOf(account("a", "/slow.xml")) }

        val load = async { manager.loadAllChannels() }
        var started = false
        repeat(500) { if (!started) { runCurrent(); started = slowStarted.await(10, TimeUnit.MILLISECONDS) } }
        assertTrue(started)
        manager.changeAccounts { listOf(account("a", "/slow.xml", enabled = false)) }
        releaseSlow.countDown()
        load.await()

        assertNull(manager.title("a:ch"))
    }
}
