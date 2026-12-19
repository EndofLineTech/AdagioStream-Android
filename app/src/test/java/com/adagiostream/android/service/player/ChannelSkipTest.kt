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
