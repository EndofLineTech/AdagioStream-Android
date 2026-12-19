package com.adagiostream.android.widget

import android.content.Intent
import android.view.KeyEvent
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.AudioPlaybackService
import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * beads_adagio-2np: the widget's play/pause tap must reach the media session even
 * when the app process is dead. Verifies the toggle intent targets
 * [AudioPlaybackService] directly with a play/pause media-button key event —
 * the same path Media3's MediaSessionService.onStartCommand() already handles for
 * headset/Bluetooth buttons — instead of a broadcast nothing listens for.
 */
@RunWith(RobolectricTestRunner::class)
class NowPlayingWidgetProviderTest {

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

    @Test
    fun `nothing playing has no title`() {
        assertEquals(null, widgetTitle(null, null, PlaybackState.Idle))
        assertEquals(null, widgetTitle(null, track, PlaybackState.Idle))
    }
}
