package com.adagiostream.android.service.account

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.SettingsLoadResult
import com.adagiostream.android.service.persistence.favoriteId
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

/**
 * parity-ex5 (PO: as iOS, ProviderManager favoriteRows / toggleFavorite): a favourite in a hidden group leaves
 * Favorites but stays saved; un-hiding brings it back, and its star can't be changed while it is hidden.
 */
@RunWith(RobolectricTestRunner::class)
class HiddenGroupFavoritesTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val server = MockWebServer()
    private var storedSettings = AppSettings(sortMode = SortMode.ACCOUNT_ORDER, groupSortMode = SortMode.ACCOUNT_ORDER)
    private var stored = listOf<String>()

    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadFavoriteIds() } answers { stored }
        coEvery { saveFavoriteIds(any()) } answers { stored = firstArg() }
        coEvery { favoritesNeedConversion() } returns false
        coEvery { loadLovedTracks() } returns emptyList()
        coEvery { loadSettingsResult() } answers { SettingsLoadResult.Loaded(storedSettings) }
        coEvery { updateSettings(any()) } answers {
            firstArg<(AppSettings) -> AppSettings>()(storedSettings).also { storedSettings = it }
        }
        coEvery { loadAccounts() } answers { listOf(Account("a", "a", AccountType.M3U(url = server.url("/a.m3u").toString()))) }
    }
    private val playlists = MutableStateFlow<List<CustomPlaylist>>(emptyList())
    private val custom = mockk<CustomPlaylistManager>(relaxed = true) {
        every { playlists } returns this@HiddenGroupFavoritesTest.playlists
        every { isLoaded } returns MutableStateFlow(true)
        every { loadError } returns MutableStateFlow(null)
    }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().body(
                listOf("News", "Music").joinToString("\n", "#EXTM3U\n") { "#EXTINF:-1 group-title=\"$it\",$it 1\nhttps://s.example/$it" },
            ).build()
        }
        server.start()
    }

    @After
    fun tearDown() = server.close()

    private suspend fun launchApp(): AccountManager {
        val espn = mockk<ESPNScoreService>(relaxed = true) { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        return AccountManager(persistence, testHttpClient(), mockk(relaxed = true), espn, custom, mockk(relaxed = true), { mockk(relaxed = true) })
            .also { withTimeout(10_000) { it.awaitInitialLoad() } }
    }

    private fun AccountManager.favoriteNames() = favoriteChannels().map { it.name }
    private fun AccountManager.channel(name: String) = channels.value.single { it.name == name }

    @Test
    fun `hiding a group hides its favourites, keeps them saved, and un-hiding brings them back in saved order`() = runBlocking {
        val app = launchApp()
        app.toggleFavorite(app.channel("Music 1"))
        app.toggleFavorite(app.channel("News 1"))
        assertEquals(listOf("Music 1", "News 1"), app.favoriteNames())

        app.toggleGroupEnabled("News")
        assertEquals(listOf("Music 1"), app.favoriteNames())
        assertEquals(2, stored.size)

        app.toggleGroupEnabled("News")
        assertEquals(listOf("Music 1", "News 1"), app.favoriteNames())
    }

    /** iOS toggleFavorite returns for a channel that isn't shown (ProviderManager.swift guard in toggleFavorite). */
    @Test
    fun `a hidden channel's star can't be changed`() = runBlocking {
        val app = launchApp()
        app.toggleFavorite(app.channel("News 1"))
        app.toggleGroupEnabled("News")
        app.toggleFavorite(app.channel("News 1"))
        assertEquals(1, stored.size)
        app.toggleGroupEnabled("News")
        assertEquals(listOf("News 1"), app.favoriteNames())
    }

    /** As iOS favoriteRows: a starred channel that isn't shown shows as its copy in the user's playlist. */
    @Test
    fun `a hidden favourite with a playlist copy shows as the copy`() = runBlocking {
        val app = launchApp()
        val news = app.channel("News 1")
        playlists.value = listOf(
            CustomPlaylist(
                name = "Mine",
                groups = listOf(CustomPlaylistGroup(name = "Picks", entries = listOf(CustomPlaylistEntry(news).copy(name = "My News")))),
            ),
        )
        app.toggleFavorite(news)
        app.toggleGroupEnabled("News")
        assertEquals(listOf("My News"), app.favoriteNames())
        assertEquals(news.id, favoriteId(stored.single()))
    }

    /** The only way to remove a hidden favourite without un-hiding: unstar its playlist copy. */
    @Test
    fun `unstarring the copy of a hidden favourite removes it`() = runBlocking {
        val app = launchApp()
        val news = app.channel("News 1")
        playlists.value = listOf(
            CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "Picks", entries = listOf(CustomPlaylistEntry(news))))),
        )
        app.toggleFavorite(news)
        app.toggleGroupEnabled("News")
        app.toggleFavorite(app.favoriteChannels().single())
        assertEquals(emptyList<String>(), stored)
    }
}
