package com.adagiostream.android.service.player

import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import com.google.common.util.concurrent.MoreExecutors
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.EPGEntry
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.epgKey
import com.adagiostream.android.testutil.TestFixtures
import com.adagiostream.android.testutil.TestFixtures.makeChannel
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.service.audiobookshelf.AbsEpisode
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AbsMedia
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import android.os.Looper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.verify
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import io.mockk.mockk
import com.adagiostream.android.service.download.AudiobookDownloadManager
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class CarBrowseCallbackTest {
    private val service = AudioPlaybackService()
    private val callback = service.LibraryCallback()

    /** beads_adagio-aoq: Media3 drops a refused subscription, and every refresh of that list with it. */
    @Test
    fun `opening a list subscribes the car to its changes`() {
        val result = callback.onSubscribe(mockk(relaxed = true), mockk(relaxed = true), "Any group", null).get()
        assertEquals(LibraryResult.RESULT_SUCCESS, result.resultCode)
    }

    /** beads_adagio-uwh */
    @Test
    fun `the car shows the programme of a channel without a guide id`() {
        val now = System.currentTimeMillis()
        val channel = makeChannel(name = "Jazz FM", epgChannelID = null, xtreamStreamId = 7).copy(accountId = "x")
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { channels } returns MutableStateFlow(listOf(channel))
            every { isGroupEnabled(any()) } returns true
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns
                MutableStateFlow(mapOf(channel.epgKey() to listOf(EPGEntry("stream:7", "Late Night", null, now - 60_000, now + 600_000))))
        }
        service.espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }

        val found = callback.onGetSearchResult(mockk(), mockk(relaxed = true), "jazz", 0, 10, null).get().value!!
        assertEquals(listOf("Late Night"), found.map { it.mediaMetadata.subtitle.toString() })
    }

    /** beads_adagio-mo8z: as on the phone and iOS, the car finds only what the user can see. */
    @Test
    fun `car search leaves out channels in hidden groups`() {
        val shown = makeChannel(name = "Jazz Shown").copy(group = "Music")
        val hidden = makeChannel(name = "Jazz Hidden").copy(group = "Secret", isFavorite = true)
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { channels } returns MutableStateFlow(listOf(shown, hidden))
            every { isGroupEnabled("Music") } returns true
            every { isGroupEnabled("Secret") } returns false
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns MutableStateFlow(emptyMap())
        }
        service.espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }

        val found = callback.onGetSearchResult(mockk(), mockk(relaxed = true), "jazz", 0, 10, null).get().value!!
        assertEquals(listOf("Jazz Shown"), found.map { it.mediaMetadata.title.toString() })
    }

    private fun root(
        accountsProblem: String?,
        shownGroups: List<ChannelGroup> = emptyList(),
        shownPlaylists: List<CustomPlaylist> = emptyList(),
        downloads: List<AudiobookDownloadEntity> = emptyList(),
        favorites: List<Channel> = emptyList(),
        accountList: List<Account> = emptyList(),
        loading: Boolean = false,
        loadFailure: String? = null,
    ): List<Pair<String, String>> {
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { carGroups } returns MutableStateFlow(shownGroups)
            every { favoriteChannels() } returns favorites
            every { channels } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(accountList)
            every { isLoading } returns MutableStateFlow(loading)
            every { loadError } returns MutableStateFlow(loadFailure)
            every { lovedTracks } returns MutableStateFlow(emptyList())
            coEvery { storedAccountsProblem() } returns accountsProblem
        }
        service.audiobookDownloadManager = downloadsOf(downloads)
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(shownPlaylists) }
        val result = callback.onGetChildren(mockk(), mockk(relaxed = true), "root", 0, 100, null)
        shadowOf(Looper.getMainLooper()).idle()
        return result.get().value!!.map { it.mediaMetadata.title.toString() to it.mediaMetadata.subtitle.toString() }
    }

    /** beads_adagio-4gk: as CarPlay says, not an ordinary empty list. */
    @Test
    fun `the car says when the saved accounts can't be read`() {
        assertEquals(listOf("Can't read your accounts" to "Open Adagio Stream on your phone"), root("Your saved accounts can't be read"))
    }

    /** parity-c9i: as CarPlay's rootPlaceholderState, an empty root says why. */
    @Test
    fun `the car's empty root says why it is empty`() {
        val iptv = TestFixtures.makeAccount(id = "tv")
        assertEquals(listOf("No Channels" to "Add an account on your phone"), root(null))
        assertEquals(listOf("Loading channels\u2026" to "null"), root(null, accountList = listOf(iptv), loading = true))
        assertEquals(listOf("Couldn't load channels" to "Check your connection"), root(null, accountList = listOf(iptv), loadFailure = "x"))
        assertEquals(listOf("No Channels Available" to "null"), root(null, accountList = listOf(iptv)))
    }

    private fun downloaded(id: String, accountId: String, author: String? = null) = AudiobookDownloadEntity(
        id = id, accountId = accountId, title = "Title $id", author = author, status = DownloadStatus.COMPLETED, createdAt = 0, updatedAt = 0,
    )

    /** Only the phone's database: no server is asked (audiobookshelfApiProvider is never set). */
    private fun downloadsOf(rows: List<AudiobookDownloadEntity>) = mockk<AudiobookDownloadManager> {
        every { observeAll() } returns flowOf(rows)
        every { observeCovers() } returns flowOf(emptyMap())
    }

    /**
     * beads_adagio-97s8 (parity-3c0): offline from a cold start, with no Audiobookshelf account listed, what is
     * downloaded is still there; with nothing downloaded the node is left out, as Podcasts is with no library.
     */
    @Test
    fun `the car's root has Downloads only when something is downloaded, with no server and no account`() {
        assertEquals(
            listOf("Downloads" to "null"),
            root(null, downloads = listOf(downloaded("b1", "gone"))),
        )
        assertEquals(listOf("No Channels" to "Add an account on your phone"), root(null, downloads = listOf(downloaded("b1", "x").copy(status = DownloadStatus.QUEUED))))
    }

    /** beads_adagio-97s8: every download lists, labelled as #173 does, and plays; a removed account's refuses as #171. */
    @Test
    fun `the car's Downloads list shows every download and taps play them, or say the account was removed`() {
        val rows = listOf(downloaded("b1", "shelf", "Author"), downloaded("episode:show:ep", "shelf", "The Show"), downloaded("b2", "gone"))
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { carGroups } returns MutableStateFlow(emptyList())
            every { channels } returns MutableStateFlow(emptyList())
            every { lovedTracks } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(listOf(shelf))
            every { knownAccounts } returns MutableStateFlow(listOf(shelf.copy(name = "Home")))
        }
        service.audiobookDownloadManager = downloadsOf(rows)
        val result = callback.onGetChildren(mockk(), mockk(relaxed = true), DOWNLOADS_ID, 0, 100, null)
        shadowOf(Looper.getMainLooper()).idle()
        val items = result.get().value!!
        assertEquals(
            listOf("Title b1" to "Home · Author", "Title episode:show:ep" to "Home · The Show", "Title b2" to "Removed account"),
            items.map { it.mediaMetadata.title.toString() to it.mediaMetadata.subtitle.toString() },
        )

        val session = mockk<MediaLibraryService.MediaLibrarySession>(relaxed = true)
        service.mediaLibrarySession = session
        items.forEach { tap(it.mediaId, accounts = listOf(shelf)) }
        verify(exactly = 1) { books.play(shelf, "b1", null, null) }
        verify(exactly = 1) { episodes.play(shelf, "show", "ep", any(), any()) }
        verify(exactly = 1) { session.sendError(match { it.code == SessionError.ERROR_INVALID_STATE && it.message == "This account was removed." }) }
        verify(exactly = 0) { books.play(any(), "b2", any(), any()) }
    }

    /**
     * beads_adagio-97s8 (PR #182 review): a playing download's place is saved every 20 s; telling the car each time
     * reloads the list and can lose its scroll. Only what the list shows refreshes it.
     */
    @Test
    fun `the car's Downloads list and root are refreshed only when what they show changes`() {
        val rows = MutableStateFlow(emptyList<AudiobookDownloadEntity>())
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { carGroups } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(emptyList())
            every { knownAccounts } returns MutableStateFlow(listOf(shelf))
        }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        service.audiobookDownloadManager = mockk { every { observeAll() } returns rows }
        val car = mockk<MediaSession.ControllerInfo>()
        val session = mockk<MediaLibraryService.MediaLibrarySession>(relaxed = true) {
            every { connectedControllers } returns listOf(car)
        }
        service.mediaLibrarySession = session
        service.watchCarDownloads()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { session.notifyChildrenChanged(car, ROOT_ID, any(), any()) }

        val book = downloaded("b1", "shelf", "Author")
        rows.value = listOf(book)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { session.notifyChildrenChanged(car, ROOT_ID, 1, null) }
        verify(exactly = 1) { session.notifyChildrenChanged(car, DOWNLOADS_ID, 1, null) }

        rows.value = listOf(book.copy(currentTime = 20.0, updatedAt = 20_000)) // its place, saved while it plays
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { session.notifyChildrenChanged(car, DOWNLOADS_ID, 1, null) }

        rows.value = listOf(book, downloaded("b2", "shelf")) // another one finished
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { session.notifyChildrenChanged(car, DOWNLOADS_ID, 2, null) }
        verify(exactly = 1) { session.notifyChildrenChanged(car, ROOT_ID, any(), any()) }

        rows.value = emptyList()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 2) { session.notifyChildrenChanged(car, ROOT_ID, 1, null) } // its placeholder row (parity-c9i)
    }

    /** As on CarPlay: only when nothing else is there. */
    @Test
    fun `the car shows playlists and groups that are there, not the accounts message`() {
        val problem = "Your saved accounts can't be read"
        val playlist = CustomPlaylist(
            name = "Mine",
            groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(CustomPlaylistEntry(name = "Cam", streamURL = "http://h/1.ts")))),
        )
        assertEquals(listOf("Mine" to "1 channels"), root(problem, shownPlaylists = listOf(playlist)))
        val group = ChannelGroup(name = "News", channels = listOf(makeChannel()))
        assertEquals(listOf("News" to "1 channels"), root(problem, shownGroups = listOf(group)))
        assertEquals(listOf("Favorites" to "1 channels"), root(problem, favorites = listOf(makeChannel())))
    }

    /**
     * parity-c9i, as CarPlay buildRootSections: Favorites (only when there are any), the groups, then every
     * playlist, an empty one too, each with "N channels".
     */
    @Test
    fun `the car's root lists Favorites, groups, then every playlist`() {
        val full = CustomPlaylist(
            name = "Mine",
            groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(CustomPlaylistEntry(name = "Cam", streamURL = "http://h/1.ts")))),
        )
        val empty = CustomPlaylist(name = "Empty", groups = listOf(CustomPlaylistGroup(name = "G")))
        val groups = listOf(ChannelGroup("News", listOf(makeChannel(id = "1"), makeChannel(id = "2"))), ChannelGroup("Music", listOf(makeChannel(id = "3"))))
        assertEquals(
            listOf("Favorites" to "2 channels", "News" to "2 channels", "Music" to "1 channels", "Mine" to "1 channels", "Empty" to "0 channels"),
            root(null, shownGroups = groups, shownPlaylists = listOf(full, empty), favorites = listOf(makeChannel(id = "1"), makeChannel(id = "3"))),
        )
        assertEquals(
            listOf("News" to "2 channels", "Music" to "1 channels", "Mine" to "1 channels", "Empty" to "0 channels"),
            root(null, shownGroups = groups, shownPlaylists = listOf(full, empty)),
        )
    }

    /** parity-c9i: the car's Favorites are the phone's (saved order, playlist copies, none hidden), ids as before. */
    @Test
    fun `the car's Favorites list the phone's favourites in their order`() {
        val copy = CustomPlaylistEntry(id = "entry-1", name = "My Cam", streamURL = "http://h/1.ts").asChannel("G").copy(isFavorite = true)
        val second = makeChannel(id = "acct:2", name = "Two").copy(isFavorite = true)
        service.accountManager = mockk(relaxed = true) {
            every { carGroups } returns MutableStateFlow(emptyList())
            every { channels } returns MutableStateFlow(listOf(second))
            every { lovedTracks } returns MutableStateFlow(emptyList())
            every { favoriteChannels() } returns listOf(copy, second)
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns MutableStateFlow(emptyMap())
        }
        service.espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        val result = callback.onGetChildren(mockk(), mockk(relaxed = true), FAVORITES_ID, 0, 100, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(
            listOf("${FAVORITE_ITEM_PREFIX}entry-1" to "My Cam", "${FAVORITE_ITEM_PREFIX}acct:2" to "Two"),
            result.get().value!!.map { it.mediaId to it.mediaMetadata.title.toString() },
        )
    }

    @Test
    fun `the car's root is refreshed when the accounts become unreadable or readable again`() {
        val problem = MutableStateFlow<String?>(null)
        val loading = MutableStateFlow(false)
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { unreadableAccountsError } returns problem
            every { isLoading } returns loading
            every { loadError } returns MutableStateFlow(null)
            every { carGroups } returns MutableStateFlow(emptyList())
            every { accounts } returns MutableStateFlow(emptyList())
        }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        val car = mockk<MediaSession.ControllerInfo>()
        val session = mockk<MediaLibraryService.MediaLibrarySession>(relaxed = true) {
            every { connectedControllers } returns listOf(car)
        }
        service.mediaLibrarySession = session

        service.refreshRootWhenAccountsProblemChanges()
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 0) { session.notifyChildrenChanged(car, "root", any(), any()) }

        problem.value = "Your saved accounts can't be read"
        shadowOf(Looper.getMainLooper()).idle()
        problem.value = null
        shadowOf(Looper.getMainLooper()).idle()
        loading.value = true // parity-c9i: and for the loading placeholder
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 3) { session.notifyChildrenChanged(car, "root", 1, null) }
    }

    private val wrapper = TestFixtures.vlcWrapper(playbackState = MutableStateFlow(PlaybackState.Paused))
    private val books = mockk<AudiobookPlaybackLauncher>(relaxed = true)
    private val episodes = mockk<PodcastPlaybackLauncher>(relaxed = true)
    private val jazz = makeChannel(id = "a:1", name = "Jazz FM")
    private val shelf = TestFixtures.makeAccount(id = "shelf", type = AccountType.Audiobookshelf(host = "http://h", username = "testuser"))

    private class Tap(val answer: List<MediaItem>?, val ignoredPlayWhenAnswered: Boolean?, val player: VLCSessionPlayer)

    /**
     * Taps [ids] as the car does: Media3 sets the answer on the player, then plays. A legacy controller (Android
     * Auto) plays inside the answer; a Media3 one ([media3]) sends play() on its own afterwards.
     */
    private fun tap(vararg ids: String, media3: Boolean = false, accounts: List<Account> = emptyList(), loads: Boolean = true): Tap {
        service.vlcPlayerWrapper = wrapper
        service.audiobookPlaybackLauncher = books
        service.podcastPlaybackLauncher = episodes
        service.musicLibraryRepository = mockk { coEvery { cachedTrack(any()) } returns null }
        service.espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { channels } returns MutableStateFlow(listOf(jazz))
            every { carGroups } returns MutableStateFlow(emptyList())
            every { feedMetadata } returns MutableStateFlow(emptyMap())
            every { epgEntries } returns MutableStateFlow(emptyMap())
            every { this@mockk.accounts } returns MutableStateFlow(accounts)
            if (!loads) coEvery { awaitInitialLoad() } throws IllegalStateException("no accounts")
        }
        service.customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        val player = VLCSessionPlayer(wrapper)
        service.sessionPlayer = player
        val answer = callback.onAddMediaItems(mockk(), mockk(relaxed = true), ids.map { MediaItem.Builder().setMediaId(it).build() })
        var ignored: Boolean? = null
        answer.addListener({
            ignored = player.ignoresPlay
            player.setMediaItems(answer.get())
            if (!media3) player.play()
        }, MoreExecutors.directExecutor())
        shadowOf(Looper.getMainLooper()).idle()
        if (media3) player.play()
        assertEquals(false, player.ignoresPlay)
        return Tap(if (answer.isDone) answer.get() else null, ignored, player)
    }

    /** beads_adagio-mg1w: Media3 plays after the answer; a tap that found nothing must not resume what was paused. */
    @Test
    fun `a tap on a channel that is gone does not resume what was paused`() {
        val tap = tap("acct-gone:7")
        assertEquals(true, tap.ignoredPlayWhenAnswered)
        verify(exactly = 0) { wrapper.play(any()) }
        verify(exactly = 0) { wrapper.resume() }
    }

    /** beads_adagio-51j8 */
    @Test
    fun `a tap on a channel that is there plays it and answers with what it found`() {
        val tap = tap("a:1")
        assertEquals(false, tap.ignoredPlayWhenAnswered)
        assertEquals("Jazz FM", tap.answer?.single()?.mediaMetadata?.title.toString())
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    /** beads_adagio-51j8: one channel found is a tap that played something. */
    @Test
    fun `a batch with one channel found and one gone plays the one found`() {
        val tap = tap("acct-gone:7", "a:1")
        assertEquals(false, tap.ignoredPlayWhenAnswered)
        assertEquals(listOf("acct-gone:7", "a:1"), tap.answer?.map { it.mediaId })
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    /** beads_adagio-51j8: Media3 controllers (AAOS, Wear) set the items and send play() on their own. */
    @Test
    fun `a Media3 controller's play after a tap that found nothing does not resume what was paused`() {
        val tap = tap("acct-gone:7", media3 = true)
        verify(exactly = 0) { wrapper.resume() }
        tap.player.play() // the user's own play, later
        verify(exactly = 1) { wrapper.resume() }
    }

    /** beads_adagio-51j8 */
    @Test
    fun `a tap on a book or episode whose account is gone does not resume what was paused`() {
        tap("audiobooks_book_b1|gone")
        tap(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "gone"))
        verify(exactly = 0) { wrapper.resume() }
        verify(exactly = 0) { books.play(any(), any(), any(), any()) }
        verify(exactly = 0) { episodes.play(any(), any(), any(), any(), any()) }
    }

    /** beads_adagio-51j8: the launcher opens it; resuming would first play what was paused. */
    @Test
    fun `a book or episode tap starts it without resuming what was paused`() {
        tap("audiobooks_book_b1|shelf", accounts = listOf(shelf))
        tap(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "shelf"), accounts = listOf(shelf))
        verify(exactly = 1) { books.play(shelf, "b1", null, null) }
        verify(exactly = 1) { episodes.play(shelf, "show", "ep", any(), any()) }
        verify(exactly = 0) { wrapper.resume() }
    }

    private val first = TestFixtures.makeAccount(id = "first", type = AccountType.Audiobookshelf(host = "http://other", username = "testuser"))

    /** beads_adagio-9m6w: onAddMediaItems goes through accountFor with the row's account, as CarPlay keeps the list's. */
    @Test
    fun `a book or episode tap plays through the account its row was listed under, not the first one`() {
        tap("audiobooks_book_b1|shelf", accounts = listOf(first, shelf))
        tap(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "shelf"), accounts = listOf(first, shelf))
        verify(exactly = 1) { books.play(shelf, "b1", null, null) }
        verify(exactly = 1) { episodes.play(shelf, "show", "ep", any(), any()) }
        verify(exactly = 0) { books.play(first, any(), any(), any()) }
        verify(exactly = 0) { episodes.play(first, any(), any(), any(), any()) }
    }

    /** beads_adagio-9m6w, parity-u6x: CarPlay still plays through the account it listed the book under. */
    @Test
    fun `a book or episode tap plays through its account after that was turned off`() {
        val off = shelf.copy(isEnabled = false)
        tap("audiobooks_book_b1|shelf", accounts = listOf(first, off))
        tap(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "shelf"), accounts = listOf(first, off))
        verify(exactly = 1) { books.play(off, "b1", null, null) }
        verify(exactly = 1) { episodes.play(off, "show", "ep", any(), any()) }
    }

    /** beads_adagio-9m6w, ll12: in the PO's words, not auth-expired. Never the address or login. */
    @Test
    fun `a book or episode tap whose account is gone tells the car why`() {
        val session = mockk<MediaLibraryService.MediaLibrarySession>(relaxed = true)
        service.mediaLibrarySession = session
        tap("audiobooks_book_b1|gone", accounts = listOf(first))
        tap(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "gone"), accounts = listOf(first))
        verify(exactly = 2) {
            session.sendError(match { it.code == SessionError.ERROR_INVALID_STATE && it.message == "This account was removed." })
        }
        verify(exactly = 0) { books.play(any(), any(), any(), any()) }
        verify(exactly = 0) { episodes.play(any(), any(), any(), any(), any()) }
    }

    /** Browses [parentId] twice: the first asks the server, the second shows what it sent. */
    private fun browse(parentId: String): List<String> {
        repeat(2) { callback.onGetChildren(mockk(), mockk(relaxed = true), parentId, 0, 100, null); shadowOf(Looper.getMainLooper()).idle() }
        val result = callback.onGetChildren(mockk(), mockk(relaxed = true), parentId, 0, 100, null)
        shadowOf(Looper.getMainLooper()).idle()
        return result.get().value!!.map { it.mediaId }
    }

    /**
     * beads_adagio-9m6w items 3 and 4: rows carry the account whose server listed them, also while the accounts have
     * changed and the browse caches have not been dropped yet.
     */
    @Test
    fun `book and episode rows carry the account they were listed from`() {
        val accounts = MutableStateFlow(listOf(shelf))
        service.accountManager = mockk(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
            every { carGroups } returns MutableStateFlow(emptyList())
            every { channels } returns MutableStateFlow(emptyList())
            every { lovedTracks } returns MutableStateFlow(emptyList())
            every { this@mockk.accounts } returns accounts
        }
        service.persistenceService = mockk(relaxed = true) { coEvery { loadSettings() } returns AppSettings() }
        val shelfApi = mockk<AudiobookshelfApi>(relaxed = true) {
            coEvery { getLibraries() } returns listOf(AbsLibrary("lib", "Books", "book"))
            coEvery { getLibraryItems("lib") } returns listOf(AbsLibraryItem("b1"))
            coEvery { getItem("show") } returns AbsLibraryItem("show", media = AbsMedia(episodes = listOf(AbsEpisode("ep"))))
        }
        service.audiobookshelfApiProvider = mockk { every { apiFrom(any()) } returns shelfApi }

        assertEquals(listOf("audiobooks_book_b1|shelf"), browse("audiobooks"))
        assertEquals(listOf(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "shelf")), browse("podcasts_show_show"))

        accounts.value = listOf(first, shelf) // before the service hears of it
        assertEquals(listOf("audiobooks_book_b1|shelf"), browse("audiobooks"))
        assertEquals(listOf(PodcastAutoMediaMapper.episodeMediaId("show", "ep", "shelf")), browse("podcasts_show_show"))
    }

    /** beads_adagio-51j8 */
    @Test
    fun `a song tap with no music account does not resume what was paused`() {
        val tap = tap("music_track_t1")
        assertEquals(true, tap.ignoredPlayWhenAnswered)
        verify(exactly = 0) { wrapper.resume() }
    }

    /** beads_adagio-51j8 (baw.14): an unanswered tap hangs the car. */
    @Test
    fun `a tap is answered when the channels can't be loaded`() {
        val tap = tap("a:1", loads = false)
        assertEquals(listOf("a:1"), tap.answer?.map { it.mediaId })
        verify(exactly = 0) { wrapper.resume() }
    }
}
