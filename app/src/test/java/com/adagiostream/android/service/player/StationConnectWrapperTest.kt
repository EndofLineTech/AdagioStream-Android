package com.adagiostream.android.service.player

import android.app.Application
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.util.DebugLogger
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.videolan.libvlc.MediaPlayer

/** parity-ijd: a station that won't connect, through the production wrapper. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StationConnectWrapperTest : FakeVlcTest() {
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns MutableStateFlow(false)
        every { remotePlaybackState } returns MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    }

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast)

    private val checks = mutableListOf<String>()

    private fun answer(status: Int?) {
        wrapper.probeServer = { url -> checks += url; status }
    }

    @Test
    fun `a station whose server refuses the login stops at once with the credentials message`() {
        LiveServer("HTTP/1.0 403 Forbidden\r\n\r\n").use { server ->
            wrapper.probeServer = { url -> StationConnect.headStatus(OkHttpClient(), url, "t") }
            wrapper.play(channel("f", server.url))
            await("error") { state is PlaybackState.Error }
            assertEquals(PlaybackState.Error("Authentication failed — check your provider credentials."), state)
            assertEquals("libVLC never asked", 0, plays.get())
            assertEquals("the stream, then the check", 2, server.sockets.size)
        }
    }

    @Test
    fun `a server that never answers is asked every 2 s, and given up after 45 s`() {
        playLive()
        answer(null)
        vlc(MediaPlayer.Event.EncounteredError)
        advance(44_000)
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(23, checks.size)
        advance(2_000)
        assertEquals(PlaybackState.Error("Unable to connect — check your network connection."), state)
        assertEquals(listOf(station.streamURL), checks.distinct())
    }

    @Test
    fun `a server that answers but sends nothing is tried 5 times, then the reply's message`() {
        answer(404)
        playLive()
        for (connection in 2..6) {
            vlc(MediaPlayer.Event.EncounteredError)
            await("retry $connection") { advance(1_000); live.sockets.size == connection }
            opens { live.send(mp3Frames(10)) }
            vlc(MediaPlayer.Event.Opening)
            played = 1 // heard: not a silent start
        }
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Error("Stream not found — the channel may have been removed by the provider."), state)
    }

    @Test
    fun `the retries wait 1, 2, 4, 8 and 8 s`() {
        playLive()
        for (wait in listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L)) {
            vlc(MediaPlayer.Event.EncounteredError)
            val connections = live.sockets.size
            advance(wait - 100)
            Thread.sleep(100)
            assertEquals("not before $wait ms", connections, live.sockets.size)
            advance(100)
            await("retried after $wait ms") { live.sockets.size == connections + 1 }
            opens { live.send(mp3Frames(10)) }
            vlc(MediaPlayer.Event.Opening)
            played = 1 // heard: not a silent start
        }
    }

    @Test
    fun `stop, pause or another station cancels the check and the retry at once`() {
        val leave = listOf<() -> Unit>(
            { wrapper.stop() },
            { wrapper.pause() },
            { wrapper.play(channel("b", "http://127.0.0.1:9/b")) },
        )
        for (left in leave) {
            playLive()
            answer(null)
            vlc(MediaPlayer.Event.EncounteredError) // checking the server
            left()
            val asked = checks.size
            val connections = live.sockets.size
            advance(60_000)
            Thread.sleep(100)
            assertEquals("no check after leaving", asked, checks.count { it == station.streamURL })
            assertEquals("no station after leaving", connections, live.sockets.size)

            wrapper.stop()
            playLive()
            answer(200)
            vlc(MediaPlayer.Event.EncounteredError) // waiting 1 s to connect again
            left()
            advance(60_000)
            Thread.sleep(100)
            assertEquals("no station after leaving", connections + 1, live.sockets.size)
            wrapper.stop()
            checks.clear()
        }
    }

    @Test
    fun `a station that sends nothing for 20 s is tried once more with a 3 s buffer, then given up`() {
        ShadowLog.clear()
        DebugLogger.isEnabled = true
        try {
            wrapper.play(station)
            await("station connected") { live.sockets.size == 1 }
            advance(19_000)
            assertEquals(PlaybackState.Buffering, state)
            advance(1_500)
            await("tried again") { live.sockets.size == 2 }
            assertTrue(ShadowLog.getLogs().any { "retrying with a 3 s buffer" in it.msg })
            advance(20_500)
            assertEquals(
                PlaybackState.Error("Unable to connect — no data received after multiple attempts. Check your network or provider status."),
                state,
            )
            assertEquals(2, live.sockets.size)
        } finally {
            DebugLogger.isEnabled = false
        }
    }

    @Test
    fun `after playing steadily, a later 20 s without data gets its extra try again`() {
        ShadowLog.clear()
        DebugLogger.isEnabled = true
        try {
            wrapper.play(station)
            await("station connected") { live.sockets.size == 1 }
            advance(20_500)
            await("tried with 3 s") { live.sockets.size == 2 }
            opens { live.send(mp3Frames(10)) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            played = 1
            advance(31_000) // steady
            assertEquals(PlaybackState.Playing, state)
            vlc(MediaPlayer.Event.EncounteredError)
            await("reconnected") { advance(500); live.sockets.size == 3 }
            ShadowLog.clear()
            advance(20_500)
            await("tried again") { live.sockets.size == 4 }
            assertTrue(ShadowLog.getLogs().any { "retrying with a 3 s buffer" in it.msg })
            assertEquals(PlaybackState.Buffering, state)
        } finally {
            DebugLogger.isEnabled = false
        }
    }

    @Test
    fun `a station that sends data is not given up after 20 s`() {
        playLive()
        advance(30_000)
        assertEquals(PlaybackState.Playing, state)
        assertEquals(1, live.sockets.size)
    }
}
