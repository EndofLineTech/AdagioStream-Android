package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.metadata.SXMMetadataService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.persistence.favoriteId
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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
import java.io.IOException

/** beads_adagio-fgnl: stored legacy M3U channel IDs follow the login-free ones at each successful load. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ChannelIdMigrationLoadTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    // The spec's fixture #1 and #2 (made-up logins).
    private val name = "BBC One"
    private val address = "http://example.com:8080/live/alice/s3cret/12345.ts"
    private val newPasswordAddress = "http://example.com:8080/live/alice/n3wPass/12345.ts"
    private val legacy = "c3e50abc-d4d8-36ec-8bc0-86344c6b30a0"
    private val new = "m3u2-7154ef3cf5ff759b277311f540abbf07"

    @Volatile private var playlist = "#EXTM3U\n#EXTINF:-1,$name\n$address\n"
    @Volatile private var playlistCode = 200

    private var stored = listOf<String>()
    private var favoritesReadable = true
    private var accounts = listOf<Account>()
    private var favoriteSaves = 0
    private val settingsRenames = mutableListOf<Map<String, String>>()
    private val lastPlayedRenames = mutableListOf<Map<String, String>>()
    private val playlistRenames = mutableListOf<Map<String, String>>()
    private var settingsFails = false

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } answers { accounts }
        coEvery { favoritesNeedConversion() } returns false
        coEvery { loadFavoriteIds() } answers { if (!favoritesReadable) throw IOException("busy"); stored }
        coEvery { saveFavoriteIds(any()) } answers { favoriteSaves++; stored = firstArg() }
        coEvery { loadOldFavorites() } returns emptyList()
        coEvery { pendingOldFavorites() } returns emptyList()
        coEvery { renameChannelIdsInSettings(any()) } answers {
            settingsRenames += firstArg<Map<String, String>>()
            if (settingsFails) throw IOException("disk full")
            true
        }
        coEvery { renameLastPlayedChannel(any()) } answers { lastPlayedRenames += firstArg<Map<String, String>>(); true }
    }
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns MutableStateFlow<List<CustomPlaylist>>(emptyList())
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
        coEvery { renameSourceChannelIds(any()) } answers { playlistRenames += firstArg<Map<String, String>>(); 0 }
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse.Builder().code(playlistCode).body(playlist).build()
            }
            start()
        }
    }

    @After
    fun tearDown() = server.close()

    private fun m3u(id: String, enabled: Boolean = true) = Account(id, id.uppercase(), AccountType.M3U(server.url("/$id.m3u").toString()), enabled)

    private fun manager() = AccountManager(
        persistenceService = persistence,
        client = OkHttpClient(),
        sxmMetadataService = mockk<SXMMetadataService>(relaxed = true),
        espnScoreService = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) },
        customPlaylistManager = custom,
        audiobookDownloads = mockk<AudiobookDownloadActions>(relaxed = true),
        bookPlaces = { mockk(relaxed = true) },
    )

    /** A favourite as stored: its ID and the finder for account [account] with the sent ID [sent]. */
    private fun favorite(id: String, account: Account, sent: String): String {
        val channel = Channel(id = "${account.id}:$sent", name = name, streamURL = address, group = "G", accountId = account.id)
        return id + "\n" + AccountManager.channelFinder(channel, AccountManager.loginOf(account))
    }

    private fun AccountManager.favoriteIds() = channels.value.filter { it.isFavorite }.map { it.id }

    @Test
    fun `a legacy favourite gets the new ID, an unknown key stays as it is (spec migration test)`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        stored = listOf(favorite("a:$legacy", a, legacy), "zz:unknown")

        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf(favorite("a:$new", a, new), "zz:unknown"), stored)
        assertEquals(listOf("a:$new"), manager.favoriteIds())
        val ids = mapOf("a:$legacy" to "a:$new", legacy to new)
        assertEquals(listOf(ids), settingsRenames)
        assertEquals(listOf(ids), lastPlayedRenames)
        assertEquals(listOf(ids), playlistRenames)
    }

    @Test
    fun `after the update a password change keeps the favourite (AC2), and a second load writes nothing (AC3)`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        stored = listOf(favorite("a:$legacy", a, legacy))
        val manager = manager()
        manager.awaitInitialLoad()
        manager.loadAllChannels()
        assertEquals(1, favoriteSaves)

        playlist = "#EXTM3U\n#EXTINF:-1,$name\n$newPasswordAddress\n"
        manager.loadAllChannels()

        assertEquals(listOf("a:$new"), manager.favoriteIds())
        assertEquals(1, favoriteSaves)
        assertEquals(listOf("a:$new"), stored.map(::favoriteId))
    }

    @Test
    fun `a failed or empty load writes nothing, and unmapped keys survive ten loads (AC5)`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        val before = listOf(favorite("a:$legacy", a, legacy), "zz:unknown")
        stored = before
        playlistCode = 500
        val manager = manager()
        manager.awaitInitialLoad()
        playlistCode = 200
        playlist = "#EXTM3U\n"
        repeat(10) { manager.loadAllChannels() }

        assertEquals(before, stored)
        assertEquals(0, favoriteSaves)
        coVerify(exactly = 0) { persistence.renameChannelIdsInSettings(any()) }
        coVerify(exactly = 0) { persistence.renameLastPlayedChannel(any()) }
        coVerify(exactly = 0) { custom.renameSourceChannelIds(any()) }
    }

    @Test
    fun `favourites that can't be read are not written, the other stores still are`() = runTest {
        accounts = listOf(m3u("a"))
        favoritesReadable = false
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(0, favoriteSaves)
        assertEquals(1, settingsRenames.size)
    }

    @Test
    fun `an account that is off is left out`() = runTest {
        val a = m3u("a", enabled = false)
        accounts = listOf(a)
        stored = listOf(favorite("a:$legacy", a, legacy))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(0, favoriteSaves)
        coVerify(exactly = 0) { persistence.renameChannelIdsInSettings(any()) }
    }

    @Test
    fun `a store that failed is done at the next load, with no duplicate or loss (AC4)`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        stored = listOf(favorite("a:$legacy", a, legacy), "zz:unknown")
        settingsFails = true
        val manager = manager()
        manager.awaitInitialLoad()
        val afterFirst = stored

        settingsFails = false
        manager.loadAllChannels()

        assertEquals(listOf(favorite("a:$new", a, new), "zz:unknown"), afterFirst)
        assertEquals(afterFirst, stored)
        assertEquals(1, favoriteSaves)
        assertEquals(2, settingsRenames.size)
        assertEquals(2, lastPlayedRenames.size)
    }

    @Test
    fun `a gone account's legacy favourite is found again when the account is added anew`() = runTest {
        val gone = m3u("gone")
        // Same playlist address, so the same login hash.
        val readded = Account("again", "AGAIN", gone.type)
        accounts = listOf(readded)
        stored = listOf(favorite("gone:$legacy", gone, legacy))
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals(listOf("again:$new"), stored.map(::favoriteId))
        assertEquals(listOf("again:$new"), manager.favoriteIds())
    }

    @Test
    fun `a migration save in flight during Delete All brings nothing back (PO ruling)`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        stored = listOf(favorite("a:$legacy", a, legacy))
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val settingsStarted = CompletableDeferred<Unit>()
        val settingsGate = CompletableDeferred<Unit>()
        coEvery { persistence.saveFavoriteIds(any()) } answers { events += "favorites"; stored = firstArg() }
        coEvery { persistence.renameChannelIdsInSettings(any()) } coAnswers {
            settingsStarted.complete(Unit)
            settingsGate.await()
            events += "settings"
            true
        }
        coEvery { persistence.renameLastPlayedChannel(any()) } answers { events += "last played"; true }
        coEvery { custom.renameSourceChannelIds(any()) } answers { events += "playlists"; 1 }
        coEvery { persistence.deleteAllData() } answers { events += "delete" }

        val manager = manager()
        settingsStarted.await()
        val deleting = launch { manager.deleteAllData() }
        advanceUntilIdle()
        settingsGate.complete(Unit)
        deleting.join()

        assertEquals("delete", events.last())
        assertEquals(1, events.count { it == "delete" })
    }

    @Test
    fun `an old ID read before the migration resolves through channelId, until Delete All`() = runTest {
        val a = m3u("a")
        accounts = listOf(a)
        val manager = manager()
        manager.awaitInitialLoad()

        assertEquals("a:$new", manager.channelId("a:$legacy"))
        assertEquals("zz:unknown", manager.channelId("zz:unknown"))
        manager.deleteAllData()
        assertEquals("a:$legacy", manager.channelId("a:$legacy"))
    }

    @Test
    fun `settings not migrated yet (MigrationUninitialized) still find the startup station`() = runTest {
        val settings = AppSettings(startupStreamID = "a:$legacy")
        coEvery { persistence.loadSettingsResult() } returns SettingsLoadResult.MigrationUninitialized(settings)
        coEvery { persistence.renameChannelIdsInSettings(any()) } returns false // not Loaded: never written
        accounts = listOf(m3u("a"))
        val manager = manager()
        manager.awaitInitialLoad()

        val startup = com.adagiostream.android.service.player.savedChannel(
            requireNotNull(settings.startupStreamID), manager.visibleChannels, manager::channelId,
        )
        assertEquals("a:$new", startup?.id)
    }
}
