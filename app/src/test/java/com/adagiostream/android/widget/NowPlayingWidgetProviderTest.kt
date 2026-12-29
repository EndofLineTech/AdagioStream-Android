package com.adagiostream.android.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.R
import com.adagiostream.android.model.CustomPlaylist
import com.adagiostream.android.model.CustomPlaylistEntry
import com.adagiostream.android.model.CustomPlaylistGroup
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.player.AudioPlaybackService
import com.adagiostream.android.service.player.PlaybackContract
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.testutil.MainDispatcherRule
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.IOException

/**
 * beads_adagio-2np: the widget's play/pause tap must reach the media session even
 * when the app process is dead. Verifies the toggle intent targets
 * [AudioPlaybackService] directly with a play/pause media-button key event —
 * the same path Media3's MediaSessionService.onStartCommand() already handles for
 * headset/Bluetooth buttons — instead of a broadcast nothing listens for.
 */
@RunWith(RobolectricTestRunner::class)
class NowPlayingWidgetProviderTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    /** Unit tests run as debug, which rethrows (zxbu); [block] runs as a release build, which doesn't. */
    private inline fun asRelease(block: () -> Unit) {
        NowPlayingWidgetProvider.rethrow = false
        try { block() } finally { NowPlayingWidgetProvider.rethrow = BuildConfig.DEBUG }
    }

    @Test
    fun `toggle intent targets AudioPlaybackService with media button action`() {
        val context = RuntimeEnvironment.getApplication()
        val intent = NowPlayingWidgetProvider.buildToggleIntent(context)

        assertEquals(Intent.ACTION_MEDIA_BUTTON, intent.action)
        assertEquals(AudioPlaybackService::class.java.name, intent.component?.className)
    }

    @Test
    fun `toggle intent carries a play-pause key event`() {
        val context = RuntimeEnvironment.getApplication()
        val intent = NowPlayingWidgetProvider.buildToggleIntent(context)

        val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, keyEvent?.keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, keyEvent?.action)
    }

    // beads_adagio-ayw
    @Test
    fun `the widget button says what it does`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(NowPlayingWidgetProvider::class.java, R.layout.widget_now_playing)
        fun button() = shadowOf(manager).getViewFor(id).findViewById<View>(R.id.widget_play_pause)

        NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "Playing", isPlaying = true)
        assertEquals("Pause", button().contentDescription)
        NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "Paused", isPlaying = false)
        assertEquals("Play", button().contentDescription)
    }

    // beads_adagio-sb7a: a tap while a station connects pauses, so the widget shows and says Pause, as the app does.
    @Test
    fun `the widget button matches the app's in every state`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(NowPlayingWidgetProvider::class.java, R.layout.widget_now_playing)
        fun said() = shadowOf(manager).getViewFor(id).findViewById<View>(R.id.widget_play_pause).contentDescription
        val states = listOf(
            PlaybackState.Buffering, PlaybackState.Playing, PlaybackState.CatchingUp,
            PlaybackState.Paused, PlaybackState.Idle, PlaybackState.Error("e"),
        )
        for (state in states) {
            NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "", state)
            assertEquals("$state", if (PlaybackContract.buttonPauses(state)) "Pause" else "Play", said())
        }
        NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "Buffering...", PlaybackState.Buffering)
        assertEquals("Pause", said())
    }

    // parity-t68.33; iOS widget spec section 2: track, chapter or episode title in place of the channel name.
    private val track = PlaybackSource.Library(TestFixtures.makeTracks(2), 1)
    private val book = PlaybackSource.Audiobook("b", "Dune", "Herbert", "Chapter 1", 3600.0, "http://h/cover?token=SECRET")

    @Test
    fun `the widget names the track, chapter or episode`() {
        for (state in listOf(PlaybackState.Playing, PlaybackState.Paused, PlaybackState.Buffering, PlaybackState.Error("e"))) {
            assertEquals(track.currentTrack.title, widgetTitle(null, track, state))
            assertEquals("Chapter 1", widgetTitle(null, book, state))
            assertEquals("Dune", widgetTitle(null, book.copy(chapterTitle = null), state))
        }
    }

    @Test
    fun `the widget names the channel, also while it takes over from music`() {
        val channel = TestFixtures.makeChannel(name = "Jazz FM")
        assertEquals("Jazz FM", widgetTitle(channel, PlaybackSource.Radio(channel), PlaybackState.Playing))
        assertEquals("Jazz FM", widgetTitle(channel, track, PlaybackState.Buffering))
    }

    // beads_adagio-uhoy: the widget keeps no old entry name that held its login once the playlists are renamed.
    @Test
    fun `loading playlists renames the widget's channel when it was a renamed entry's old name`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(NowPlayingWidgetProvider::class.java, R.layout.widget_now_playing)
        fun shown() = shadowOf(manager).getViewFor(id).findViewById<TextView>(R.id.widget_channel_name).text.toString()
        val prefs = context.getSharedPreferences("widget_prefs", Context.MODE_PRIVATE)
        fun load(widgetName: String) {
            NowPlayingWidgetProvider.updateWidget(context, widgetName, "Paused", isPlaying = false)
            CustomPlaylistManager(persistence(), context)
        }

        load("user:pass@example.com")
        assertEquals("example.com", prefs.getString("channel_name", null))
        assertEquals("example.com", shown())
        assertEquals("Paused", prefs.getString("status", null))

        load("Kitchen Radio")
        assertEquals("Kitchen Radio", shown())
    }

    @Test
    fun `the widget is renamed even when the renamed playlists can't be saved, so the next load can try again`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        NowPlayingWidgetProvider.updateWidget(context, "user:pass@example.com", "Paused", isPlaying = false)
        CustomPlaylistManager(persistence(saveFails = true), context)
        assertEquals("example.com", context.getSharedPreferences("widget_prefs", Context.MODE_PRIVATE).getString("channel_name", null))
    }

    // beads_adagio-km0z: AppWidgetManager can throw (the system shutting down, say); the playlists still load and save.
    @Test
    fun `a widget that throws neither crashes the load nor stops the renamed playlists`() = runTest {
        asRelease {
            for (failure in listOf(IllegalStateException("shutting down"), SecurityException("no"))) {
                val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                    override fun getSystemService(name: String): Any? =
                        if (name == Context.APPWIDGET_SERVICE) throw failure else super.getSystemService(name)
                }
                NowPlayingWidgetProvider.updateWidget(context, "user:pass@example.com", "Paused", isPlaying = false)
                val persistence = persistence()
                val manager = CustomPlaylistManager(persistence, context)

                val renamed = manager.playlists.value[0].groups[0].entries[0].name
                assertEquals("example.com", renamed)
                assertEquals(null, manager.loadError.value)
                coVerify(exactly = 1) { persistence.saveCustomPlaylists(match { it[0].groups[0].entries[0].name == "example.com" }) }
                assertEquals("example.com", context.getSharedPreferences("widget_prefs", Context.MODE_PRIVATE).getString("channel_name", null))
            }
        }
    }

    // zxbu: the widget's prefs not taking the new name leaves the old names in the file, so the next read renames again.
    @Test
    fun `a widget name that could not be stored is renamed at the next read`() = runTest {
        val app = RuntimeEnvironment.getApplication()
        var commitFails = true
        // Its commit fails while [commitFails]; then it stores the name, as a working one does.
        val context = object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                return object : SharedPreferences by real {
                    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by real.edit() {
                        var put: Pair<String, String?>? = null
                        override fun putString(key: String, value: String?) = apply { put = key to value }
                        override fun commit() = !commitFails && real.edit().putString(put!!.first, put!!.second).commit()
                    }
                }
            }
        }
        NowPlayingWidgetProvider.updateWidget(app, "user:pass@example.com", "Paused", isPlaying = false)
        val persistence = persistence(saved = true)
        CustomPlaylistManager(persistence, context)
        val prefs = app.getSharedPreferences("widget_prefs", Context.MODE_PRIVATE)
        assertEquals("user:pass@example.com", prefs.getString("channel_name", null))

        commitFails = false
        CustomPlaylistManager(persistence, context)
        assertEquals("example.com", prefs.getString("channel_name", null))
    }

    // zxbu: the system's widget broadcast can start the process; a manager that throws there is no crash.
    @Test
    fun `onUpdate with a manager that throws does not crash`() {
        val manager = mockk<AppWidgetManager> {
            every { updateAppWidget(any<IntArray>(), any()) } throws IllegalStateException("shutting down")
        }
        asRelease { NowPlayingWidgetProvider().onUpdate(RuntimeEnvironment.getApplication(), manager, intArrayOf(1)) }
    }

    // zxbu: a debug build (unit tests run as one) rethrows, so a bug in building the widget's views still shows.
    @Test
    fun `a debug build rethrows a widget failure`() {
        assertEquals(true, BuildConfig.DEBUG)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getPackageName(): String = throw IllegalStateException("bug")
        }
        assertThrows(IllegalStateException::class.java) {
            NowPlayingWidgetProvider().onUpdate(context, mockk(relaxed = true), intArrayOf(1))
        }
        assertThrows(IllegalStateException::class.java) {
            NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "Playing", isPlaying = true)
        }
    }

    /** [saved]: a load returns what was last saved, as the real store does. */
    private fun persistence(saveFails: Boolean = false, saved: Boolean = false) = mockk<PersistenceService> {
        val entry = CustomPlaylistEntry(name = "user:pass@example.com", streamURL = "http://user:pass@example.com/1.ts")
        var stored = listOf(CustomPlaylist(name = "Mine", groups = listOf(CustomPlaylistGroup(name = "G", entries = listOf(entry)))))
        coEvery { loadCustomPlaylistsResult() } answers { Result.success(stored) }
        coEvery { saveCustomPlaylists(any()) } answers { if (saveFails) throw IOException("full"); if (saved) stored = firstArg() }
        coEvery { pendingOldFavorites() } returns emptyList()
    }

    @Test
    fun `nothing playing has no title`() {
        assertEquals(null, widgetTitle(null, null, PlaybackState.Idle))
        assertEquals(null, widgetTitle(null, track, PlaybackState.Idle))
    }

    // parity-t68.26, iOS widget spec Q1
    @Test
    fun `the widget shows the station's logo, never the song's cover on the radio`() {
        val channel = TestFixtures.makeChannel(name = "Jazz FM").copy(logoURL = "http://bob:pw@logos/1.png")
        assertEquals("http://bob:pw@logos/1.png", widgetArtworkUrl(channel, PlaybackSource.Radio(channel), PlaybackState.Playing, "http://song"))
        assertEquals("http://bob:pw@logos/1.png", widgetArtworkUrl(channel, track, PlaybackState.Buffering, "http://song"))
        assertNull(widgetArtworkUrl(channel.copy(logoURL = null), PlaybackSource.Radio(channel), PlaybackState.Playing, "http://song"))
    }

    @Test
    fun `the widget shows the book's, episode's or song's cover`() {
        for (state in listOf(PlaybackState.Playing, PlaybackState.Paused, PlaybackState.Buffering, PlaybackState.Error("e"))) {
            assertEquals(book.coverUrl, widgetArtworkUrl(null, book, state, "http://song"))
            assertEquals("http://song", widgetArtworkUrl(null, track, state, "http://song"))
        }
    }

    @Test
    fun `nothing playing shows the app icon`() {
        assertNull(widgetArtworkUrl(null, null, PlaybackState.Idle, "http://song"))
        assertNull(widgetArtworkUrl(null, track, PlaybackState.Idle, "http://song"))
        assertNull(widgetArtworkUrl(null, book, PlaybackState.Idle, null))
    }

    @Test
    fun `the widget shows the loaded picture, and the app icon without one`() {
        val context = RuntimeEnvironment.getApplication()
        val manager = AppWidgetManager.getInstance(context)
        val id = shadowOf(manager).createWidget(NowPlayingWidgetProvider::class.java, R.layout.widget_now_playing)
        fun shown() = shadowOf(manager).getViewFor(id).findViewById<ImageView>(R.id.widget_artwork).drawable
        val logo = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        try {
            NowPlayingWidgetProvider.updateArtwork(context, logo)
            assertSame(logo, (shown() as BitmapDrawable).bitmap)
            NowPlayingWidgetProvider.updateWidget(context, "Jazz FM", "Paused", isPlaying = false)
            assertSame("a text update keeps the picture", logo, (shown() as BitmapDrawable).bitmap)
        } finally {
            NowPlayingWidgetProvider.updateArtwork(context, null)
        }
        assertNotNull(shown())
        assert((shown() as? BitmapDrawable)?.bitmap !== logo)
    }

    @Test
    fun `a picture larger than the widget is scaled down, keeping its shape`() {
        val big = scaledDown(Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888), 192)
        assertEquals(192, big.width)
        assertEquals(96, big.height)
        val small = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888)
        assertSame(small, scaledDown(small, 192))
    }

    // parity-t68.26: the collector the playback service runs.
    private class ArtworkRun {
        val url = MutableStateFlow<String?>(null)
        val playing = MutableStateFlow(false)
        val loads = mutableListOf<Pair<String, CompletableDeferred<Bitmap?>>>()
        val shown = mutableListOf<Bitmap?>()
        suspend fun start() = widgetArtworkUpdates(
            url, playing,
            load = { u -> CompletableDeferred<Bitmap?>().also { loads += u to it }.await() },
            show = { shown += it },
        )
    }
    private fun bitmap() = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    @Test
    fun `the app icon shows at once, then the loaded picture`() = runTest {
        val run = ArtworkRun()
        val job = launch { run.start() }
        runCurrent()
        run.shown.clear()
        run.url.value = "http://logo/1"; runCurrent()
        assertEquals("the icon, before the picture has loaded", listOf<Bitmap?>(null), run.shown)
        val logo = bitmap()
        run.loads.single { it.first == "http://logo/1" }.second.complete(logo); runCurrent()
        assertSame(logo, run.shown.last())
        job.cancel()
    }

    @Test
    fun `a late picture for an old source is ignored`() = runTest {
        val run = ArtworkRun()
        val job = launch { run.start() }
        runCurrent()
        run.url.value = "http://logo/1"; runCurrent()
        val old = run.loads.last().second
        run.url.value = "http://logo/2"; runCurrent()
        old.complete(bitmap()); runCurrent()
        assertEquals(null, run.shown.last())
        job.cancel()
    }

    @Test
    fun `the same address is not loaded again`() = runTest {
        val run = ArtworkRun()
        val job = launch { run.start() }
        runCurrent()
        run.url.value = "http://logo/1"; runCurrent()
        run.loads.last().second.complete(bitmap()); runCurrent()
        run.url.value = "http://logo/1"; run.playing.value = true; runCurrent()
        run.playing.value = false; runCurrent(); run.playing.value = true; runCurrent()
        assertEquals(1, run.loads.size)
        job.cancel()
    }

    @Test
    fun `a failed load is tried again, once, when playback next starts`() = runTest {
        val run = ArtworkRun()
        val job = launch { run.start() }
        runCurrent()
        run.url.value = "http://logo/1"; runCurrent()
        run.loads.last().second.complete(null); runCurrent()
        assertEquals(1, run.loads.size)
        run.playing.value = true; runCurrent()
        assertEquals(2, run.loads.size)
        run.playing.value = true; runCurrent() // still playing: no new event, no new load
        assertEquals(2, run.loads.size)
        val logo = bitmap()
        run.loads.last().second.complete(logo); runCurrent()
        assertSame(logo, run.shown.last())
        run.playing.value = false; runCurrent(); run.playing.value = true; runCurrent()
        assertEquals("loaded: nothing to retry", 2, run.loads.size)
        job.cancel()
    }
}
