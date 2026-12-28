package com.adagiostream.android.service.player

import android.app.Application
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.LovedTrack
import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.audiobookshelf.AbsEpisode
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AbsMedia
import com.adagiostream.android.service.audiobookshelf.AbsMetadata
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.navidrome.NavidromeApi
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.testutil.TestFixtures
import com.adagiostream.android.testutil.testHttpClient
import com.google.common.util.concurrent.ListenableFuture
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

/** A real MediaBrowser on a real session: it loads a list again whenever it is told to, as the car does. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarBrowserTest {
    private val jazz = TestFixtures.makeChannel(id = "x:1", name = "Jazz", group = "Music", streamURL = "http://1", isFavorite = true)
    private val news = TestFixtures.makeChannel(id = "x:2", name = "News", group = "Talk", streamURL = "http://2")
    private val rock = TestFixtures.makeChannel(id = "x:3", name = "Rock", group = "Music", streamURL = "http://3", isFavorite = true)
    private val accountA = listOf(news, jazz)
    private val songs = TestFixtures.makeTracks(3).map { it.copy(coverArt = null) }

    private val music = mockk<MusicPlaybackCoordinator>(relaxed = true)
    private val playing = MutableStateFlow(emptyMap<String, TrackMetadata>())
    private val queues = mutableListOf<List<Channel>>()
    private val wrapper = TestFixtures.vlcWrapper {
        every { setChannelList(any()) } answers { queues += firstArg<List<Channel>>() }
    }
    private val service = Robolectric.buildService(AudioPlaybackService::class.java).get().apply {
        vlcPlayerWrapper = wrapper
        musicPlaybackCoordinator = music
        accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { carGroups } returns MutableStateFlow(listOf(ChannelGroup("Account A", accountA), ChannelGroup("Account B", listOf(rock))))
            every { favoriteChannels() } answers { channels.value.filter { it.isFavorite } }
            every { channels } returns MutableStateFlow(listOf(jazz, news, rock))
            every { lovedTracks } returns MutableStateFlow(emptyList())
            every { trackMetadata } returns MutableStateFlow(emptyMap())
            every { feedMetadata } returns playing
            every { epgEntries } returns MutableStateFlow(emptyMap())
            every { accounts } returns MutableStateFlow(listOf(Account(id = "s", name = "Music", type = AccountType.Subsonic("http://h", "u", "p"))))
        }
        espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        persistenceService = mockk(relaxed = true) { coEvery { loadSettings() } returns AppSettings() }
        navidromeApiFactory = mockk { every { create(any(), any(), any()) } returns mockk(relaxed = true) }
        musicLibraryRepository = mockk(relaxed = true) {
            coEvery { cachedTracksForAlbum("al") } returns songs
            coEvery { cachedAlbum("al") } returns null
            coEvery { cachedTrack(any()) } answers { songs.find { it.id == firstArg<String>() } }
        }
    }
    private lateinit var session: MediaLibrarySession
    private val refreshed = mutableListOf<String>()

    @Before
    fun setUp() {
        session = MediaLibrarySession.Builder(service, VLCSessionPlayer(wrapper), service.LibraryCallback()).build()
    }

    @After
    fun tearDown() = session.release()

    private fun <T> ListenableFuture<T>.await(): T {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!isDone) {
            check(System.nanoTime() < deadline) { "timed out" }
            settle()
        }
        return get()
    }

    private fun settle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }

    private fun browser(): MediaBrowser = MediaBrowser.Builder(RuntimeEnvironment.getApplication(), session.token)
        .setListener(object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: LibraryParams?) {
                refreshed += parentId
                browser.getChildren(parentId, 0, 1000, null)
            }
        }).buildAsync().await()

    private fun MediaBrowser.open(id: String): List<MediaItem> {
        subscribe(id, null).await()
        return getChildren(id, 0, 1000, null).await().value!!
    }

    private fun MediaBrowser.tap(list: List<MediaItem>, title: String) {
        setMediaItem(list.single { it.mediaMetadata.title.toString() == title })
        settle()
    }

    private fun refresh(id: String) {
        session.notifyChildrenChanged(id, 2, null)
        settle()
        assertEquals(id, refreshed.last())
    }

    @Test
    fun `a song plays its whole album though another list refreshed meanwhile`() {
        val car = browser()
        car.open(FAVORITES_ID)
        val album = car.open("music_album_al")
        refresh(FAVORITES_ID)

        car.tap(album, songs[1].title)

        verify(exactly = 1) { music.playAlbum(songs, 1, any(), any(), any()) }
    }

    @Test
    fun `a favorite chosen in an account list keeps that list though Favorites refreshed`() {
        val car = browser()
        val favorites = car.open(FAVORITES_ID)
        val account = car.open("Account A")
        refresh(FAVORITES_ID)
        car.tap(account, "Jazz")
        refresh("Account A")
        car.tap(favorites, "Jazz")

        assertEquals(listOf(accountA, listOf(jazz, rock)), queues)
        verify(exactly = 2) { wrapper.play(jazz) }
    }

    @Test
    fun `another browser opening a list does not change this one's`() {
        val car = browser()
        val account = car.open("Account A")
        browser().open(FAVORITES_ID)
        car.tap(account, "Jazz")
        assertEquals(listOf(accountA), queues)
    }

    @Test
    fun `a refresh reaches only the lists a browser has open`() {
        val car = browser()
        car.open("Account A")
        session.notifyChildrenChanged("Account B", 1, null)
        session.notifyChildrenChanged("Account A", 2, null)
        settle()
        assertEquals(listOf("Account A"), refreshed)

        car.unsubscribe("Account A").await()
        session.notifyChildrenChanged("Account A", 2, null)
        settle()
        assertEquals(listOf("Account A"), refreshed)
    }

    @Test
    fun `a list loaded again keeps its order and ids when only the second lines change`() {
        val car = browser()
        for (id in listOf(FAVORITES_ID, "Account A", "music_album_al")) {
            playing.value = emptyMap()
            val before = car.open(id)
            playing.value = mapOf(jazz.id to TrackMetadata(title = "So What", artist = "Miles Davis"))
            val after = car.getChildren(id, 0, 1000, null).await().value!!
            assertEquals(before.map { it.mediaId }, after.map { it.mediaId })
            assertEquals(before.map { it.mediaMetadata.title }, after.map { it.mediaMetadata.title })
            if (id == FAVORITES_ID) assertEquals("Miles Davis \u2013 So What", after[0].mediaMetadata.subtitle.toString())
        }
    }

    private fun api(songs: suspend () -> List<Track>) =
        mockk<NavidromeApi>(relaxed = true) { coEvery { getRandomSongs(any()) } coAnswers { songs() } }

    private fun MediaBrowser.songTitles(): List<String> {
        settle()
        return getChildren("music_songs", 0, 1000, null).await().value!!.map { it.mediaMetadata.title.toString() }
    }

    @Test
    fun `random songs load once per account, and a new account never shows the old ones`() {
        val car = browser()
        val old = AccountType.Subsonic("http://old", "u", "p")
        val new = old.copy(host = "http://new")
        var fetches = 0
        val oldApi = api { fetches++; songs.take(2) }
        service.loadRandomSongs(old, oldApi)
        assertEquals(listOf("Track 0", "Track 1"), car.songTitles())
        service.loadRandomSongs(old.copy(), oldApi)
        car.songTitles()
        assertEquals("saving the same account again does not reload", 1, fetches)

        service.loadRandomSongs(new, api { throw IOException("down") })
        assertEquals(emptyList<String>(), car.songTitles())
        service.loadRandomSongs(new, api { songs.takeLast(1) })
        assertEquals("the next save retries", listOf("Track 2"), car.songTitles())
    }

    @Test
    fun `a late reply from the old account's server is dropped`() {
        val car = browser()
        val old = AccountType.Subsonic("http://old", "u", "p")
        val late = CompletableDeferred<List<Track>>()
        service.loadRandomSongs(old, api { late.await() })
        service.loadRandomSongs(old.copy(host = "http://new"), api { songs.takeLast(1) })
        assertEquals(listOf("Track 2"), car.songTitles())
        late.complete(songs.take(2))
        assertEquals(listOf("Track 2"), car.songTitles())
    }

    /** beads_adagio-b1va: what a browser gets leaves the app, so no address in it may have a login. */
    @Test
    fun `no address in the car's lists has a login`() {
        val secretLogo = jazz.copy(logoURL = "http://h/live/me/secret/1.png", streamURL = "http://h/live/me/secret/1.ts")
        every { service.accountManager.channels } returns MutableStateFlow(listOf(secretLogo))
        every { service.accountManager.carGroups } returns MutableStateFlow(listOf(ChannelGroup("Account A", listOf(secretLogo))))
        every { service.accountManager.lovedTracks } returns
            MutableStateFlow(listOf(LovedTrack("A", "T", albumArtURL = "http://h/a.png?token=secret", channelName = "C")))
        coEvery { service.musicLibraryRepository.cachedTracksForAlbum("al") } returns songs.map { it.copy(coverArt = it.id) }
        every { service.navidromeApiFactory.create(any(), any(), any()) } returns NavidromeApi(testHttpClient(), "http://h", "me", "secret")
        val abs = mockk<AudiobookshelfApi>(relaxed = true) {
            every { coverUrl(any(), any(), any()) } answers { "http://h/api/items/${firstArg<String>()}/cover?token=secret".toHttpUrl() }
            coEvery { getLibraries() } returns listOf(AbsLibrary("bl", "Books", "book"), AbsLibrary("pl", "Podcasts", "podcast"))
            coEvery { getLibraryItems(any()) } returns listOf(AbsLibraryItem("item", media = AbsMedia(metadata = AbsMetadata(title = "Item"))))
            coEvery { getItem(any()) } returns AbsLibraryItem("item", media = AbsMedia(episodes = listOf(AbsEpisode("ep", "Episode"))))
        }
        service.audiobookshelfApiProvider = mockk { every { apiFrom(any()) } returns abs }

        val car = browser()
        car.tap(car.open("music_album_al"), songs[1].title) // signs in to the music server
        val lists = listOf(
            FAVORITES_ID, "Account A", "loved_songs", "music_album_al", "audiobooks_library_bl", "podcasts_library_pl", "podcasts_show_item",
        )
        for (id in lists) {
            car.open(id) // the first time some lists are still being fetched
            settle()
            val items = car.getChildren(id, 0, 1000, null).await().value!!
            assertTrue(id, items.isNotEmpty())
            items.forEach {
                assertTrue("$id: ${it.mediaMetadata.artworkUri}", it.mediaMetadata.artworkUri.toString().startsWith("content://"))
                assertNull(id, it.localConfiguration)
                assertNull(id, it.requestMetadata.mediaUri)
            }
        }
    }

    /**
     * beads_adagio-7jhi: a downloaded book's or show's cover comes from its download, online or not; another
     * account's download of the same item is never used.
     */
    @Test
    fun `a downloaded book or show shows its saved cover online and offline, from its own account only`() {
        every { service.accountManager.accounts } returns
            MutableStateFlow(listOf(Account(id = "abs", name = "Books", type = AccountType.Audiobookshelf("http://abs"))))
        var online = false // offline, Audiobookshelf gives no cover address: there is no sign-in
        val abs = mockk<AudiobookshelfApi>(relaxed = true) {
            every { coverUrl(any(), any(), any()) } answers {
                if (online) "http://abs/api/items/${firstArg<String>()}/cover?token=t".toHttpUrl() else null
            }
            coEvery { getLibraries() } returns listOf(AbsLibrary("bl", "Books", "book"), AbsLibrary("pl", "Podcasts", "podcast"))
            coEvery { getLibraryItems("bl") } returns listOf("saved", "elsewhere").map { AbsLibraryItem(it, media = AbsMedia(metadata = AbsMetadata(title = it))) }
            coEvery { getLibraryItems("pl") } returns listOf(AbsLibraryItem("show", media = AbsMedia(metadata = AbsMetadata(title = "Show"))))
            coEvery { getItem(any()) } returns AbsLibraryItem("show", media = AbsMedia(episodes = listOf(AbsEpisode("ep", "Episode"))))
        }
        service.audiobookshelfApiProvider = mockk { every { apiFrom(any()) } returns abs }
        fun saved(account: String, id: String) = "file:/dl/" + com.adagiostream.android.service.download.DownloadPaths.audiobookCoverFileName(account, id)
        service.audiobookDownloadManager = mockk {
            every { observeCovers() } returns kotlinx.coroutines.flow.flowOf(
                mapOf(
                    ("abs" to "saved") to saved("abs", "saved"),
                    ("abs" to "show") to saved("abs", "show"),
                    ("other" to "elsewhere") to saved("other", "elsewhere"),
                ),
            )
        }
        service.watchDownloadCovers()
        settle()

        val car = browser()
        fun covers(id: String): Map<String, android.net.Uri?> {
            car.open(id)
            settle()
            return car.getChildren(id, 0, 1000, null).await().value!!.associate { it.mediaMetadata.title.toString() to it.mediaMetadata.artworkUri }
        }
        for (isOnline in listOf(false, true)) {
            online = isOnline
            val books = covers("audiobooks_library_bl")
            assertEquals("online $online", CoverProvider.uriFor(saved("abs", "saved")), books["saved"])
            assertEquals("online $online", if (online) CoverProvider.uriFor("http://abs/api/items/elsewhere/cover?token=t") else null, books["elsewhere"])
            assertEquals("online $online", CoverProvider.uriFor(saved("abs", "show")), covers("podcasts_library_pl")["Show"])
            assertEquals("online $online", CoverProvider.uriFor(saved("abs", "show")), covers("podcasts_show_show")["Episode"])
        }
    }
}
