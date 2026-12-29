package com.adagiostream.android.service.player

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Looper
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.TimeShiftStatus.Mode
import com.adagiostream.android.testutil.TestFixtures
import com.adagiostream.android.util.DebugLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowNetwork
import org.videolan.libvlc.MediaPlayer
import java.util.concurrent.CountDownLatch

/** beads_adagio-6ir: pausing, resuming and discarding the time-shift buffer, through the production wrapper. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TimeShiftWrapperTest : FakeVlcTest() {
    private val casting = MutableStateFlow(false)
    private val remoteState = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    private val cast = mockk<CastManager>(relaxed = true) {
        every { isCasting } returns casting
        every { remotePlaybackState } returns remoteState
    }

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast)

    // ---- the log -------------------------------------------------------------

    /** Everything logged while [action] runs. */
    private fun logged(action: () -> Unit): String {
        ShadowLog.clear()
        DebugLogger.isEnabled = true
        try { action() } finally { DebugLogger.isEnabled = false }
        return ShadowLog.getLogs().filter { it.tag.startsWith("Adagio/") }.joinToString("\n") { it.msg }
    }

    @Test
    fun `the log names a station's server, never the rest of its address (hgd)`() {
        val server = live.url.removeSuffix("/live")
        val log = logged { playLive(channel("a", "$server/live/../alice/s3cret/radio.ts")) }
        assertTrue(log, log.contains("url=$server (.ts)"))
        assertFalse(log, log.contains("alice") || log.contains("s3cret"))
    }

    @Test
    fun `the log holds no part of an address that can't be parsed (hgd)`() {
        val log = logged { opens { wrapper.play(channel("a", "http://alice:s3cret/x")) } }
        assertTrue(log, log.contains("giving up: IllegalArgumentException"))
        assertFalse(log, log.contains("alice") || log.contains("s3cret"))
    }

    // ---- cleanup (E3, E7, E8) ----------------------------------------------

    private fun assertDiscardedBy(action: () -> Unit) {
        playLive()
        pauseAndCapture(5)
        assertEquals(1, bufferDirs)
        assertTrue("captures with the screen off", wakeLockHeld)
        assertTrue(wrapper.needsForegroundWhilePaused)
        action()
        await("files deleted") { bufferDirs == 0 }
        assertNull(status)
        assertFalse(wakeLockHeld)
        assertFalse(wrapper.needsForegroundWhilePaused)
        assertEquals("capture disconnected", -1, live.sockets.last().getInputStream().read())
    }

    @Test fun `another channel discards the buffer`() = assertDiscardedBy { wrapper.play(channel("b", live.url + "/b")) }

    @Test fun `a library track discards the buffer`() =
        assertDiscardedBy { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }

    @Test fun `stop discards the buffer`() = assertDiscardedBy { wrapper.stop() }

    @Test fun `the sleep timer's pause discards the buffer`() = assertDiscardedBy { wrapper.pause(buffer = false) }

    @Test
    fun `the idle limit discards the buffer and the next play is live`() {
        assertDiscardedBy { advance(TimeShiftPolicy.IDLE_LIMIT_MS) }
        assertEquals(PlaybackState.Paused, state)
        assertPlayOpensLive()
    }

    /** From Paused: a new connection, i.e. what is on air now. */
    private fun assertPlayOpensLive() {
        val connections = live.sockets.size
        wrapper.resume()
        await("new connection") { live.sockets.size == connections + 1 }
        assertEquals(PlaybackState.Buffering, state)
        assertNull(status)
    }

    // ---- pausing and resuming ------------------------------------------------

    @Test
    fun `a pause holds the player and resumes it, on the one connection`() {
        playLive()
        pauseAndCapture(5)
        assertEquals(1, plays.get())
        val stopsBefore = stops.get()
        resumeBehind()
        await("un-paused") { plays.get() == 2 }
        assertEquals("never stopped or reopened", stopsBefore, stops.get())
        assertEquals(1, live.sockets.size)
        assertEquals(TimeShiftEvent.Resumed(status!!.ms), events.single())
        assertFalse(wakeLockHeld)
        assertFalse(wrapper.needsForegroundWhilePaused)
        assertTrue("the timer runs at once", wrapper.listeningSegmentStartMs.value > 0)
    }

    @Test
    fun `quick pauses add up, and count as live until they reach 2 s`() {
        playLive()
        repeat(3) {
            wrapper.pause()
            assertEquals(0L, wrapper.listeningSegmentStartMs.value)
            advance(600)
            wrapper.resume()
            assertEquals(PlaybackState.Playing, state)
            assertNull(status)
            advance(5_000)
        }
        assertEquals("nothing written to storage", 0, bufferDirs)
        assertTrue(events.isEmpty())
        wrapper.pause()
        advance(600)
        wrapper.resume()
        assertEquals(TimeShiftStatus(Mode.Behind, 2_400), status)
        assertEquals(PlaybackState.CatchingUp, state)
    }

    @Test
    fun `listening time counts what is heard, not the pause`() {
        playLive()
        advance(10_000)
        pauseAndCapture(30)
        assertEquals(10_000L, wrapper.listeningTimeMs.value)
        resumeBehind()
        advance(5_000)
        wrapper.pause()
        assertEquals(15_000L, wrapper.listeningTimeMs.value)
    }

    @Test
    fun `a pause past 120 s reopens the buffer instead of un-pausing`() {
        playLive()
        pauseAndCapture(130)
        assertEquals(TimeShiftStatus(Mode.Paused, 120_000), status)
        opens { wrapper.resume() }
        assertEquals(TimeShiftStatus(Mode.Behind, 120_000), status)
        assertEquals("still the same connection", 1, live.sockets.size)
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.CatchingUp, state)
    }

    @Test
    fun `a player that ends during the pause is reopened on the buffer`() {
        playLive()
        pauseAndCapture(5)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        opens { wrapper.resume() }
        assertEquals(PlaybackState.CatchingUp, state)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `paused before any sound is plain Paused, and play is live`() {
        startLive()
        wrapper.pause()
        assertEquals(PlaybackState.Paused, state)
        advance(5_000)
        assertNull(status)
        assertFalse(wakeLockHeld)
        assertEquals("disconnected", -1, live.sockets.last().getInputStream().read())
        assertPlayOpensLive()
    }

    @Test
    fun `seek to live starts the station afresh`() {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        wrapper.seekToLive()
        assertNull(status)
        advance(2_000) // the debounce
        await("new connection") { live.sockets.size == 2 }
        assertEquals(TimeShiftEvent.JumpedToLive, events.last())
        await("files deleted") { bufferDirs == 0 }
    }

    // ---- drops ---------------------------------------------------------------

    private fun rejoinAfter(endEvent: Int) {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        vlc(endEvent)
        assertEquals(PlaybackState.Buffering, state)
        assertNull(status)
        await("new connection") { live.sockets.size == 2 }
    }

    private fun assertRejoinsLiveAfter(endEvent: Int) {
        rejoinAfter(endEvent)
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertEquals(TimeShiftEvent.BackToLive, events.last())
    }

    @Test fun `the end of the buffer rejoins live`() = assertRejoinsLiveAfter(MediaPlayer.Event.EndReached)

    @Test fun `an error in the buffer rejoins live`() = assertRejoinsLiveAfter(MediaPlayer.Event.EncounteredError)

    @Test
    fun `pausing before the reopened player's Opening event still lets a later drop rejoin live`() {
        playLive()
        pauseAndCapture(130)
        opens { wrapper.resume() }
        wrapper.pause() // libVLC is opening; its events haven't reached Main yet
        vlc(MediaPlayer.Event.Opening)
        advance(2_000)
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.CatchingUp, state)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Buffering, state)
        await("new connection") { live.sockets.size == 2 }
    }

    @Test
    fun `pausing again keeps what is left of a frozen buffer, however long ago it froze`() {
        playLive()
        pauseAndCapture(30)
        live.close()
        await("frozen") { !capturing() } // it retries after 2 s, then gives up
        advance(1_000)
        assertEquals(30_000.0, status!!.ms.toDouble(), 2_000.0)
        advance(5 * 60_000)
        resumeBehind()
        assertEquals("the shown delay is capped", TimeShiftStatus(Mode.Behind, 120_000), status)
        advance(5_000)

        wrapper.pause()
        advance(2_000)
        assertEquals(Mode.Paused, status?.mode)
        assertEquals("5 s of it was heard", 25_000.0, status!!.ms.toDouble(), 2_000.0)
        assertEquals(1, bufferDirs)
    }

    private fun capturing() = Thread.getAllStackTraces().keys.any { it.name == "timeshift-capture" && it.isAlive }

    @Test
    fun `live, a lost station is retried as before, without a toast`() {
        playLive()
        live.sockets.last().close()
        await("retried at once") { advance(100); live.sockets.size == 2 }
        live.sockets.last().close()
        await("given up") { !capturing() }
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Buffering, state)
        await("retry with backoff") { advance(1_000); live.sockets.size == 3 }
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertTrue(events.isEmpty())
    }

    /** The server refuses everything until the retries run out. */
    private fun failUntilError(server: LiveServer) {
        wrapper.play(channel("f", server.url))
        await("error") { server.sockets.forEach { it.close() }; advance(1_000); state is PlaybackState.Error }
    }

    @Test
    fun `a station that failed reconnects when the network is back`() {
        LiveServer().use { server ->
            failUntilError(server)
            val connections = server.sockets.size
            val network = context.getSystemService(ConnectivityManager::class.java)
            shadowOf(network).networkCallbacks.forEach { it.onAvailable(mockk(relaxed = true)) }
            await("new connection") { server.sockets.size == connections + 1 }
            assertEquals(PlaybackState.Buffering, state)
            opens { server.send(mp3Frames(10)) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            assertEquals(PlaybackState.Playing, state)
        }
    }

    @Test
    fun `a station that failed and was paused stays silent when the network is back, until play`() {
        val pauses = listOf<() -> Unit>(
            { context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }, // unplugged
            { wrapper.pause() },
            { wrapper.pause(buffer = false) },
        )
        for (pause in pauses) LiveServer().use { server ->
            failUntilError(server)
            pause()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(PlaybackState.Paused, state)
            val connections = server.sockets.size
            networkChanged()
            advance(10_000)
            Thread.sleep(200)
            assertEquals(connections, server.sockets.size)
            assertEquals(PlaybackState.Paused, state)
            wrapper.resume()
            await("live") { server.sockets.size == connections + 1 }
            wrapper.stop()
        }
    }

    @Test
    fun `a retry that is due can't undo a pause`() {
        playLive()
        air(3)
        vlc(MediaPlayer.Event.EncounteredError) // libVLC gave up, our connection didn't
        assertEquals(PlaybackState.Buffering, state)
        pauseAndCapture(10)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(1, live.sockets.size)
        opens { wrapper.resume() } // that player is dead: un-pausing it would be silence
        assertEquals(PlaybackState.CatchingUp, state)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `an error closes a connection that is still alive`() {
        playLive()
        for (connection in 2..6) { // the retry budget
            vlc(MediaPlayer.Event.EncounteredError)
            await("retry") { advance(1_000); live.sockets.size == connection }
            opens { live.send(mp3Frames(10)) }
            vlc(MediaPlayer.Event.Opening)
            played = 1
        }
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Error(StationConnect.exhaustedMessage(200)), state)
        await("disconnected") { !capturing() }
    }

    private fun assertSilentBeforeDisconnecting(action: () -> Unit) {
        val stuck = CountDownLatch(1)
        mockkConstructor(TimeShiftBuffer::class)
        try {
            every { anyConstructed<TimeShiftBuffer>().awaitDisconnected() } answers { stuck.await() }
            playLive()
            val before = stops.get()
            action()
            await("player stopped") { stops.get() > before }
        } finally {
            stuck.countDown()
            unmockkConstructor(TimeShiftBuffer::class)
        }
    }

    @Test fun `stop doesn't wait for our connection`() = assertSilentBeforeDisconnecting { wrapper.stop() }

    @Test fun `the sleep timer doesn't wait for our connection`() = assertSilentBeforeDisconnecting { wrapper.pause(buffer = false) }

    // ---- choosing the station that is already on (spec section 3) --------------

    /** [station] as another section lists it: M3U gives a repeated stream its own id. */
    private val sameStream = channel("a#2", live.url).copy(group = "other")

    /** Waits out the debounce; [action] must not have reopened anything. */
    private fun assertNotRestarted(action: () -> Unit) {
        val playsBefore = plays.get()
        val stopsBefore = stops.get()
        val before = state
        action()
        assertEquals(before, state)
        advance(2_000)
        assertEquals(before, state)
        assertEquals(playsBefore, plays.get())
        assertEquals(stopsBefore, stops.get())
        assertEquals(1, live.sockets.size)
    }

    private fun assertTapResumes(tapped: Channel) {
        playLive()
        pauseAndCapture(5)
        wrapper.play(tapped)
        assertEquals(PlaybackState.CatchingUp, state)
        await("un-paused") { plays.get() == 2 }
        assertEquals(TimeShiftEvent.Resumed(status!!.ms), events.single())
        advance(2_000)
        assertEquals(1, live.sockets.size)
        assertEquals(1, bufferDirs)
        assertEquals(tapped, wrapper.currentChannel.value)
    }

    @Test fun `tapping the paused station resumes from its saved audio`() = assertTapResumes(station.copy(isFavorite = true))

    @Test fun `tapping the paused stream in another group resumes too`() = assertTapResumes(sameStream)

    @Test
    fun `tapping the station behind live changes nothing but next and previous`() {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        await("un-paused") { plays.get() == 2 }
        val next = channel("n", live.url + "/n")
        assertNotRestarted {
            wrapper.setChannelList(listOf(sameStream, next))
            wrapper.play(sameStream)
        }
        assertNotNull(status)
        wrapper.playNext()
        assertEquals(next, wrapper.currentChannel.value)
    }

    @Test
    fun `tapping the station playing live changes nothing`() {
        playLive()
        assertNotRestarted { wrapper.play(sameStream) }
    }

    @Test
    fun `the same id on another account is another station`() =
        assertDiscardedBy { wrapper.play(station.copy(streamURL = live.url + "/b", accountId = "other")) }

    @Test
    fun `tapping the station with nothing saved, stopped or in error starts it live`() {
        val tap = {
            val connections = live.sockets.size
            wrapper.play(station)
            assertEquals(PlaybackState.Buffering, state)
            advance(2_000)
            await("new connection") { live.sockets.size == connections + 1 }
        }
        playLive()
        wrapper.pause(buffer = false)
        assertEquals(PlaybackState.Paused, state)
        tap()
        wrapper.stop()
        tap()
        LiveServer().use { server ->
            failUntilError(server)
            val connections = server.sockets.size
            wrapper.play(channel("f", server.url))
            await("new connection") { advance(100); server.sockets.size == connections + 1 }
        }
    }

    private val audioFocus get() = shadowOf(context.getSystemService(AudioManager::class.java))

    private fun focusChange(change: Int) {
        audioFocus.lastAudioFocusRequest.listener.onAudioFocusChange(change)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * Playing, then [seconds] into a call or an assistant's answer. Returns once the saved audio is in its files,
     * as [callFor] does: the capture thread writes them with the next audio to arrive (beads_adagio-2rvm).
     */
    private fun interruptFor(seconds: Int) {
        playLive()
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(PlaybackState.Paused, state)
        air(seconds)
        await("saved audio in its files") { bufferDirs == 1 }
    }

    private fun assertResumedFromSavedAudio() {
        assertEquals(PlaybackState.CatchingUp, state)
        await("un-paused") { plays.get() == 2 }
        advance(2_000)
        assertEquals(PlaybackState.CatchingUp, state)
        assertEquals(1, live.sockets.size)
        assertEquals(1, bufferDirs)
    }

    @Test
    fun `tapping the same stream during a call keeps the saved audio, and it resumes after the call`() {
        interruptFor(5)
        audioFocus.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        wrapper.play(sameStream)
        assertEquals(PlaybackState.Paused, state)
        air(2)
        assertEquals(1, bufferDirs)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertResumedFromSavedAudio()
    }

    @Test
    fun `tapping the same stream while an assistant speaks resumes from the saved audio`() {
        interruptFor(5)
        wrapper.play(sameStream)
        assertResumedFromSavedAudio()
    }

    private fun startConnecting() {
        wrapper.play(station)
        await("station connected") { live.sockets.size == 1 }
        assertEquals(PlaybackState.Buffering, state)
    }

    @Test
    fun `a call while the station connects holds it, and it starts live afterwards`() {
        startConnecting()
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(PlaybackState.Paused, state)
        assertTrue("the service stays, to start it", wrapper.needsForegroundWhilePaused)
        advance(60_000)
        assertEquals("silent during the call", 0, plays.get())
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        await("live") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
    }

    @Test
    fun `a play command while the station connects or waits for a retry changes nothing`() {
        startConnecting()
        wrapper.resume() // a headset that has just connected
        opens { live.send(mp3Frames(10)) }
        assertEquals("only the station was opened", 1, plays.get())
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
        vlc(MediaPlayer.Event.EncounteredError)
        wrapper.resume()
        assertEquals(PlaybackState.Buffering, state)
        advance(2_000)
        await("retried") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
        assertEquals(2, plays.get())
    }

    @Test
    fun `a call during the switch to another station holds that one`() {
        playLive()
        val other = channel("b", live.url + "/b")
        wrapper.play(other)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(PlaybackState.Paused, state)
        advance(10_000)
        Thread.sleep(100)
        assertEquals(1, live.sockets.size)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        await("the new station") { live.sockets.size == 2 }
        assertEquals(other, wrapper.currentChannel.value)
    }

    @Test
    fun `a call while the station waits for its next retry holds it`() {
        playLive()
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Buffering, state)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        advance(10_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(1, live.sockets.size)
        assertEquals(1, plays.get())
    }

    @Test
    fun `another app taking over while the station connects leaves it paused, and play is live`() {
        startConnecting()
        focusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(station, wrapper.currentChannel.value)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        advance(10_000)
        assertEquals(0, plays.get())
        wrapper.resume()
        await("live") { live.sockets.size == 2 }
    }

    @Test
    fun `another app taking over while ducked - the volume comes back after the pause, not before`() {
        playLive()
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        await("ducked") { volume == 40 }
        var restoredWhilePlaying = false
        onVolume = { if (it == 100 && vlcPlaying) restoredWhilePlaying = true }
        focusChange(AudioManager.AUDIOFOCUS_LOSS)
        await("full volume") { volume == 100 }
        assertFalse("a blip", restoredWhilePlaying)
        assertEquals(PlaybackState.Paused, state)
    }

    // ---- a choice during a call (beads_adagio-461t) ------------------------------

    private val audio get() = context.getSystemService(AudioManager::class.java)
    private val other = channel("b", live.url + "/b")

    /**
     * Playing, then [seconds] into a call. Only the mode says so: focus is granted all along, as a VoIP app
     * may leave it, so nothing here may rely on a refusal. Returns once the saved audio is in its files: the
     * hold keeps it from [TimeShiftPolicy.MIN_MS] on, and the capture thread writes it with the next audio to
     * arrive, so at least one second must air after that.
     */
    private fun callFor(seconds: Int) {
        require(seconds * 1_000L > TimeShiftPolicy.MIN_MS) { "nothing would be saved in files" }
        playLive()
        audio.mode = AudioManager.MODE_IN_CALL
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        assertEquals(PlaybackState.Paused, state)
        air(seconds)
        await("saved audio in its files") { bufferDirs == 1 }
    }

    private fun endCall() {
        audio.mode = AudioManager.MODE_NORMAL
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        advance(2_000)
    }

    /** Chooses [channel] during the call, past the debounce. */
    private fun chooseInCall(channel: Channel) {
        wrapper.play(channel)
        advance(2_000)
        assertEquals(channel, wrapper.currentChannel.value)
        assertEquals(PlaybackState.Paused, state)
        assertHeld()
    }

    private fun assertHeld() {
        assertEquals(STARTS_AFTER_CALL, wrapper.pausedMessage.value)
        assertEquals(STARTS_AFTER_CALL, radioStatusText(state, status, wrapper.pausedMessage.value))
    }

    private fun assertNothingNewOpened() {
        advance(10_000)
        Thread.sleep(100)
        assertEquals(1, plays.get())
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `another station chosen during a call is selected at once and starts after it, its saved audio kept until then`() {
        callFor(5)
        chooseInCall(other)
        air(3)
        assertNothingNewOpened()
        assertEquals("the saved audio stays", 1, bufferDirs)
        endCall()
        assertNull("not held any more", wrapper.pausedMessage.value)
        await("the new station") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertEquals(other, wrapper.currentChannel.value)
        await("the saved audio goes once it starts") { bufferDirs == 0 }
    }

    @Test
    fun `of several choices during a call only the last starts, once`() {
        callFor(3)
        chooseInCall(other)
        wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0)
        val last = channel("c", live.url + "/c")
        chooseInCall(last)
        assertNothingNewOpened()
        endCall()
        await("the last") { live.sockets.size == 2 }
        advance(10_000)
        Thread.sleep(100)
        assertEquals("once", 2, live.sockets.size)
        assertEquals(last, wrapper.currentChannel.value)
    }

    private fun assertNothingStartsAfter(action: () -> Unit) {
        callFor(3)
        chooseInCall(other)
        action()
        endCall()
        assertNothingNewOpened()
        await("saved audio gone") { bufferDirs == 0 }
    }

    @Test fun `stop during a call after a choice - nothing starts after it`() = assertNothingStartsAfter { wrapper.stop() }

    @Test fun `pause during a call after a choice - nothing starts after it`() = assertNothingStartsAfter { wrapper.pause() }

    @Test
    fun `the interrupted station chosen again during a call resumes from its saved audio after it`() {
        callFor(5)
        chooseInCall(other)
        chooseInCall(station)
        endCall()
        assertResumedFromSavedAudio()
    }

    @Test
    fun `tapping the same stream during a call waits for its end, then resumes from the saved audio once`() {
        callFor(5)
        wrapper.play(sameStream)
        assertEquals(PlaybackState.Paused, state)
        assertHeld()
        air(2)
        assertEquals(1, plays.get())
        endCall()
        assertResumedFromSavedAudio()
    }

    @Test
    fun `a song chosen during a call opens at its place only after it`() {
        callFor(3)
        wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 30_000)
        advance(2_000)
        assertTrue(wrapper.playbackSource.value is PlaybackSource.Library)
        assertEquals(PlaybackState.Paused, state)
        assertHeld()
        assertEquals(30_000, wrapper.currentPositionMs())
        assertEquals("silent during the call", 1, plays.get())
        assertEquals("the saved audio stays", 1, bufferDirs)
        opens { endCall() }
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(30_000, wrapper.currentPositionMs())
        await("the saved audio goes once it starts") { bufferDirs == 0 }
    }

    @Test
    fun `play from a headset, the car or the notification during a call starts nothing, then or after it (u3ey)`() {
        playLive()
        pauseAndCapture(2)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        wrapper.resume() // a headset that has just connected
        wrapper.togglePlayPause()
        assertEquals(PlaybackState.Paused, state)
        assertNull(wrapper.pausedMessage.value)
        endCall()
        advance(10_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(1, plays.get())
    }

    @Test
    fun `headset play on a held choice starts it after the call, once, not during it`() {
        callFor(3)
        chooseInCall(other)
        wrapper.resume()
        assertNothingNewOpened()
        assertHeld()
        endCall()
        await("the choice") { live.sockets.size == 2 }
        advance(10_000)
        Thread.sleep(100)
        assertEquals("once", 2, live.sockets.size)
    }

    @Test
    fun `play in the app on a held choice starts it during the call, and not again after it`() {
        callFor(3)
        chooseInCall(other)
        wrapper.togglePlayPause(fromApp = true)
        await("the choice, now") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
        await("playing") { advance(100); state == PlaybackState.Playing }
        assertNull(wrapper.pausedMessage.value)
        endCall()
        advance(10_000)
        Thread.sleep(100)
        assertEquals("once", 2, live.sockets.size)
        assertEquals(PlaybackState.Playing, state)
    }

    @Test
    fun `play in the app on what a call paused plays it anyway`() {
        callFor(5)
        wrapper.togglePlayPause(fromApp = true)
        assertEquals(PlaybackState.CatchingUp, state)
        await("un-paused") { plays.get() == 2 }
    }

    @Test
    fun `another app taking over a held station during the call - nothing starts after it`() {
        callFor(3)
        chooseInCall(other)
        focusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertNull(wrapper.pausedMessage.value)
        endCall()
        assertNothingNewOpened()
    }

    @Test
    fun `play in the app refused by a carrier call changes nothing - a later choice still waits, keeping the saved audio`() {
        callFor(5)
        audioFocus.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        wrapper.togglePlayPause(fromApp = true)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(1, plays.get())
        chooseInCall(other)
        assertNothingNewOpened()
        assertEquals("the saved audio stays", 1, bufferDirs)
        audioFocus.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        endCall()
        await("the choice") { live.sockets.size == 2 }
        advance(10_000)
        Thread.sleep(100)
        assertEquals("once", 2, live.sockets.size)
        assertEquals(other, wrapper.currentChannel.value)
        await("the saved audio goes once it starts") { bufferDirs == 0 }
    }

    @Test
    fun `another app taking over ends the in-app override - the next choice waits for the call`() {
        callFor(3)
        wrapper.togglePlayPause(fromApp = true)
        await("un-paused") { plays.get() == 2 }
        focusChange(AudioManager.AUDIOFOCUS_LOSS)
        chooseInCall(other)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `a song nobody chose, held at once during a call, says nothing of after it`() {
        callFor(3)
        wrapper.notChosen { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        assertEquals(PlaybackState.Paused, state)
        assertNull(wrapper.pausedMessage.value)
        endCall()
        advance(10_000)
        assertEquals("nothing opened", 1, plays.get())
    }

    @Test
    fun `what nobody chose during a call never waits for its end`() {
        callFor(3)
        wrapper.notChosen { wrapper.play(other) } // a resumption from the lock screen
        advance(2_000)
        assertNull(wrapper.pausedMessage.value)
        endCall()
        assertNothingNewOpened()
    }

    /** From Buffering. */
    private fun assertTapIgnored(connections: Int) {
        assertEquals(PlaybackState.Buffering, state)
        wrapper.play(sameStream)
        assertEquals(PlaybackState.Buffering, state)
        assertEquals("next and previous go from where it was tapped", sameStream, wrapper.currentChannel.value)
        advance(10_000)
        await("the one start") { live.sockets.size == connections }
        Thread.sleep(100)
        assertEquals(connections, live.sockets.size)
        assertEquals(sameStream, wrapper.currentChannel.value)
    }

    @Test
    fun `tapping the station while it is buffering changes nothing`() {
        startConnecting()
        assertTapIgnored(connections = 1)
    }

    @Test
    fun `tapping the station while it waits for its next retry changes nothing`() {
        playLive()
        vlc(MediaPlayer.Event.EncounteredError)
        assertTapIgnored(connections = 2) // the retry itself
    }

    @Test
    fun `tapping the station again during the switch to it changes nothing`() {
        playLive(channel("b", live.url + "/b"))
        wrapper.play(station)
        advance(1_000)
        assertTapIgnored(connections = 2)
    }

    @Test
    fun `the play button pauses a station that is connecting`() {
        startConnecting()
        wrapper.togglePlayPause()
        assertEquals(PlaybackState.Paused, state)
        advance(10_000)
        assertEquals(1, live.sockets.size)
        wrapper.togglePlayPause()
        await("live") { live.sockets.size == 2 }
    }

    @Test
    fun `a pause while rejoining live takes back the message`() {
        rejoinAfter(MediaPlayer.Event.EndReached)
        wrapper.pause()
        assertEquals(PlaybackState.Paused, state)
        opens {
            wrapper.resume()
            await("station connected") { live.sockets.size == 3 }
            live.send(mp3Frames(10))
        }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertFalse(TimeShiftEvent.BackToLive in events)
    }

    // ---- another network (parity-t68.53) ---------------------------------------

    private var networks = 0
    private fun networkChanged() {
        val network = ShadowNetwork.newInstance(1_000 + networks++)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.forEach { it.onAvailable(network) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `another network while live reconnects at once, and the player plays on`() {
        playLive()
        networkChanged()
        await("new connection") { live.sockets.size == 2 } // without any time passing
        assertEquals("the old connection is closed", -1, live.sockets[0].getInputStream().read())
        live.send(mp3Frames(10))
        assertEquals(PlaybackState.Playing, state)
        networkChanged() // within the cooldown
        Thread.sleep(200)
        assertEquals(2, live.sockets.size)
        advance(6_000)
        networkChanged()
        await("and again") { live.sockets.size == 3 }
        assertEquals("one player throughout", 1, plays.get())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `another network while the station connects starts it there`() {
        startConnecting()
        networkChanged()
        await("new connection") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
    }

    @Test
    fun `another network once the connection was given up restarts the station`() {
        playLive()
        live.sockets.last().close()
        await("retried at once") { advance(100); live.sockets.size == 2 }
        live.sockets.last().close()
        await("given up") { !capturing() }
        networkChanged()
        await("new connection") { live.sockets.size == 3 }
        assertEquals(PlaybackState.Buffering, state)
    }

    @Test
    fun `another network leaves a station alone that is paused, behind live or about to switch`() {
        fun unchanged() {
            val connections = live.sockets.size
            networkChanged()
            Thread.sleep(200)
            assertEquals(connections, live.sockets.size)
            advance(6_000)
        }
        playLive()
        pauseAndCapture(5)
        unchanged()
        resumeBehind()
        unchanged()
        wrapper.stop()
        networkChanged()
        assertEquals(PlaybackState.Idle, state)
        wrapper.play(station) // debounced
        unchanged()
    }

    @Test
    fun `on the direct path another network restarts the station`() {
        wrapper.saveAudioWhenPaused = false
        opens { wrapper.play(station) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        opens { networkChanged() }
        assertEquals(PlaybackState.Buffering, state)
    }

    // ---- a player that gives up, or stays silent (parity-t68.53) -----------------

    @Test
    fun `a player that stops by itself behind live goes on where it was, but not again and again`() {
        for (end in listOf(MediaPlayer.Event.EndReached, MediaPlayer.Event.EncounteredError)) {
            val connections = live.sockets.size + 1
            playLive()
            pauseAndCapture(20)
            resumeBehind()
            air(11)
            opens { vlc(end) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            played = 1
            assertEquals(PlaybackState.CatchingUp, state)
            assertEquals(Mode.Behind, status?.mode)
            assertEquals(20_000.0, status!!.ms.toDouble(), 1_500.0)
            assertEquals("the same connection", connections, live.sockets.size)
            air(3)
            vlc(end)
            assertEquals(PlaybackState.Buffering, state)
            await("live") { live.sockets.size == connections + 1 }
            wrapper.stop()
        }
    }

    @Test
    fun `a player that stops by itself while live goes on from our connection`() {
        playLive()
        air(11)
        opens { vlc(MediaPlayer.Event.EncounteredError) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `a reopened player that stays silent rejoins live`() {
        playLive()
        wrapper.pause()
        air(130) // past the window: reopened
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.CatchingUp, state)
        advance(14_000) // 10 s of buffer + 5
        assertEquals(1, live.sockets.size)
        advance(2_000)
        await("live") { live.sockets.size == 2 }
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        await("message") { TimeShiftEvent.BackToLive in events }
    }

    @Test
    fun `a reopened player that is heard stays`() {
        playLive()
        wrapper.pause()
        air(130)
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
        air(20)
        assertEquals(PlaybackState.CatchingUp, state)
        assertEquals(1, live.sockets.size)
    }

    @Test
    fun `tapping the station while casting sends it to the receiver again`() {
        casting.value = true
        wrapper.play(station)
        remoteState.value = PlaybackState.Playing
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlaybackState.Playing, state)
        wrapper.play(sameStream)
        advance(2_000)
        verify(exactly = 1) { cast.loadMedia(station, live.url) }
        verify(exactly = 1) { cast.loadMedia(sameStream, live.url) }
        assertEquals(0, live.sockets.size)
    }

    @Test
    fun `startup play starts live even from saved audio`() = assertDiscardedBy { wrapper.playFromLive(station) }

    // ---- the buffer setting (parity-t68.50) ------------------------------------

    @Test
    fun `changing the buffer never restarts a station, it applies from the next start (parity-t68 62)`() {
        startConnecting()
        assertNotRestarted { wrapper.updateBufferDuration(2) }
        assertEquals(2, wrapper.bufferDurationSeconds)
        opens { live.send(mp3Frames(10)) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
        assertNotRestarted { wrapper.updateBufferDuration(15) }
        assertEquals(15, wrapper.bufferDurationSeconds)
        wrapper.updateBufferDuration(1)
        assertEquals(2, wrapper.bufferDurationSeconds)
        wrapper.updateBufferDuration(16)
        assertEquals(15, wrapper.bufferDurationSeconds)
    }

    @Test
    fun `changing the buffer leaves a paused station and on-demand content alone`() {
        playLive()
        wrapper.pause(buffer = false)
        wrapper.updateBufferDuration(5)
        advance(5_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(1, live.sockets.size)

        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        val stopped = stops.get()
        wrapper.updateBufferDuration(15)
        advance(5_000)
        Thread.sleep(100)
        assertEquals("the track plays on", stopped, stops.get())
        assertEquals(PlaybackState.Playing, state)
    }

    // ---- the direct path -----------------------------------------------------

    private fun assertDirect(channel: Channel) {
        opens { wrapper.playFromLive(channel); advance(2_000) } // past the debounce
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 1
        wrapper.pause()
        assertEquals(PlaybackState.Paused, state)
        advance(5_000)
        assertNull(status)
        assertFalse(wakeLockHeld)
        assertFalse(wrapper.needsForegroundWhilePaused)
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
    }

    @Test
    fun `a stream that isn't http plays directly, with a plain pause`() {
        assertDirect(channel("r", "rtsp://127.0.0.1/x"))
        assertEquals(0, live.sockets.size)
    }

    @Test
    fun `the setting turns it off from the next start`() {
        playLive()
        wrapper.saveAudioWhenPaused = false
        pauseAndCapture(5) // this start was buffered
        resumeBehind()
        assertDirect(channel("b", live.url + "/b"))
        assertEquals("libVLC connects, not we", 1, live.sockets.size)
    }

    @Test
    fun `a station we can't buffer plays directly, and is remembered`() {
        LiveServer("HTTP/1.0 200 OK\r\nContent-Type: audio/ogg\r\n\r\n").use { ogg ->
            opens {
                wrapper.play(channel("o", ogg.url))
                await("asked") { ogg.sockets.size == 1 }
                ogg.send("OggS".toByteArray())
            }
            assertEquals("closed before libVLC opens it", -1, ogg.sockets.last().getInputStream().read())
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            assertDirect(channel("o", ogg.url))
            assertEquals(1, ogg.sockets.size)
        }
    }

    @Test
    fun `a station libVLC gets no sound from is retried directly`() {
        startLive()
        // Past the silent start (1 s buffer + 5 s), short of the 20 s without data that gives up (parity-ijd).
        opens { advance(7_000) }
        assertEquals(PlaybackState.Buffering, state)
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        assertEquals("our connection is gone, and there is no second", 1, live.sockets.size)
        assertEquals(-1, live.sockets.last().getInputStream().read())
    }

    @Test
    fun `unencoded credentials in the URL don't stop the capture`() {
        playLive(channel("x", live.url.removeSuffix("/live") + "/live/me too/p|w^1%/7.mp3"))
        pauseAndCapture(3)
        resumeBehind()
    }

    @Test
    fun `play on a paused station tells so at once, also when it plays on from its buffer`() {
        var plays = 0
        wrapper.onListenerPlay = { plays++ }
        playLive()
        pauseAndCapture(5)
        wrapper.resume()
        assertEquals(PlaybackState.CatchingUp, state)
        assertEquals(1, plays)
        wrapper.resume()
        assertEquals("only after a pause", 1, plays)
        focusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focusChange(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals("not the player by itself", 1, plays)
    }
}
