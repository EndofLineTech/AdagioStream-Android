package com.adagiostream.android.service.player

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.videolan.libvlc.Media
import org.videolan.libvlc.interfaces.IMedia
import kotlinx.coroutines.flow.MutableStateFlow
import com.adagiostream.android.model.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.videolan.libvlc.MediaPlayer

/** beads_adagio-ang7 (parity-6kw): the title a station sends in its stream, through the production wrapper, as iOS. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StreamTitleWrapperTest : FakeVlcTest() {
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns MutableStateFlow(false)
        every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    }
    private val icy = LiveServer("HTTP/1.0 200 OK\r\nContent-Type: audio/mpeg\r\nicy-metaint: 1000\r\n\r\n")
    private val icyStation = channel("icy", icy.url)

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast)

    override fun tearDown() {
        super.tearDown()
        icy.close()
    }

    private val shown get() = wrapper.streamTitle.value

    /** 1000 bytes of audio, then a title block (or an empty one). */
    private fun send(title: String? = null) {
        val meta = title?.let { "StreamTitle='$it';".toByteArray() }?.let { byteArrayOf(((it.size + 15) / 16).toByte()) + it.copyOf((it.size + 15) / 16 * 16) }
        icy.send(mp3Frames(10).copyOf(1_000) + (meta ?: byteArrayOf(0)))
    }

    private fun playIcy(title: String) {
        opens {
            wrapper.play(icyStation)
            advance(2_000)
            await("station connected") { icy.sockets.size == 1 }
            send(title)
        }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
    }

    @Test
    fun `the title shows while live and goes the moment another station is chosen`() {
        playIcy("A - One")
        await("title") { shown == StreamTitle("One", "A") }
        send("B - Two")
        await("next song") { shown == StreamTitle("Two", "B") }
        wrapper.play(channel("b", live.url))
        assertNull("never the last station's song on the next", shown)
    }

    @Test
    fun `stop clears it`() {
        playIcy("A - One")
        await("title") { shown != null }
        wrapper.stop()
        assertNull(shown)
    }

    @Test
    fun `behind live it is cleared and not followed, as iOS`() {
        playIcy("A - One")
        await("title") { shown != null }
        wrapper.pause()
        send("B - Two")
        repeat(4) { send(); advance(1_000); Thread.sleep(10) }
        assertEquals("paused, the song heard last stays", StreamTitle("One", "A"), shown)
        await("saved") { (status?.ms ?: 0) >= 2_000 || run { advance(1_000); false } }
        resumeBehind()
        assertNull(shown)
        send("C - Three")
        repeat(3) { advance(100); Thread.sleep(20) }
        assertNull("what is on air isn't what is heard", shown)
    }

    // beads_adagio-oivk (parity-2lq part 2): Icecast sends a title only when the song changes.
    @Test
    fun `back to live shows the last title the capture saw until a new one comes`() {
        playIcy("A - One")
        await("title") { shown != null }
        wrapper.pause()
        send("B - Two")
        repeat(4) { send(); advance(1_000); Thread.sleep(10) }
        await("saved") { (status?.ms ?: 0) >= 2_000 || run { advance(1_000); false } }
        resumeBehind()
        assertNull(shown)
        opens {
            wrapper.seekToLive()
            advance(2_000)
            await("reconnected") { icy.sockets.size == 2 }
            send()
        }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(StreamTitle("Two", "B"), shown)
        send("C - Three")
        await("next song") { shown == StreamTitle("Three", "C") }
    }

    @Test
    fun `resuming a short pause shows the song that started meanwhile`() {
        playIcy("A - One")
        await("title") { shown != null }
        wrapper.pause()
        send("B - Two")
        repeat(3) { advance(100); Thread.sleep(20) }
        wrapper.resume()
        assertEquals(PlaybackState.Playing, state)
        assertEquals(StreamTitle("Two", "B"), shown)
    }

    @Test
    fun `another station playing never shows the last one's title`() {
        playIcy("A - One")
        await("title") { shown != null }
        startLive(channel("b", live.url))
        assertNull(shown)
    }

    @Test
    fun `on the direct path a title from the last station during a zap never shows on the next`() {
        mockkConstructor(Media::class)
        try {
            var metaListener: IMedia.EventListener? = null
            every { anyConstructed<Media>().setEventListener(any<IMedia.EventListener>()) } answers { metaListener = firstArg() }
            every { anyConstructed<Media>().getMeta(IMedia.Meta.NowPlaying) } returns "A - One"
            wrapper.saveAudioWhenPaused = false
            opens { wrapper.play(station) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            wrapper.play(channel("b", "http://127.0.0.1:1/b"))
            // The debounce: A's medium still plays, and its song comes in.
            val metaChanged = IMedia.Event::class.java.getDeclaredConstructor(Int::class.java).apply { isAccessible = true }
                .newInstance(IMedia.Event.MetaChanged)
            metaListener!!.onEvent(metaChanged)
            advance(0)
            assertNull("A's song while B is chosen", shown)
            opens { advance(2_000) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            assertNull("never A's song on B", shown)
        } finally {
            unmockkConstructor(Media::class)
        }
    }

    @Test
    fun `a blank title sent during a short pause shows no song on resume`() {
        playIcy("A - One")
        await("title") { shown != null }
        wrapper.pause()
        send("")
        repeat(3) { advance(100); Thread.sleep(20) }
        wrapper.resume()
        assertEquals(PlaybackState.Playing, state)
        assertNull(shown)
    }
}
