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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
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
import java.util.concurrent.atomic.AtomicInteger

/** beads_adagio-cyh: what the pre-save check reports for real server answers, and that it leaks no address. */
@RunWith(RobolectricTestRunner::class)
class AccountCheckServerErrorTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private val persistence = mockk<PersistenceService>(relaxed = true)
    private val streamRequests = AtomicInteger()
    private var auth = """{"user_info":{"auth":1,"status":"Active"}}"""
    private var categories: () -> MockResponse = { json("[]") }
    private var streams: (Int) -> MockResponse = { status(500) }

    private fun status(code: Int) = MockResponse.Builder().code(code).build()
    private fun json(body: String) = MockResponse.Builder().body(body).build()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.url.encodedPath != "/player_api.php" -> status(404)
                request.url.queryParameter("action") == null -> json(auth)
                request.url.queryParameter("action") == "get_live_categories" -> categories()
                else -> streams(streamRequests.incrementAndGet())
            }
        }
        server.start()
        coEvery { persistence.loadFavoriteIds() } returns emptyList()
        coEvery { persistence.loadLovedTracks() } returns emptyList()
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(AppSettings())
    }

    @After
    fun tearDown() = server.close()

    private suspend fun manager(saved: List<Account> = emptyList()): AccountManager {
        coEvery { persistence.loadAccounts() } returns saved
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        val custom = mockk<CustomPlaylistManager>(relaxed = true) {
            every { playlists } returns MutableStateFlow(emptyList())
            every { isLoaded } returns MutableStateFlow(true)
            every { loadError } returns MutableStateFlow(null)
        }
        return AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
            .also { it.awaitInitialLoad() }
    }

    private val xtream get() = Account(
        id = "x", name = "Mine",
        type = AccountType.XtreamCodes(host = server.url("/").toString(), username = "USER", password = "PASS"),
    )

    private suspend fun AccountManager.checkError(account: Account) =
        runCatching { validateAccount(account) }.exceptionOrNull()?.message

    @Test
    fun `M3U HTTP error shows the status and no address`() = runTest {
        val m3u = Account(
            id = "m", name = "Mine",
            type = AccountType.M3U(url = server.url("/playlist/USER/PASS/m3u_plus").toString()),
        )
        assertEquals("Mine: Server error (HTTP 404)", manager().checkError(m3u))
    }

    @Test
    fun `Xtream stream list HTTP error is a server error after one retry`() = runTest {
        assertEquals("Mine: Server error (HTTP 500)", manager().checkError(xtream))
        // As iOS: two account attempts, each request retried once on a 5xx (parity-409).
        assertEquals(4, streamRequests.get())
    }

    @Test
    fun `Xtream stream list that recovers on the retry passes`() = runTest {
        streams = { if (it == 1) status(503) else json("""[{"stream_id":1,"name":"One"}]""") }
        assertNull(manager().checkError(xtream))
    }

    @Test
    fun `wrong Xtream credentials use the iOS wording`() = runTest {
        auth = """{"user_info":{"auth":0}}"""
        assertEquals("Mine: Authentication failed. Check your username and password.", manager().checkError(xtream))
    }

    @Test
    fun `known account statuses get their own text`() = runTest {
        for ((status, text) in mapOf(
            "Expired" to "This account has expired.",
            "Banned" to "This account is banned.",
            "Disabled" to "This account is disabled.",
        )) {
            auth = """{"user_info":{"auth":1,"status":"$status"}}"""
            assertEquals("Mine: $text", manager().checkError(xtream))
        }
    }

    @Test
    fun `an unknown status or server error never shows the server's own text`() = runTest {
        for (answer in listOf("""{"user_info":{"status":"see secret.example"}}""", """{"error":"see secret.example"}""")) {
            auth = answer
            assertEquals("Mine: Authentication failed. Check your username and password.", manager().checkError(xtream))
        }
    }

    @Test
    fun `a normal refresh still treats a stream list HTTP error as no channels`() = runTest {
        val manager = manager(listOf(xtream))
        assertNull(manager.error.value)
        assertEquals(RawChannelGroupInventory.Complete(emptyMap()), manager.rawChannelGroupInventory.value)
    }

    @Test
    fun `Xtream category list HTTP error fails the check but not a normal refresh`() = runTest {
        streams = { json("""[{"stream_id":1,"name":"One"}]""") }
        categories = { status(500) }
        assertEquals("Mine: Server error (HTTP 500)", manager().checkError(xtream))
        assertEquals(listOf("One"), manager(listOf(xtream)).channels.value.map { it.name })
    }

    // parity-t68.51: as on iOS, only these three statuses refuse an account the server lets in.
    @Test
    fun `Expired, Banned and Disabled are refused in any case, on a check and a refresh`() = runTest {
        streams = { json("""[{"stream_id":1,"name":"One"}]""") }
        for (status in listOf("expired", "BANNED", "Disabled")) {
            auth = """{"user_info":{"auth":1,"status":"$status"}}"""
            assertEquals("Mine: This account ${if (status == "expired") "has" else "is"} ".trimEnd(),
                manager().checkError(xtream)!!.substringBeforeLast(' '))
            assertEquals(emptyList<String>(), manager(listOf(xtream)).channels.value.map { it.name })
        }
    }

    @Test
    fun `any other status loads when auth is 1`() = runTest {
        streams = { json("""[{"stream_id":1,"name":"One"}]""") }
        for (user in listOf(""""auth":1,"status":"Trial"""", """"auth":"1","status":"active"""", """"auth":1""", """"auth":1,"status":null""", """"status":"Active"""")) {
            auth = """{"user_info":{$user}}"""
            assertNull(user, manager().checkError(xtream))
            assertEquals(user, listOf("x:1"), manager(listOf(xtream)).channels.value.map { it.id })
        }
    }

    @Test
    fun `any other status is refused on a refresh too when auth is not 1`() = runTest {
        streams = { json("""[{"stream_id":1,"name":"One"}]""") }
        for (user in listOf(""""auth":0,"status":"Trial"""", """"status":"Trial"""", """"auth":0""")) {
            auth = """{"user_info":{$user}}"""
            val manager = manager(listOf(xtream))
            assertEquals(user, "Failed to load Mine: Authentication failed. Check your username and password.", manager.loadError.value)
            assertEquals(user, 0, manager.channels.value.size)
        }
    }
}
