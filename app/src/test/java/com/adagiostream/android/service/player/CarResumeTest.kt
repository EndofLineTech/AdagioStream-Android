package com.adagiostream.android.service.player

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.media3.session.MediaSession
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.CarResume
import com.adagiostream.android.model.CarResumeStation
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.persistence.LastPlayed
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** parity-t68.14: what plays when Android Auto reconnects, on the real service with the real car check. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarResumeTest {
    class CarProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor =
            MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(state)) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0
        companion object { @Volatile var state = 0 }
    }

    private val jazz = TestFixtures.makeChannel(id = "x:1", name = "Jazz", group = "Music")
    private val news = TestFixtures.makeChannel(id = "x:2", name = "News", group = "Talk")
    private val hidden = TestFixtures.makeChannel(id = "x:3", name = "Hidden", group = "Off")
    private val songs = TestFixtures.makeTracks(3)
    private val abs = Account(id = "b", name = "Books", type = AccountType.Audiobookshelf("http://h", "u"))
    private val navidrome = Account(id = "s", name = "Music", type = AccountType.Subsonic("http://h", "u", "p"))

    private var settings = AppSettings()
    private var last: LastPlayed? = null
    private val source = MutableStateFlow<PlaybackSource?>(null)
    private val playState = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    private val loadedChannels = MutableStateFlow<List<Channel>>(emptyList())
    private val loadedAccounts = MutableStateFlow<List<Account>>(emptyList())
    private val firstLoad = CompletableDeferred<Unit>()
    private val saved = mutableListOf<LastPlayed>()
    private val book = PlaybackSource.Audiobook("book", "Book", null, null, 400.0, "http://h/cover?token=secret")

    private val list = MutableStateFlow<List<Channel>>(emptyList())
    private val wrapper = mockk<VLCPlayerWrapper>(relaxed = true) {
        every { playbackSource } returns source
        every { playbackState } returns playState
        every { currentChannel } returns MutableStateFlow(null)
        every { timeShiftStatus } returns MutableStateFlow(null)
        every { channelList } returns list
        every { setChannelList(any()) } answers { list.value = firstArg() }
        every { play(any()) } answers { source.value = PlaybackSource.Radio(firstArg()) }
    }
    private val music = mockk<MusicPlaybackCoordinator>(relaxed = true) {
        every { nowPlayingAlbumTitle } returns MutableStateFlow("Album")
    }
    private val books = mockk<AudiobookPlaybackCoordinator>(relaxed = true) { every { isOpening } returns false }
    private val bookLauncher = mockk<AudiobookPlaybackLauncher> {
        coEvery { play(any(), any(), any()) } answers { source.value = book }
    }
    private val episodeLauncher = mockk<PodcastPlaybackLauncher> {
        coEvery { play(any(), any(), any(), any()) } answers { source.value = book.copy(episodeId = "e1") }
    }
    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadSettings() } answers { this@CarResumeTest.settings }
        coEvery { loadLastPlayed() } answers { last }
        coEvery { saveLastPlayed(capture(saved)) } returns true
    }
    private val manager = mockk<AccountManager>(relaxed = true) {
        every { channels } returns loadedChannels
        every { visibleChannels } answers { loadedChannels.value - hidden }
        every { listWithoutTap(any()) } answers { loadedChannels.value - hidden }
        every { groups } returns MutableStateFlow(emptyList())
        every { accounts } returns loadedAccounts
        every { trackMetadata } returns MutableStateFlow(emptyMap())
        every { feedMetadata } returns MutableStateFlow(emptyMap())
        every { epgEntries } returns MutableStateFlow(emptyMap())
        every { lovedTracks } returns MutableStateFlow(emptyList())
        coEvery { awaitInitialLoad() } coAnswers { firstLoad.await() }
    }
    private val service = Robolectric.buildService(AudioPlaybackService::class.java).get().apply {
        vlcPlayerWrapper = wrapper
        musicPlaybackCoordinator = music
        audiobookPlaybackCoordinator = books
        audiobookPlaybackLauncher = bookLauncher
        podcastPlaybackLauncher = episodeLauncher
        accountManager = manager
        persistenceService = persistence
        espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        customPlaylistManager = mockk { every { playlists } returns MutableStateFlow(emptyList()) }
        navidromeApiFactory = mockk { every { create(any(), any(), any()) } returns mockk(relaxed = true) }
    }
    private val callback = service.LibraryCallback()
    private val scope = CoroutineScope(Dispatchers.Main)

    @Before
    fun setUp() {
        CarProvider.state = 0
        Robolectric.buildContentProvider(CarProvider::class.java).create("androidx.car.app.connection")
    }

    @After
    fun tearDown() = scope.cancel()

    private fun settle() = repeat(20) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }

    private fun load() {
        loadedAccounts.value = listOf(navidrome, abs)
        loadedChannels.value = listOf(jazz, news, hidden)
        firstLoad.complete(Unit)
        settle()
    }

    private fun controller(pkg: String): MediaSession.ControllerInfo = mockk(relaxed = true) { every { packageName } returns pkg }

    private fun connect(pkg: String) {
        callback.onConnect(
            mockk(relaxed = true) { every { isAutoCompanionController(any()) } returns (pkg == AUTO_PACKAGE) },
            controller(pkg),
        )
        settle()
    }

    private fun car(connected: Boolean) {
        CarProvider.state = if (connected) 2 else 0
        service.checkCarConnection()
        settle()
    }

    private fun getIn() { connect(AUTO_PACKAGE); car(true) }

    private fun resumption() = callback.onPlaybackResumption(mockk(relaxed = true), controller("com.android.systemui")).also { settle() }

    private fun assertNothingPlayed(what: String = "") {
        verify(exactly = 0) { wrapper.play(any()) }
        verify(exactly = 0) { wrapper.playStartupStation(any(), any()) }
        verify(exactly = 0) { music.playAlbum(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { bookLauncher.play(any(), any(), any()) }
        coVerify(exactly = 0) { episodeLauncher.play(any(), any(), any(), any()) }
        assertEquals(what, null, source.value)
    }

    // ---- the decision -------------------------------------------------------

    @Test
    fun `only an unblocked attempt with a setting and a target plays`() {
        val bools = listOf(false, true)
        for (setting in CarResume.entries) for (target in bools) for (loaded in bools) for (call in bools) for (tried in bools) {
            val expected = setting != CarResume.OFF && target && !loaded && !call && !tried
            assertEquals(
                "$setting target=$target loaded=$loaded call=$call tried=$tried",
                expected,
                shouldResumeInCar(setting, target, loaded, call, tried),
            )
        }
    }

    // ---- AC1 to AC3: what plays ---------------------------------------------

    @Test
    fun `off plays nothing`() {
        last = LastPlayed.Channel("x:1")
        load(); getIn()
        assertNothingPlayed()
    }

    @Test
    fun `last played resumes a channel`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:2")
        load(); getIn()
        verify(exactly = 1) { wrapper.play(news) }
    }

    @Test
    fun `last played resumes music with its queue and place`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.LibraryTrack(songs, 1, 42_000, "Album")
        load(); getIn()
        verify(exactly = 1) { music.playAlbum(songs, 1, any(), "Album", 42_000) }
    }

    @Test
    fun `last played resumes a book and an episode at their own place`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Audiobook("book")
        load(); getIn()
        coVerify(exactly = 1) { bookLauncher.play(abs, "book", null) }

        car(false)
        source.value = null
        last = LastPlayed.PodcastEpisode("show", "e1")
        getIn()
        coVerify(exactly = 1) { episodeLauncher.play(abs, "show", "e1", null) }
    }

    @Test
    fun `a specific station plays on every connection, whatever played last`() {
        settings = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        last = LastPlayed.Channel("x:1")
        load()
        repeat(2) {
            getIn()
            assertEquals(PlaybackSource.Radio(news), source.value)
            car(false)
            source.value = null
        }
        verify(exactly = 2) { wrapper.play(news) }
        verify(exactly = 0) { wrapper.play(jazz) }
    }

    @Test
    fun `a station that is gone or hidden plays nothing`() {
        for (id in listOf("gone", hidden.id)) for (mode in listOf(CarResume.SPECIFIC_STATION, CarResume.LAST_PLAYED)) {
            settings = AppSettings(carResume = mode, carResumeStation = CarResumeStation(id, "Old"))
            last = LastPlayed.Channel(id)
            load(); getIn(); car(false)
            assertNothingPlayed("$mode $id")
        }
    }

    @Test
    fun `a book or music whose account is gone plays nothing`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        for (entry in listOf(LastPlayed.Audiobook("book"), LastPlayed.PodcastEpisode("s", "e"), LastPlayed.LibraryTrack(songs, 0))) {
            last = entry
            load()
            loadedAccounts.value = listOf(abs.copy(isEnabled = false))
            getIn(); car(false)
            assertNothingPlayed("$entry")
        }
    }

    @Test
    fun `the startup station wins`() {
        settings = AppSettings(startupStreamID = "x:1", carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Audiobook("book")
        load(); car(true); connect(AUTO_PACKAGE)
        coVerify(exactly = 0) { bookLauncher.play(any(), any(), any()) }
        verify { wrapper.playStartupStation(jazz, any()) }
    }

    @Test
    fun `a startup station that is gone leaves the setting to act`() {
        settings = AppSettings(startupStreamID = "gone", carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:2")
        load(); getIn()
        verify(exactly = 1) { wrapper.play(news) }
    }

    // ---- AC4: never over something else -------------------------------------

    @Test
    fun `nothing loaded is replaced, paused or not`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED, startupStreamID = null)
        last = LastPlayed.Channel("x:1")
        load()
        for (item in listOf(book, PlaybackSource.Library(songs, 0), PlaybackSource.Radio(news))) {
            for (s in listOf(PlaybackState.Playing, PlaybackState.Paused)) {
                source.value = item
                playState.value = s
                getIn()
                assertEquals(item, source.value)
                car(false)
            }
        }
        verify(exactly = 0) { wrapper.play(any()) }
    }

    @Test
    fun `a book the user is opening is left alone`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        every { books.isOpening } returns true
        load(); getIn()
        assertNothingPlayed()
    }

    @Test
    fun `nothing starts during a call`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        load()
        for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
            audio.mode = mode
            getIn(); car(false)
            assertNothingPlayed("mode $mode")
        }
    }

    @Test
    fun `what the user starts while the channels load stays`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Audiobook("book")
        loadedAccounts.value = listOf(abs)
        getIn()
        assertNothingPlayed("before the channels are there")
        source.value = PlaybackSource.Radio(news)
        load()
        coVerify(exactly = 0) { bookLauncher.play(any(), any(), any()) }
    }

    // ---- AC5, AC6: only a car, once -----------------------------------------

    @Test
    fun `the app, a watch or a headset never triggers it`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        load()
        listOf("com.adagiostream.android", "com.google.android.wearable.app", "com.android.bluetooth").forEach(::connect)
        assertNothingPlayed("no car")
        car(true) // the phone is in a car, but there another app is on
        assertNothingPlayed("not opened in the car")
        connect(AUTO_PACKAGE)
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    @Test
    fun `one attempt per connection, another after the cable was out`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        load(); getIn()
        source.value = null // the user stops it
        getIn(); connect(AUTO_PACKAGE); car(true)
        verify(exactly = 1) { wrapper.play(any()) }

        car(false); car(true)
        verify(exactly = 2) { wrapper.play(jazz) }
    }

    @Test
    fun `leaving the car while the channels load plays nothing`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        getIn(); car(false); load()
        assertNothingPlayed()
    }

    // ---- resume when asked to play with nothing loaded (beads_adagio-qz9) ---

    @Test
    fun `play after the app was closed resumes a book once its account is loaded`() {
        last = LastPlayed.Audiobook("book")
        val result = resumption()
        coVerify(exactly = 0) { bookLauncher.play(any(), any(), any()) }
        loadedAccounts.value = listOf(abs) // the channels may take much longer
        settle()
        coVerify(exactly = 1) { bookLauncher.play(abs, "book", null) }
        assertEquals(1, result.get().mediaItems.size)
    }

    @Test
    fun `play after the app was closed resumes an episode, and a channel once it is loaded`() {
        last = LastPlayed.PodcastEpisode("show", "e1")
        loadedAccounts.value = listOf(abs)
        resumption()
        coVerify(exactly = 1) { episodeLauncher.play(abs, "show", "e1", null) }

        source.value = null
        last = LastPlayed.Channel("x:1")
        val result = resumption()
        load()
        verify(exactly = 1) { wrapper.play(jazz) }
        assertEquals("x:1", result.get().mediaItems.single().mediaId)
    }

    @Test
    fun `a book that can't be opened, or fails, still answers`() {
        last = LastPlayed.Audiobook("book")
        loadedAccounts.value = listOf(abs)
        coEvery { bookLauncher.play(any(), any(), any()) } returns Unit
        assertTrue(resumption().get().mediaItems.isEmpty())
        coEvery { bookLauncher.play(any(), any(), any()) } throws IllegalStateException()
        assertTrue(resumption().get().mediaItems.isEmpty())
    }

    @Test
    fun `what the user starts while a resume waits for the channels stays`() {
        last = LastPlayed.Channel("x:1")
        val result = resumption()
        source.value = book
        load()
        verify(exactly = 0) { wrapper.play(any()) }
        assertTrue(result.get().mediaItems.isEmpty())
    }

    @Test
    fun `the car's own play request waits for the setting`() {
        settings = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        last = LastPlayed.Channel("x:1")
        getIn()
        val result = resumption()
        load()
        verify(exactly = 1) { wrapper.play(news) }
        verify(exactly = 0) { wrapper.play(jazz) }
        assertTrue(result.isDone)
    }

    // ---- next and previous afterwards (parity-t68.58) -----------------------

    @Test
    fun `a station the car starts steps through every channel that is shown`() {
        for (chosen in listOf(
            AppSettings(carResume = CarResume.LAST_PLAYED),
            AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News")),
        )) {
            settings = chosen
            last = LastPlayed.Channel("x:2")
            list.value = emptyList()
            load(); getIn(); car(false)
            assertEquals(listOf(jazz, news), list.value)
            source.value = null
        }
        settings = AppSettings(startupStreamID = "x:1")
        getIn()
        verify(exactly = 1) { wrapper.playStartupStation(jazz, listOf(jazz, news)) }
    }

    @Test
    fun `the list the last station was tapped in stays`() {
        val favorites = listOf(news)
        last = LastPlayed.Channel("x:2")
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        list.value = favorites
        load(); getIn()
        assertEquals(favorites, list.value)

        source.value = null
        resumption()
        assertEquals(favorites, list.value)

        // but not for a station nobody tapped there
        car(false)
        source.value = null
        settings = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        getIn()
        assertEquals(listOf(jazz, news), list.value)
    }

    // ---- the record ---------------------------------------------------------

    @Test
    fun `a book or episode is recorded once it plays, without its login`() {
        scope.launch { service.recordOnDemand() }
        source.value = book
        playState.value = PlaybackState.Buffering
        settle()
        playState.value = PlaybackState.Error("gone")
        settle()
        assertEquals("never heard", emptyList<LastPlayed>(), saved)

        playState.value = PlaybackState.Playing
        settle()
        source.value = book.copy(chapterTitle = "Two")
        settle()
        assertEquals("a new chapter is the same book", listOf<LastPlayed>(LastPlayed.Audiobook("book")), saved)

        source.value = book.copy(libraryItemId = "show", episodeId = "e1")
        settle()
        assertEquals(LastPlayed.PodcastEpisode("show", "e1"), saved.last())
    }

    @Test
    fun `the same album after a book is recorded again`() {
        val album = PlaybackSource.Library(songs, 0)
        scope.launch { service.recordOnDemand() }
        playState.value = PlaybackState.Playing
        for (item in listOf(album, book, album, book)) {
            source.value = item
            settle()
        }
        assertEquals(listOf("LibraryTrack", "Audiobook", "LibraryTrack", "Audiobook"), saved.map { it::class.simpleName })
    }

    private companion object {
        const val AUTO_PACKAGE = "com.google.android.projection.gearhead"
    }
}
