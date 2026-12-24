package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** parity-t68.41: radio next and previous wrap round the list, as on iOS. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChannelSkipTest : FakeVlcTest() {
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns MutableStateFlow(false)
        every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    }

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast)

    private val current get() = wrapper.currentChannel.value?.id

    @Test
    fun `next and previous wrap at the ends of the list`() {
        wrapper.setChannelList(listOf(station, channel("b", live.url + "/b"), channel("c", live.url + "/c")))
        playLive()
        wrapper.playPrevious()
        assertEquals("c", current)
        wrapper.playNext()
        assertEquals("a", current)
        wrapper.playNext()
        assertEquals("b", current)
    }

    @Test
    fun `in a list of one the station plays on without reopening`() {
        wrapper.setChannelList(listOf(station))
        playLive()
        val before = plays.get()
        wrapper.playNext()
        wrapper.playPrevious()
        advance(2_000)
        assertEquals(before, plays.get())
        assertEquals(PlaybackState.Playing, state)
    }

    @Test
    fun `a station that is not in the list stays on`() {
        wrapper.setChannelList(listOf(channel("b", live.url + "/b"), channel("c", live.url + "/c")))
        playLive()
        wrapper.playNext()
        wrapper.playPrevious()
        assertEquals("a", current)
    }

    /** parity-t68.58 */
    @Test
    fun `after Stop, next and previous go on from the last station`() {
        wrapper.setChannelList(listOf(station, channel("b", live.url + "/b"), channel("c", live.url + "/c")))
        playLive()
        wrapper.stop()
        wrapper.playNext()
        assertEquals("b", current)
        wrapper.stop()
        wrapper.playPrevious()
        assertEquals("a", current)
    }

    /** As on iOS: next and previous after a stopped book or album play no station. */
    @Test
    fun `after a book or music is stopped, next and previous do nothing`() {
        val track = PlaybackSource.Library(com.adagiostream.android.testutil.TestFixtures.makeTracks(1), 0)
        val book = PlaybackSource.Audiobook("b", "B", null, null, 400.0, null)
        for (other in listOf<() -> Unit>(
            { wrapper.playLibraryTrack("http://127.0.0.1/t", track, 0) },
            { wrapper.playAudiobookFile("http://127.0.0.1/b", book, 0, 1f) },
        )) {
            wrapper.setChannelList(listOf(station, channel("b", live.url + "/b")))
            playLive()
            other()
            wrapper.stop()
            wrapper.playNext()
            wrapper.playPrevious()
            assertEquals(null, current)
        }
    }

        /** parity-t68.58: their addresses hold the account's login. */
    @Test
    fun `the stations of a deleted account, or all, are forgotten`() {
        val other = channel("b", live.url + "/b").copy(accountId = "keep")
        wrapper.setChannelList(listOf(station.copy(accountId = "gone"), other))
        playLive(station.copy(accountId = "gone"))
        wrapper.stop()
        wrapper.forgetChannels("gone")
        assertEquals(listOf(other), wrapper.channelList.value)
        wrapper.playNext()
        assertEquals(null, current)

        playLive(other)
        wrapper.stop()
        wrapper.forgetChannels(null)
        assertEquals(emptyList<Any>(), wrapper.channelList.value)
        wrapper.setChannelList(listOf(other))
        wrapper.playNext()
        assertEquals(null, current)
    }

    /** parity-t68.14: what waits to start by itself hears of it, though nothing is loaded. */
    @Test
    fun `every pause and stop is told`() {
        val told = mutableListOf<Boolean>()
        wrapper.onHalt = { told += it }
        wrapper.pause()
        wrapper.stop()
        context.sendBroadcast(android.content.Intent(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        advance(0)
        assertEquals(listOf(false, false, true), told)
    }

    @Test
    fun `the startup station does not replace a book that is being opened`() {
        wrapper.isOpeningBook = { true }
        wrapper.playStartupStation(station, listOf(station))
        assertEquals(null, current)
    }

    /** parity-t68.14: a book the listener chose still opens, see AudiobookPlaybackCoordinator. */
    @Test
    fun `a start by itself is not the listener's choice, a tap and Stop are`() {
        val track = PlaybackSource.Library(com.adagiostream.android.testutil.TestFixtures.makeTracks(1), 0)
        wrapper.playStartupStation(station, listOf(station))
        wrapper.notChosen { wrapper.play(channel("b", live.url + "/b")) }
        wrapper.notChosen { wrapper.playLibraryTrack("http://127.0.0.1/t", track, 0) }
        assertEquals(0, wrapper.listenerChoices)
        wrapper.play(station)
        assertEquals(1, wrapper.listenerChoices)
        wrapper.stop()
        assertEquals(2, wrapper.listenerChoices)
    }

    @Test
    fun `audio focus is asked for, and refused during a call`() {
        val focus = org.robolectric.Shadows.shadowOf(context.getSystemService(android.media.AudioManager::class.java))
        focus.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertEquals(false, wrapper.requestFocus())
        focus.setNextFocusRequestResponse(android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        assertEquals(true, wrapper.requestFocus())
        wrapper.abandonFocus()
        assertEquals(focus.lastAudioFocusRequest.audioFocusRequest, focus.lastAbandonedAudioFocusRequest)
    }

    /** What a headset or the car sends: the session has no item then. */
    @Test
    fun `after Stop, the session's next reaches the player`() {
        wrapper.setChannelList(listOf(station, channel("b", live.url + "/b")))
        playLive()
        val session = VLCSessionPlayer(wrapper)
        wrapper.stop()
        advance(0)
        session.seekToNext()
        advance(0)
        assertEquals("b", current)
        wrapper.stop()
        advance(0)
        session.seekToPreviousMediaItem()
        advance(0)
        assertEquals("a", current)
    }

    @Test
    fun `next never puts radio over a book`() {
        wrapper.setChannelList(listOf(station, channel("b", live.url + "/b")))
        playLive()
        wrapper.playAudiobookFile("http://127.0.0.1/b", PlaybackSource.Audiobook("b", "B", null, null, 400.0, null), 0, 1f)
        wrapper.playNext()
        assertEquals(null, current)
    }
}
