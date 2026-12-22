package com.adagiostream.android.service.account

import android.net.Uri
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.player.CoverProvider
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.testHttpClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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

/** beads_adagio-b1va: once an account is deleted, no cover address leads to its server any more. */
@RunWith(RobolectricTestRunner::class)
class DeletedAccountCoversTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /** Two playlists on one server. Each has a logo there and one elsewhere. */
    private val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val id = request.url.encodedPath.removePrefix("/").removeSuffix(".m3u")
                val logos = listOf(url("/logo/$id.png"), "https://logos.example/$id.png")
                return MockResponse.Builder().body(
                    logos.withIndex().joinToString("\n", "#EXTM3U\n") { (i, logo) ->
                        "#EXTINF:-1 tvg-logo=\"$logo\" group-title=\"G\",$id $i\nhttps://s.example/$id/$i"
                    },
                ).build()
            }
        }
        start()
    }
    private var accounts = listOf(
        playlist("a"),
        playlist("b"),
        Account("music", "Music", AccountType.Subsonic("https://home.example/music/", "u", "p")),
    )
    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } returns emptyList()
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } returns SettingsLoadResult.Loaded(AppSettings())
        coEvery { loadAccounts() } answers { accounts }
        coEvery { saveAccounts(any()) } answers { accounts = firstArg() }
    }
    private val manager by lazy {
        val custom = mockk<CustomPlaylistManager>(relaxed = true) {
            every { playlists } returns MutableStateFlow(emptyList())
            every { isLoaded } returns MutableStateFlow(true)
            every { loadError } returns MutableStateFlow(null)
        }
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
    }

    private val covers = mapOf(
        "a's logo" to server.url("/logo/a.png").toString(),
        "a's logo elsewhere" to "https://logos.example/a.png",
        "a's logo from before" to server.url("/logo/old.png").toString(),
        "b's logo" to server.url("/logo/b.png").toString(),
        "b's logo elsewhere" to "https://logos.example/b.png",
        "album" to "https://home.example/music/rest/getCoverArt.view?u=u&t=t&s=s&id=1",
        "book" to "https://home.example/books/api/items/1/cover?token=t",
        "song on air" to "https://art.example/1.jpg",
    )

    private lateinit var uris: Map<String, Uri>

    private fun playlist(id: String) = Account(id, id, AccountType.M3U(server.url("/$id.m3u").toString()))

    /** The covers that still load from the address given out at the start. */
    private fun known() = uris.filterValues { uri ->
        // Without a context: it stops right after the look-up.
        runCatching { CoverProvider().openFile(uri, "r") }.exceptionOrNull()?.message != "Unknown cover"
    }.keys

    @Before
    fun setUp() = runBlocking {
        CoverProvider.forget()
        manager.awaitInitialLoad()
        assertEquals(4, manager.channels.value.size)
        uris = covers.mapValues { CoverProvider.uriFor(it.value)!! }
        assertEquals(covers.keys, known())
    }

    @After
    fun tearDown() {
        CoverProvider.forget()
        server.close()
    }

    @Test
    fun `a deleted account's covers are forgotten, the others stay`() = runBlocking {
        manager.deleteAccount("a")
        assertEquals(setOf("b's logo", "b's logo elsewhere", "album", "book", "song on air"), known())
        manager.deleteAccount("music")
        assertEquals(setOf("b's logo", "b's logo elsewhere", "book", "song on air"), known())
    }

    @Test
    fun `an edited account's old covers are forgotten, the others stay`() = runBlocking {
        manager.updateAccount(playlist("a").copy(name = "renamed"))
        assertEquals("its name only", covers.keys, known())
        manager.updateAccount(playlist("a").copy(type = AccountType.M3U(server.url("/c.m3u").toString())))
        assertEquals(setOf("b's logo", "b's logo elsewhere", "album", "book", "song on air"), known())
        manager.updateAccount(Account("music", "Music", AccountType.Subsonic("https://home.example/music/", "u", "new")))
        assertEquals(setOf("b's logo", "b's logo elsewhere", "book", "song on air"), known())
    }

    @Test
    fun `deleting all data forgets every cover`() = runBlocking {
        manager.deleteAllData()
        assertEquals(emptySet<String>(), known())
    }
}
