package com.adagiostream.android.service.player

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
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
import java.time.Duration
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** parity-t68.14: what plays when Android Auto reconnects, on the real service with the real car check. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class CarResumeTest {
    class CarProvider : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor =
            if (fails) throw SecurityException("unreadable") else MatrixCursor(arrayOf("CarConnectionState")).apply { addRow(arrayOf<Any>(state)) }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0
        companion object { @Volatile var state = 0; @Volatile var fails = false }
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
    private val custom = TestFixtures.makeChannel(id = "c:1", name = "Mine", group = "Mine")
    private var customChannels = emptyList<Channel>()
    private var hasFocus = true
    private val loadedAccounts = MutableStateFlow<List<Account>>(emptyList())
    private var firstLoad = CompletableDeferred<Unit>()
    private val retrying = MutableStateFlow(false)
    private val saved = mutableListOf<LastPlayed>()
    private val book = PlaybackSource.Audiobook("book", "Book", null, null, 400.0, "http://h/cover?token=secret")

    private var isUnasked = false
    /** What the player took for the listener's choice. */
    private val choices = mutableListOf<String>()
    private val list = MutableStateFlow<List<Channel>>(emptyList())
    private val wrapper = TestFixtures.vlcWrapper(playbackState = playState, channelList = list, playbackSource = source) {
        every { setChannelList(any()) } answers { list.value = firstArg() }
        every { notChosen(any()) } answers { isUnasked = true; firstArg<() -> Unit>()(); isUnasked = false }
        every { play(any()) } answers { if (!isUnasked) choices += firstArg<Channel>().id; source.value = PlaybackSource.Radio(firstArg()) }
        every { playStartupStation(any(), any()) } answers { if (source.value == null) source.value = PlaybackSource.Radio(firstArg()) }
        every { requestFocus() } answers { hasFocus }
        every { stop() } answers { source.value = null; playState.value = PlaybackState.Idle }
    }
    private val music = mockk<MusicPlaybackCoordinator>(relaxed = true) {
        every { nowPlayingAlbumTitle } returns MutableStateFlow("Album")
        every { playAlbum(any(), any(), any(), any(), any()) } answers {
            if (!isUnasked) choices += "music"
            source.value = PlaybackSource.Library(firstArg(), secondArg())
        }
    }
    private val books = mockk<AudiobookPlaybackCoordinator>(relaxed = true) {
        every { isOpening } returns false
        every { isHolding } returns false
        coEvery { resumeUnasked(any(), any(), any()) } answers { source.value = book.copy(episodeId = thirdArg()); true }
    }
    private val persistence = mockk<PersistenceService>(relaxed = true) {
        coEvery { loadSettings() } answers { this@CarResumeTest.settings }
        coEvery { loadLastPlayed() } answers { last }
        coEvery { saveLastPlayed(capture(saved)) } returns Unit
    }
    private val manager = mockk<AccountManager>(relaxed = true) {
        every { channelId(any()) } answers { firstArg() } // fgnl: no migration here
        every { channels } returns loadedChannels
        every { accountsRetrying } returns retrying
        every { allChannels } answers { loadedChannels.value + customChannels }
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
    private val connection = CarConnection(RuntimeEnvironment.getApplication()).apply { io = Dispatchers.Unconfined }
    private val service = Robolectric.buildService(AudioPlaybackService::class.java).get().apply {
        carConnection = connection
        vlcPlayerWrapper = wrapper
        musicPlaybackCoordinator = music
        audiobookPlaybackCoordinator = books
        audiobookPlaybackLauncher = mockk() // only for what is tapped
        podcastPlaybackLauncher = mockk()
        accountManager = manager
        persistenceService = persistence
        espnScoreService = mockk { every { gamesByChannel } returns MutableStateFlow(emptyMap()) }
        customPlaylistManager = mockk {
            every { playlists } returns MutableStateFlow(emptyList())
            every { isLoaded } returns MutableStateFlow(true)
        }
        navidromeApiFactory = mockk { every { create(any(), any(), any()) } returns mockk(relaxed = true) }
    }
    private val callback = service.LibraryCallback()
    private val scope = CoroutineScope(Dispatchers.Main)

    @Before
    fun setUp() {
        CarProvider.state = 0
        CarProvider.fails = false
        Robolectric.buildContentProvider(CarProvider::class.java).create("androidx.car.app.connection")
        connection.attach(service::onCarChecked)
    }

    @After
    fun tearDown() = scope.cancel()

    /** Main doesn't run while this waits, so an answer is there already, or never comes. */
    private fun <T> Future<T>.now(): T = get(1, TimeUnit.SECONDS)

    /** Everything here runs on Main, so this is all that can happen until something changes. */
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    private fun load() {
        loadedAccounts.value = listOf(navidrome, abs)
        loadedChannels.value = listOf(jazz, news, hidden)
        firstLoad.complete(Unit)
        settle()
    }

    // Trusted, as the app, Bluetooth and System UI are on a phone: a refused one would pass these tests for nothing.
    private fun controller(pkg: String): MediaSession.ControllerInfo =
        mockk(relaxed = true) { every { packageName } returns pkg; every { isTrusted } returns true }

    private fun session(pkg: String): MediaSession =
        mockk(relaxed = true) { every { isAutoCompanionController(any()) } returns (pkg == AUTO_PACKAGE) }

    private fun connect(pkg: String) {
        callback.onConnect(session(pkg), controller(pkg))
        settle()
    }

    private fun car(connected: Boolean) {
        CarProvider.state = if (connected) 2 else 0
        tellOfCarChange()
    }

    private fun tellOfCarChange() {
        RuntimeEnvironment.getApplication().sendBroadcast(Intent("androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"))
        settle()
    }

    private fun getIn() { connect(AUTO_PACKAGE); car(true) }

    private fun resumption(
        pkg: String = "com.android.systemui",
        from: MediaSession.ControllerInfo = controller(pkg),
        isForPlayback: Boolean = true,
    ) = callback.onPlaybackResumption(session(pkg), from, isForPlayback).also { settle() }

    private fun refuseForeground() = shadowOf(service).setThrowInStartForeground(IllegalStateException("not allowed"))

    private fun assertNothingPlayed(what: String = "") {
        verify(exactly = 0) { wrapper.play(any()) }
        verify(exactly = 0) { wrapper.playStartupStation(any(), any()) }
        verify(exactly = 0) { music.playAlbum(any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { books.resumeUnasked(any(), any(), any()) }
        assertEquals(what, null, source.value)
    }

    // ---- the decision -------------------------------------------------------

    @Test
    fun `only an unblocked attempt with a setting and a target plays`() {
        val bools = listOf(false, true)
        for (setting in CarResume.entries) for (target in bools) for (loaded in bools) for (call in bools) {
            for (startup in bools) {
                val expected = (setting != CarResume.OFF || startup) && target && !loaded && !call
                assertEquals(
                    "$setting startup=$startup target=$target loaded=$loaded call=$call",
                    expected,
                    shouldResumeInCar(setting, startup, target, loaded, call),
                )
            }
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
        coVerify(exactly = 1) { books.resumeUnasked(abs, "book", null) }

        car(false)
        source.value = null
        last = LastPlayed.PodcastEpisode("show", "e1")
        getIn()
        coVerify(exactly = 1) { books.resumeUnasked(abs, "show", "e1") }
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
        coVerify(exactly = 0) { books.resumeUnasked(any(), any(), any()) }
        verify { wrapper.playStartupStation(jazz, any()) }
    }

    // ---- the startup station: the car's only, once, cancellable, never a crash (beads_adagio-4he5) ----

    @Test
    fun `the startup station plays in the car with the setting off`() {
        settings = AppSettings(startupStreamID = "x:1")
        load(); getIn()
        verify(exactly = 1) { wrapper.playStartupStation(jazz, any()) }
    }

    @Test
    fun `only the car starts the startup station, once per connection`() {
        settings = AppSettings(startupStreamID = "x:1")
        val others = listOf(
            "com.adagiostream.android", "com.android.systemui", "com.google.android.wearable.app",
            "com.google.android.apps.maps", "com.waze", "com.android.bluetooth", "com.google.android.googlequicksearchbox",
        )
        load()
        others.forEach(::connect)
        assertNothingPlayed("no car")
        car(true) // the phone is in a car, but there another app is on
        others.forEach(::connect)
        assertNothingPlayed("not opened in the car")
        connect(AUTO_PACKAGE)
        verify(exactly = 1) { wrapper.playStartupStation(jazz, any()) }

        source.value = null // the user stops it
        others.forEach(::connect)
        connect(AUTO_PACKAGE)
        verify(exactly = 1) { wrapper.playStartupStation(any(), any()) }
    }

    @Test
    fun `a pause or stop ends the startup station's wait`() {
        settings = AppSettings(startupStreamID = "x:1")
        getIn()
        service.onPlayerHalted(outputGone = false)
        load()
        assertNothingPlayed()
    }

    @Test
    fun `a startup station that fails to start doesn't crash the app`() {
        settings = AppSettings(startupStreamID = "x:1")
        every { wrapper.playStartupStation(any(), any()) } throws IllegalStateException("no player")
        // Where a coroutine's uncaught exception goes: on a phone, that ends the app.
        val crashes = mutableListOf<Throwable>()
        val thread = Thread.currentThread()
        val before = thread.uncaughtExceptionHandler
        thread.setUncaughtExceptionHandler { _, e -> crashes += e }
        try {
            load(); getIn()
        } finally {
            thread.uncaughtExceptionHandler = before
        }
        assertEquals(emptyList<Throwable>(), crashes)
        assertEquals(null, source.value)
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
            // Error: waits for the signal to return. Paused: also after the sleep timer (parity-t68.68).
            for (s in listOf(PlaybackState.Playing, PlaybackState.Paused, PlaybackState.Buffering, PlaybackState.Error("lost"))) {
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
    fun `what the car or a play request starts is not the listener's choice`() {
        val station = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        val lastPlayed = AppSettings(carResume = CarResume.LAST_PLAYED)
        load()
        for ((setting, entry) in listOf(
            station to null,
            lastPlayed to LastPlayed.Channel("x:1"),
            lastPlayed to LastPlayed.LibraryTrack(songs, 1),
        )) {
            settings = setting
            last = entry
            getIn()
            assertTrue("$entry", source.value != null)
            car(false)
            source.value = null
            resumption(AUTO_PACKAGE)
            assertTrue("$entry", source.value != null)
            source.value = null
        }
        assertEquals(emptyList<String>(), choices)
    }

    @Test
    fun `play with a book held by a pause opens that, not the last played`() {
        last = LastPlayed.Channel("x:1")
        every { books.isOpening } returns true
        every { books.isHolding } returns true
        load()
        assertTrue(resumption().now().mediaItems.isEmpty())
        assertNothingPlayed()
        verify(exactly = 1) { wrapper.resume() }
    }

    @Test
    fun `nothing starts during a call`() {
        last = LastPlayed.Channel("x:1")
        val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        load()
        for (s in listOf(AppSettings(carResume = CarResume.LAST_PLAYED), AppSettings(startupStreamID = "x:2"))) {
            settings = s
            for (mode in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION)) {
                audio.mode = mode
                getIn(); car(false)
                assertNothingPlayed("$s mode $mode")
            }
        }
    }

    @Test
    fun `a lock-screen or headset play during a VoIP call starts nothing, then or after it (461t)`() {
        val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        load()
        for (entry in listOf(LastPlayed.Channel("x:1"), LastPlayed.LibraryTrack(songs, 1, 42_000, "Album"))) {
            last = entry
            audio.mode = AudioManager.MODE_IN_COMMUNICATION // focus stays granted
            assertTrue("$entry", resumption().now().mediaItems.isEmpty())
            audio.mode = AudioManager.MODE_NORMAL
            settle()
            assertNothingPlayed("$entry")
        }
    }

    @Test
    fun `what the user starts while the record's accounts load stays`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Audiobook("book")
        getIn()
        assertNothingPlayed("before the accounts are there")
        source.value = PlaybackSource.Radio(news)
        load()
        coVerify(exactly = 0) { books.resumeUnasked(any(), any(), any()) }
    }

    // ---- a down account holds up only its own channels (beads_adagio-6xcy) ----

    /** The healthy account's channels are out; the other account's retry is still to come. */
    private fun loadHealthyOnly() {
        loadedAccounts.value = listOf(navidrome, abs)
        retrying.value = true
        loadedChannels.value = listOf(jazz)
        settle()
    }

    @Test
    fun `a station of a healthy account resumes while another account is retried`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        loadHealthyOnly(); getIn()
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    @Test
    fun `a station of the retried account resumes once its retry loads`() {
        for (mode in listOf(CarResume.LAST_PLAYED, CarResume.SPECIFIC_STATION)) {
            settings = AppSettings(carResume = mode, carResumeStation = CarResumeStation("x:2", "News"))
            last = LastPlayed.Channel("x:2")
            loadedChannels.value = emptyList()
            loadHealthyOnly(); getIn()
            assertEquals("$mode: before the retry", null, source.value)
            loadedChannels.value = listOf(jazz, news)
            retrying.value = false
            settle()
            assertEquals("$mode", PlaybackSource.Radio(news), source.value)
            car(false)
            source.value = null
        }
        verify(exactly = 2) { wrapper.play(news) }
    }

    @Test
    fun `a startup station of the retried account waits for it`() {
        settings = AppSettings(startupStreamID = "x:2")
        loadHealthyOnly(); getIn()
        verify(exactly = 0) { wrapper.playStartupStation(any(), any()) }
        loadedChannels.value = listOf(jazz, news)
        retrying.value = false
        settle()
        verify(exactly = 1) { wrapper.playStartupStation(news, any()) }
    }

    // ---- bounded: start soon or not at all (beads_adagio-wkco) ---------------

    @Test
    fun `a book or music does not wait for the channels`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        loadedAccounts.value = listOf(navidrome, abs) // the IPTV provider never answers
        last = LastPlayed.Audiobook("book")
        getIn()
        coVerify(exactly = 1) { books.resumeUnasked(abs, "book", null) }

        car(false)
        source.value = null
        last = LastPlayed.LibraryTrack(songs, 1, 42_000, "Album")
        getIn()
        verify(exactly = 1) { music.playAlbum(songs, 1, any(), "Album", 42_000) }
    }

    @Test
    fun `a car resume that can't find its target in 20 seconds plays nothing later`() {
        for ((name, setting) in listOf(
            "last played" to AppSettings(carResume = CarResume.LAST_PLAYED),
            "specific" to AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News")),
            "startup, setting off" to AppSettings(startupStreamID = "x:1"),
            "startup over a book" to AppSettings(startupStreamID = "x:1", carResume = CarResume.LAST_PLAYED),
        )) {
            settings = setting
            last = if (name == "startup over a book") LastPlayed.Audiobook("book") else LastPlayed.Channel("x:1")
            loadedChannels.value = emptyList()
            firstLoad = CompletableDeferred()
            getIn()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(19))
            assertNothingPlayed(name)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
            load()
            assertNothingPlayed(name)
            car(false)
        }
    }

    @Test
    fun `a hidden startup station is no startup station`() {
        settings = AppSettings(startupStreamID = hidden.id)
        last = LastPlayed.Channel("x:2")
        load(); getIn(); car(false)
        assertNothingPlayed("setting off")

        settings = AppSettings(startupStreamID = hidden.id, carResume = CarResume.LAST_PLAYED)
        getIn()
        verify(exactly = 1) { wrapper.play(news) }
        verify(exactly = 0) { wrapper.playStartupStation(any(), any()) }
        car(false)
        source.value = null
        assertEquals("the car's play", "x:2", resumption(AUTO_PACKAGE).now().mediaItems.single().mediaId)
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

        car(false); car(true) // now another app is on there
        verify(exactly = 1) { wrapper.play(any()) }
        connect(AUTO_PACKAGE)
        verify(exactly = 2) { wrapper.play(jazz) }
    }

    @Test
    fun `a service started again in the same drive does not try again, in the next one it does`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        load(); getIn()
        source.value = null
        connection.detach()
        connection.attach(service::onCarChecked)
        connect(AUTO_PACKAGE)
        verify(exactly = 1) { wrapper.play(any()) }

        // Android tells a process without a service only when it is needed again: that the car was left, and entered.
        connection.detach()
        connection.attach(service::onCarChecked)
        connect(AUTO_PACKAGE)
        verify(exactly = 1) { wrapper.play(any()) }
        repeat(2) { tellOfCarChange() }
        verify(exactly = 2) { wrapper.play(jazz) }
    }

    @Test
    fun `leaving the car while the channels load plays nothing`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        getIn(); car(false); load()
        assertNothingPlayed()
    }

    @Test
    fun `nothing starts by itself when the car connection can't be read`() {
        settings = AppSettings(startupStreamID = "x:1", carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:2")
        CarProvider.fails = true // parity-t68.24: the safe side
        load(); getIn()
        assertNothingPlayed()
    }

    // ---- parity-t68.25: leaving the car stops everything, as on iOS ---------

    @Test
    fun `leaving the car stops radio, music, a book and an episode, paused or not`() {
        load()
        for (item in listOf(PlaybackSource.Radio(news), PlaybackSource.Library(songs, 0), book, book.copy(episodeId = "e1"))) {
            for (s in listOf(PlaybackState.Playing, PlaybackState.Paused)) {
                getIn()
                source.value = item
                playState.value = s
                car(false)
                assertEquals("$item $s", null, source.value)
            }
        }
    }

    @Test
    fun `leaving the car saves a book's place before it stops`() {
        val order = mutableListOf<String>()
        every { books.stop() } answers { order += "place saved" }
        every { wrapper.stop() } answers { order += "stopped" }
        load(); getIn()
        source.value = book
        playState.value = PlaybackState.Playing
        car(false)
        assertEquals(listOf("place saved", "stopped"), order)
    }

    @Test
    fun `leaving the car saves the song's place before it stops`() {
        val order = mutableListOf<String>()
        every { wrapper.currentPositionMs() } answers { order += "place read"; 42_000L }
        every { wrapper.stop() } answers { order += "stopped" }
        load(); getIn()
        source.value = PlaybackSource.Library(songs, 1)
        playState.value = PlaybackState.Playing
        car(false)
        assertEquals(listOf("place read", "stopped"), order)
        coVerify(exactly = 1) { persistence.saveLastPlayedPosition(1, 42_000L) }
    }

    @Test
    fun `a car status that can't be read mid-drive stops nothing`() {
        load(); getIn()
        source.value = PlaybackSource.Radio(news)
        playState.value = PlaybackState.Playing
        CarProvider.fails = true
        tellOfCarChange()
        assertEquals(PlaybackSource.Radio(news), source.value)
        verify(exactly = 0) { wrapper.stop() }
    }

    @Test
    fun `a new service after the car was left unseen stops nothing the user started`() {
        load(); getIn()
        connection.detach() // the service ends while paused in the car
        CarProvider.state = 0 // left, but Android holds the news until a service runs
        source.value = PlaybackSource.Radio(news) // started at home, from the widget
        playState.value = PlaybackState.Playing
        connection.attach(service::onCarChecked)
        settle()
        assertEquals(PlaybackSource.Radio(news), source.value)
        verify(exactly = 0) { wrapper.stop() }
    }

    @Test
    fun `back in the car after leaving it, the setting decides again`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        load(); getIn()
        car(false)
        assertEquals(null, source.value)
        getIn()
        verify(exactly = 2) { wrapper.play(jazz) }
    }

    // ---- resume when asked to play with nothing loaded (beads_adagio-qz9) ---

    @Test
    fun `play after the app was closed resumes a book once its account is loaded`() {
        last = LastPlayed.Audiobook("book")
        val result = resumption()
        coVerify(exactly = 0) { books.resumeUnasked(any(), any(), any()) }
        loadedAccounts.value = listOf(abs) // the channels may take much longer
        settle()
        coVerify(exactly = 1) { books.resumeUnasked(abs, "book", null) }
        assertEquals(1, result.now().mediaItems.size)
    }

    @Test
    fun `play after the app was closed resumes an episode, and a channel once it is loaded`() {
        last = LastPlayed.PodcastEpisode("show", "e1")
        loadedAccounts.value = listOf(abs)
        resumption()
        coVerify(exactly = 1) { books.resumeUnasked(abs, "show", "e1") }

        source.value = null
        last = LastPlayed.Channel("x:1")
        val result = resumption()
        load()
        verify(exactly = 1) { wrapper.play(jazz) }
        assertEquals("x:1", result.now().mediaItems.single().mediaId)
    }

    @Test
    fun `a book that can't be opened, or fails, still answers`() {
        last = LastPlayed.Audiobook("book")
        loadedAccounts.value = listOf(abs)
        coEvery { books.resumeUnasked(any(), any(), any()) } returns false
        assertTrue(resumption().now().mediaItems.isEmpty())
        coEvery { books.resumeUnasked(any(), any(), any()) } throws IllegalStateException()
        assertTrue(resumption().now().mediaItems.isEmpty())
    }

    @Test
    fun `what the user starts while a resume waits for the channels stays`() {
        last = LastPlayed.Channel("x:1")
        val result = resumption()
        source.value = book
        load()
        verify(exactly = 0) { wrapper.play(any()) }
        assertTrue(result.now().mediaItems.isEmpty())
    }

    @Test
    fun `the car's own play request waits for the setting`() {
        settings = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        last = LastPlayed.Channel("x:1")
        getIn()
        val result = resumption(AUTO_PACKAGE)
        load()
        verify(exactly = 1) { wrapper.play(news) }
        verify(exactly = 0) { wrapper.play(jazz) }
        assertTrue(result.isDone)
    }

    @Test
    fun `the car's play request starts the startup station, else the setting's, else the last played`() {
        last = LastPlayed.Channel("x:1")
        load()
        val station = CarResumeStation("x:2", "News")
        val specific = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = station)
        for ((chosen, expected) in listOf(
            AppSettings(startupStreamID = "x:2") to news,
            specific.copy(startupStreamID = "x:1") to jazz,
            specific to news,
            specific.copy(carResumeStation = CarResumeStation("gone", "Old")) to jazz,
            AppSettings(carResume = CarResume.LAST_PLAYED, startupStreamID = "gone") to jazz,
            AppSettings() to jazz,
        )) {
            settings = chosen
            // Neither opened nor connected as far as we know: Play can be first.
            assertEquals("$chosen", expected.id, resumption(AUTO_PACKAGE).now().mediaItems.single().mediaId)
            assertEquals("$chosen", PlaybackSource.Radio(expected), source.value)
            source.value = null
            resumption()
            assertEquals("not the car", PlaybackSource.Radio(jazz), source.value)
            source.value = null
        }
    }

    @Test
    fun `play in the car after a call that blocked the resume starts the setting's station`() {
        settings = AppSettings(carResume = CarResume.SPECIFIC_STATION, carResumeStation = CarResumeStation("x:2", "News"))
        last = LastPlayed.Channel("x:1")
        val audio = RuntimeEnvironment.getApplication().getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_CALL
        load(); getIn()
        assertNothingPlayed()
        audio.mode = AudioManager.MODE_NORMAL
        resumption(AUTO_PACKAGE)
        assertEquals(PlaybackSource.Radio(news), source.value)
    }

    // ---- the phone never starts by itself (beads_adagio-wkco) ---------------

    /** After a reboot System UI asks only what to show, with a media button receiver. */
    @Test
    fun `a resumption that is only for the metadata starts nothing`() {
        load()
        for (entry in listOf(LastPlayed.Channel("x:1"), LastPlayed.Audiobook("book"), LastPlayed.LibraryTrack(songs, 0))) {
            last = entry
            assertTrue("$entry", resumption(isForPlayback = false).now().mediaItems.isEmpty())
            settings = AppSettings(carResume = CarResume.LAST_PLAYED, startupStreamID = "x:1")
            car(true)
            assertTrue("$entry", resumption(AUTO_PACKAGE, isForPlayback = false).now().mediaItems.isEmpty())
            car(false)
            settings = AppSettings()
        }
        assertNothingPlayed()
        verify(exactly = 0) { wrapper.resume() }
    }

    @Test
    fun `the notification put up for a play goes when nothing is found to play`() {
        service.onStartCommand(null, 0, 1)
        assertTrue(shadowOf(service).lastForegroundNotification != null)
        load()
        assertTrue(resumption().now().mediaItems.isEmpty())
        assertTrue(shadowOf(service).isForegroundStopped)
    }

        // ---- a play request that is no longer wanted ----------------------------

    @Test
    fun `a waiting play request gives up when the listener does, or after 20 seconds`() {
        last = LastPlayed.Channel("x:1")
        car(true)
        val car = controller(AUTO_PACKAGE)
        for ((what, giveUp) in mapOf<String, () -> Unit>(
            "left the car" to { car(false) },
            "disconnected" to { callback.onDisconnected(session(AUTO_PACKAGE), car) },
            "paused or stopped" to { service.onPlayerHalted(outputGone = false) },
            "waited too long" to { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20)) },
        )) {
            loadedChannels.value = emptyList()
            val result = resumption(AUTO_PACKAGE, car)
            callback.onDisconnected(session(AUTO_PACKAGE), controller("com.android.bluetooth"))
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(if (what == "waited too long") 0 else 19))
            assertEquals(what, false, result.isDone)
            giveUp()
            settle()
            assertTrue(what, result.now().mediaItems.isEmpty())
            loadedChannels.value = listOf(jazz)
            settle()
            assertNothingPlayed(what)
        }
    }

    @Test
    fun `a pause ends the car's waiting resume, losing Bluetooth to the car doesn't`() {
        settings = AppSettings(carResume = CarResume.LAST_PLAYED)
        last = LastPlayed.Channel("x:1")
        getIn()
        service.onPlayerHalted(outputGone = true)
        load()
        verify(exactly = 1) { wrapper.play(jazz) }

        car(false)
        source.value = null
        loadedChannels.value = emptyList()
        firstLoad = CompletableDeferred()
        getIn()
        service.onPlayerHalted(outputGone = false)
        load()
        verify(exactly = 1) { wrapper.play(any()) }
    }

    /** Media3 plays after any answer, so an empty one could un-pause what was paused meanwhile. */
    @Test
    fun `a request that gave up plays nothing, the next play does`() {
        last = LastPlayed.Channel("x:1")
        val player = VLCSessionPlayer(wrapper)
        service.sessionPlayer = player
        val session = MediaLibrarySession.Builder(service, player, callback).build()
        val future = MediaController.Builder(RuntimeEnvironment.getApplication(), session.token).buildAsync()
        settle()
        val controller = future.now()
        controller.play()
        settle()
        service.onPlayerHalted(outputGone = false)
        settle()
        verify(exactly = 0) { wrapper.resume() }

        source.value = book
        settle()
        controller.play()
        settle()
        verify(exactly = 1) { wrapper.resume() }
        session.release()
    }

    @Test
    fun `a play request leaves a book that is being opened alone`() {
        last = LastPlayed.Channel("x:1")
        every { books.isOpening } returns true
        load()
        assertTrue(resumption().now().mediaItems.isEmpty())
        assertNothingPlayed()
    }

    // ---- in the background --------------------------------------------------

    @Test
    fun `without audio focus nothing is loaded, and the next play tries again`() {
        hasFocus = false
        load()
        for (entry in listOf(LastPlayed.Channel("x:1"), LastPlayed.Audiobook("book"), LastPlayed.LibraryTrack(songs, 0))) {
            last = entry
            assertTrue("$entry", resumption().now().mediaItems.isEmpty())
            settings = AppSettings(carResume = CarResume.LAST_PLAYED)
            getIn(); car(false)
            settings = AppSettings(startupStreamID = "x:1")
            connect("com.android.bluetooth")
            settings = AppSettings()
            assertNothingPlayed("$entry")
        }
        assertTrue("no notification stays", shadowOf(service).isForegroundStopped)
        hasFocus = true
        last = LastPlayed.Channel("x:1")
        resumption()
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    @Test
    fun `without a notification it starts only where the car has the controls`() {
        refuseForeground()
        last = LastPlayed.Channel("x:1")
        load()
        assertTrue(resumption().now().mediaItems.isEmpty())
        settings = AppSettings(startupStreamID = "x:1")
        connect("com.android.bluetooth")
        assertNothingPlayed()
        settings = AppSettings()
        car(true)
        resumption()
        verify(exactly = 1) { wrapper.play(jazz) }
    }

    // ---- what it finds ------------------------------------------------------

    @Test
    fun `a custom playlist's station resumes too, without the providers' channels`() {
        customChannels = listOf(custom)
        last = LastPlayed.Channel(custom.id)
        resumption()
        verify(exactly = 1) { wrapper.play(custom) }
    }

    @Test
    fun `a book resumes on its own account, and not on another once that is gone`() {
        val second = abs.copy(id = "b2", name = "More books")
        loadedAccounts.value = listOf(abs, second)
        for (entry in listOf(LastPlayed.Audiobook("book", "b2"), LastPlayed.PodcastEpisode("show", "e1", "b2"))) {
            last = entry
            resumption()
            source.value = null
        }
        coVerify(exactly = 1) { books.resumeUnasked(second, "book", null) }
        coVerify(exactly = 1) { books.resumeUnasked(second, "show", "e1") }

        loadedAccounts.value = listOf(abs)
        assertTrue(resumption().now().mediaItems.isEmpty())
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

        source.value = book.copy(libraryItemId = "show", episodeId = "e1", accountId = "b2")
        settle()
        assertEquals(LastPlayed.PodcastEpisode("show", "e1", "b2"), saved.last())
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
