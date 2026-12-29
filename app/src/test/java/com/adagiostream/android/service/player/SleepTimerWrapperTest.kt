package com.adagiostream.android.service.player

import android.app.Application
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.SleepTimer.Countdown
import com.adagiostream.android.service.player.SleepTimer.EndOfChapter
import com.adagiostream.android.service.player.SleepTimer.EndOfEpisode
import com.adagiostream.android.service.player.SleepTimer.EndOfTrack
import com.adagiostream.android.service.player.SleepTimer.Off
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.shadows.ShadowSystemClock
import org.videolan.libvlc.MediaPlayer
import java.time.Duration

/** beads_adagio-g9y: the sleep timer on every source, through the production wrapper. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SleepTimerWrapperTest : FakeVlcTest() {
    private val casting = MutableStateFlow(false)
    private val remote = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    private val castVolumes = mutableListOf<Double>()
    private val cast = spyk(CastManager(context)) {
        every { isCasting } returns casting
        every { remotePlaybackState } returns remote
        every { pause() } answers { remote.value = PlaybackState.Paused }
        every { pauseOnFirstStatus() } answers { remote.value = PlaybackState.Paused } // see CastResumePauseTest
        every { stop() } answers { remote.value = PlaybackState.Idle }
        every { setStreamVolume(any()) } answers { castVolumes += firstArg<Double>() }
    }

    override fun createWrapper() = VLCPlayerWrapper(context, 1, cast)

    private val timer get() = wrapper.sleepTimer.value
    private val tracks = TestFixtures.makeTracks(2)
    private val library = PlaybackSource.Library(tracks, 0)
    private val book = PlaybackSource.Audiobook(
        "book", "Book", null, null, 400.0, null, fileStartSeconds = 100.0, fileEndSeconds = 250.0,
    )
    private val episode = PlaybackSource.Audiobook("show", "Episode", null, null, 400.0, null, episodeId = "e1")
    private var ended = 0

    /** Opens an on-demand [source] and plays it. */
    private fun playItem(source: PlaybackSource, startMs: Long = 0) {
        wrapper.onLibraryTrackEnded = { ended++ }
        wrapper.onAudiobookFileEnded = { ended++ }
        opens {
            if (source is PlaybackSource.Audiobook) wrapper.playAudiobookFile("http://127.0.0.1/b", source, startMs, 1f)
            else wrapper.playLibraryTrack("http://127.0.0.1/t", source as PlaybackSource.Library, startMs)
        }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100 // long enough for any [time] a test sets to be believed
        assertEquals(PlaybackState.Playing, state)
    }

    /** Lets [ms] pass with audio coming out. */
    private fun hear(ms: Long) = repeat((ms / 100).toInt()) { played++; advance(100) }

    /** A five-minute timer with [leftMs] to go. */
    private fun countdownWith(leftMs: Long) {
        wrapper.setSleepTimer(Countdown(5))
        hear(300_000 - leftMs)
        assertEquals(leftMs.toDouble(), (timer as Countdown).remainingMs.toDouble(), 300.0)
    }

    private fun fire() {
        countdownWith(1_000)
        hear(1_500)
        assertEquals(Off, timer)
    }

    private fun assertVolume(what: String, expected: Int, tolerance: Int = 0) =
        await("$what: $expected, is $volume") { volume in expected - tolerance..expected + tolerance }

    // ---- firing --------------------------------------------------------------

    @Test
    fun `radio fades, pauses without saving audio, and plays live again at full volume`() {
        playLive()
        countdownWith(5_000)
        assertVolume("fading", 50, 4)
        hear(5_500)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(Off, timer)
        advance(1_000)
        assertVolume("restored", 100)
        advance(10_000)
        assertNull("nothing saved", status)
        assertEquals(0, bufferDirs)
        assertEquals("disconnected", -1, live.sockets.last().getInputStream().read())
        wrapper.resume()
        await("live, on a new connection") { live.sockets.size == 2 }
        assertEquals(PlaybackState.Buffering, state)
    }

    @Test
    fun `radio behind live goes live after a fire too`() {
        playLive()
        pauseAndCapture(5)
        resumeBehind()
        fire()
        assertEquals(PlaybackState.Paused, state)
        assertNull(status)
        await("buffer deleted") { bufferDirs == 0 }
    }

    @Test
    fun `on-demand content pauses where it is, and play goes on from there`() {
        for (source in listOf(library, book, episode)) {
            playItem(source)
            time = 42_000
            fire()
            await("paused") { !vlcPlaying }
            vlc(MediaPlayer.Event.Paused)
            assertEquals(PlaybackState.Paused, state)
            advance(1_000)
            assertVolume("restored", 100)
            assertEquals(42_000L, wrapper.currentPositionMs())
            val before = plays.get()
            wrapper.resume()
            await("playing") { plays.get() > before }
        }
        assertEquals(0, ended)
    }

    @Test
    fun `by morning the stream is re-opened where it was, not skipped`() {
        playItem(library)
        time = 42_000
        fire()
        vlc(MediaPlayer.Event.Paused)
        advance(8 * 3_600_000L)
        vlc(MediaPlayer.Event.EndReached) // the server hung up
        assertEquals(PlaybackState.Paused, state)
        assertEquals(0, ended)
        Thread.sleep(1_100) // the buffer time, on the wall clock
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(42_000L, wrapper.currentPositionMs())
    }

    @Test
    fun `a pause command after the fire keeps the place`() {
        playItem(library)
        time = 42_000
        fire()
        vlc(MediaPlayer.Event.Paused)
        wrapper.pause() // the earbuds come out
        vlc(MediaPlayer.Event.EndReached) // the server hung up
        Thread.sleep(1_100) // the buffer time, on the wall clock
        opens { wrapper.resume() }
        assertEquals("re-opened", PlaybackState.Buffering, state)
        assertEquals(42_000L, wrapper.currentPositionMs())
    }

    @Test
    fun `the startup station starts only when nothing is loaded`() {
        val startup = channel("startup", live.url + "/s")
        val loaded = mapOf<String, () -> Unit>(
            "paused track" to { playItem(library); wrapper.pause(); vlc(MediaPlayer.Event.Paused) },
            "book after a fire" to { playItem(book); fire(); vlc(MediaPlayer.Event.Paused) },
            "paused radio" to { playLive(); pauseAndCapture(5) },
            "playing radio" to { playLive() },
        )
        for ((name, load) in loaded) {
            load()
            val source = wrapper.playbackSource.value
            val before = state
            wrapper.playStartupStation(startup, listOf(startup))
            advance(2_000)
            assertEquals(name, source, wrapper.playbackSource.value)
            assertEquals(name, before, state)
            wrapper.stop()
        }
        wrapper.playStartupStation(startup, listOf(startup))
        assertEquals(startup, wrapper.currentChannel.value)
    }

    @Test
    fun `the end of the item beating the pause does not start the next one`() {
        playItem(library)
        fire()
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(0, ended)
    }

    // ---- only while heard ------------------------------------------------------

    @Test
    fun `the countdown waits while paused, interrupted or stalled`() {
        playItem(library)
        countdownWith(200_000)
        fun left() = (timer as Countdown).remainingMs.toDouble()

        wrapper.pause()
        vlc(MediaPlayer.Event.Paused)
        advance(60_000)
        assertEquals(200_000.0, left(), 1_500.0)
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Playing)
        hear(10_000)
        assertEquals(190_000.0, left(), 2_500.0)

        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // a call
        vlc(MediaPlayer.Event.Paused)
        advance(60_000)
        assertEquals(190_000.0, left(), 3_500.0)
        opens { focus(AudioManager.AUDIOFOCUS_GAIN) }
        vlc(MediaPlayer.Event.Playing)
        hear(10_000)
        assertEquals(180_000.0, left(), 4_500.0)

        val before = left()
        advance(60_000) // libVLC says Playing, but no audio comes out
        assertEquals(before, left(), 2_000.0)
    }

    @Test
    fun `an hour paused with the phone in deep sleep is not listening time`() {
        playItem(library)
        countdownWith(200_000)
        wrapper.pause()
        vlc(MediaPlayer.Event.Paused)
        advance(5_000)
        ShadowSystemClock.simulateDeepSleep(Duration.ofHours(1))
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Playing)
        hear(1_000) // the tick that was due all along
        assertEquals(200_000.0, (timer as Countdown).remainingMs.toDouble(), 3_000.0)
    }

    @Test
    fun `the countdown waits while radio reconnects`() {
        playLive()
        countdownWith(200_000)
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(PlaybackState.Buffering, state)
        val before = timer
        advance(60_000)
        assertEquals(before, timer)
    }

    // ---- headphones unplugged, Bluetooth gone (parity-t68.57) ------------------

    private fun unplug() {
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        advance(0)
    }

    @Test
    fun `unplugged, radio pauses with its audio kept, like a user pause`() {
        playLive()
        unplug()
        assertEquals(PlaybackState.Paused, state)
        air(5)
        await("saved") { (status?.ms ?: 0) >= 4_000 || run { advance(1_000); false } }
        resumeBehind()
        assertEquals("the one connection", 1, live.sockets.size)
    }

    @Test
    fun `unplugged while radio connects, it stays silent until play`() {
        wrapper.play(station)
        await("station connected") { live.sockets.size == 1 }
        unplug()
        assertEquals(PlaybackState.Paused, state)
        advance(10_000)
        assertEquals(0, plays.get())
        wrapper.resume()
        await("live again") { live.sockets.size == 2 }
    }

    @Test
    fun `unplugged during the switch to another station, that one doesn't start`() {
        playLive()
        wrapper.play(channel("b", live.url + "/b"))
        unplug()
        assertEquals(PlaybackState.Paused, state)
        advance(5_000)
        assertEquals(1, live.sockets.size)
        assertEquals(PlaybackSource.Radio(channel("b", live.url + "/b")), wrapper.playbackSource.value)
        wrapper.resume()
        await("the new station") { live.sockets.size == 2 }
    }

    @Test
    fun `unplugged right after music stopped for a station, the station doesn't start`() {
        wrapper.stop()
        wrapper.play(station) // debounced with nothing loaded before it
        unplug()
        assertEquals(PlaybackState.Paused, state)
        advance(5_000)
        assertEquals(0, live.sockets.size)
        wrapper.resume()
        await("the station") { live.sockets.size == 1 }
    }

    @Test
    fun `unplugged, on-demand content pauses where it is`() {
        for (source in listOf(library, book, episode)) {
            playItem(source)
            played = 100
            time = 42_000
            unplug()
            await("player paused") { !vlcPlaying }
            vlc(MediaPlayer.Event.Paused)
            assertEquals(PlaybackState.Paused, state)
            assertEquals(42_000, wrapper.currentPositionMs())
        }
    }

    @Test
    fun `unplugged while an item opens, it stays silent, and play opens it at its place`() {
        opens { wrapper.playAudiobookFile("http://127.0.0.1/b", book, 42_000, 1f) }
        vlc(MediaPlayer.Event.Opening)
        val stopped = stops.get()
        unplug()
        assertEquals(PlaybackState.Paused, state)
        await("player stopped") { stops.get() > stopped }
        assertEquals(42_000, wrapper.currentPositionMs())
        opens { wrapper.resume() }
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(42_000, wrapper.currentPositionMs())
    }

    @Test
    fun `unplugged during the fade, it pauses, at full volume for the next play, and nothing starts it again`() {
        playLive()
        countdownWith(5_000)
        settlePlayer()
        assertTrue("fading", volume < 100)
        unplug()
        assertEquals(PlaybackState.Paused, state)
        advance(1_000)
        assertVolume("after the fade", 100)
        advance(20_000)
        assertEquals(PlaybackState.Paused, state)
        assertTrue("the timer waits", timer is Countdown)
        assertTrue("the audio is kept", wrapper.needsForegroundWhilePaused)
    }

    @Test
    fun `unplugged during a call, nothing resumes after it`() {
        playItem(library)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        vlc(MediaPlayer.Event.Paused)
        unplug()
        val before = plays.get()
        focus(AudioManager.AUDIOFOCUS_GAIN)
        Thread.sleep(200) // the player's thread
        assertEquals(before, plays.get())
    }

    @Test
    fun `unplugged while casting or stopped, nothing happens`() {
        unplug()
        assertEquals(PlaybackState.Idle, state)
        casting.value = true
        wrapper.play(station)
        remote.value = PlaybackState.Playing
        advance(0)
        unplug()
        assertEquals(PlaybackState.Playing, state)
        verify(exactly = 0) { cast.pause() }
        verify(exactly = 0) { cast.pauseOnFirstStatus() }
    }

    // ---- focus -----------------------------------------------------------------

    @Test
    fun `a focus regain after a fire starts nothing`() {
        playItem(library)
        fire()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) // before libVLC has paused
        vlc(MediaPlayer.Event.Paused)
        val before = plays.get()
        focus(AudioManager.AUDIOFOCUS_GAIN)
        advance(5_000)
        assertEquals(before, plays.get())

        playLive()
        fire()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        advance(5_000)
        assertEquals(PlaybackState.Paused, state)
    }

    @Test
    fun `another app taking over for good keeps a song, book or episode paused in place, with the timer frozen`() {
        for (source in listOf(library, book, episode)) {
            playItem(source)
            countdownWith(200_000)
            time = 42_000
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
            focus(AudioManager.AUDIOFOCUS_LOSS) // parity-t68.59, as on iOS
            vlc(MediaPlayer.Event.Paused)
            assertEquals(source.toString(), PlaybackState.Paused, state)
            assertEquals("still loaded", source, wrapper.playbackSource.value)
            assertVolume("un-ducked", 100)
            advance(60_000)
            assertEquals("frozen", 200_000.0, (timer as Countdown).remainingMs.toDouble(), 1_500.0)

            val before = plays.get()
            focus(AudioManager.AUDIOFOCUS_GAIN)
            advance(5_000)
            assertEquals("nothing resumes by itself", before, plays.get())
            assertEquals(PlaybackState.Paused, state)

            wrapper.resume()
            await("plays on") { plays.get() > before }
            assertEquals("from the same place", 42_000L, time)
            vlc(MediaPlayer.Event.Playing)
            hear(10_000)
            assertEquals("runs again", 190_000.0, (timer as Countdown).remainingMs.toDouble(), 2_500.0)
            wrapper.stop()
        }
    }

    @Test
    fun `ducking and the fade multiply, and both come back`() {
        playLive()
        countdownWith(5_000)
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertVolume("ducked", 20, 3)
        wrapper.setSleepTimer(Off)
        assertVolume("only ducked", 40)
        focus(AudioManager.AUDIOFOCUS_GAIN)
        assertVolume("restored", 100)
    }

    // ---- every way out of the fade ---------------------------------------------

    @Test
    fun `the volume comes back however the fade ends`() = LiveServer().use { other ->
        val endings = mapOf<String, () -> Unit>(
            "Off" to { wrapper.setSleepTimer(Off) },
            "new duration" to { wrapper.setSleepTimer(Countdown(30)) },
            "pause" to { wrapper.pause() },
            "stop" to { wrapper.stop() },
            // On its own server: its connection can land after the next playLive() has counted [live]'s.
            "another station" to { wrapper.play(channel("b", other.url)) },
            "a library track" to { wrapper.playLibraryTrack("http://127.0.0.1/t", library, 0) },
            "error" to { vlc(MediaPlayer.Event.EncounteredError) },
        )
        for ((name, end) in endings) {
            wrapper.stop()
            playLive()
            countdownWith(4_000)
            assertVolume("$name: fading", 40, 4)
            end()
            advance(2_000) // past the debounce, and the pause before a reconnect
            assertVolume(name, 100)
        }
    }

    @Test
    fun `the old station stays quiet until it stops, and the new one starts at full volume`() {
        playLive()
        countdownWith(4_000)
        wrapper.play(channel("b", live.url + "/b"))
        advance(1_200)
        settlePlayer()
        assertTrue("old one at $volume", volume <= 44)
        val before = plays.get()
        advance(1_000)
        await("connected") { live.sockets.size == 2 }
        assertEquals("not opened yet", before, plays.get())
        assertVolume("ready for the new one", 100)
    }

    @Test
    fun `stopping while ducked leaves the next play at full volume`() {
        playLive()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertVolume("ducked", 40)
        wrapper.stop()
        assertVolume("stopped", 100)

        playLive()
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        assertVolume("ducked", 40)
        casting.value = true
        cast.onCastSessionStarted!!()
        assertVolume("handed to Cast", 100)
    }

    @Test
    fun `the listener's volume wins over the fade`() {
        playLive()
        countdownWith(5_000)
        val audio = context.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        hear(500)
        assertVolume("at the listener's level", 100)
        assertEquals(PlaybackState.Playing, state)
        hear(5_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("the system volume is the listener's", 2, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    // ---- stop and switch ---------------------------------------------------------

    @Test
    fun `stop turns it off, a switch keeps a countdown and cancels an item timer`() {
        playItem(library)
        wrapper.setSleepTimer(Countdown(30))
        wrapper.playLibraryTrack("http://127.0.0.1/t", library.copy(index = 1), 0)
        wrapper.play(station)
        assertTrue(timer is Countdown)
        wrapper.stop()
        assertEquals(Off, timer)

        playItem(library)
        wrapper.setSleepTimer(EndOfTrack)
        wrapper.updateLibrarySource(PlaybackSource.Library(tracks.reversed(), 1)) // reordered: the same track
        assertEquals(EndOfTrack, timer)
        wrapper.play(station)
        assertEquals("at once, not after the debounce", Off, timer)
    }

    // ---- end of item ---------------------------------------------------------------

    @Test
    fun `end of track and episode pause at the end, and play then does what would have followed`() {
        for ((source, option, endMs) in listOf(Triple(library, EndOfTrack, 180_000L), Triple(episode, EndOfEpisode, 400_000L))) {
            ended = 0
            playItem(source)
            wrapper.setSleepTimer(option)
            time = endMs
            vlc(MediaPlayer.Event.EndReached)
            assertEquals(PlaybackState.Paused, state)
            assertEquals(Off, timer)
            assertEquals(endMs, wrapper.currentPositionMs())
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            focus(AudioManager.AUDIOFOCUS_GAIN)
            advance(60_000)
            assertEquals("nothing next, no repeat", 0, ended)
            wrapper.resume()
            assertEquals(1, ended)
        }
    }

    @Test
    fun `a countdown that fires in an item's last second is at its end`() {
        for ((source, lengthMs) in listOf(library to 180_000L, episode to 400_000L, book to 150_000L)) {
            ended = 0
            playItem(source)
            time = lengthMs - 900
            fire()
            assertEquals(PlaybackState.Paused, state)
            assertEquals(lengthMs, wrapper.currentPositionMs())
            advance(60_000)
            wrapper.resume()
            assertEquals("play goes on with what follows", 1, ended)

            playItem(source)
            time = lengthMs - 1_500
            fire()
            assertEquals(lengthMs - 1_500, wrapper.currentPositionMs())
        }
        playItem(PlaybackSource.Library(listOf(tracks[0].copy(duration = null)), 0)) // and libVLC doesn't know either
        time = 60_000
        fire()
        assertEquals("not the end", 60_000, wrapper.currentPositionMs())
    }

    @Test
    fun `the end is the file's, whatever its metadata says`() {
        for (source in listOf(library, book)) { // 180 s and 150 s by their metadata
            playItem(source)
            length = 200_000
            time = 190_000
            fire()
            assertEquals("the rest of a longer file isn't lost", 190_000, wrapper.currentPositionMs())
            playItem(source)
            length = 0 // the player doesn't know either
            fire()
            assertEquals("past the end we know, so it wasn't the end", 190_000, wrapper.currentPositionMs())
            for (end in listOf(200_000L, 140_000L)) {
                ended = 0
                playItem(source)
                length = end
                time = end - 500
                fire()
                wrapper.resume()
                assertEquals("the end of $end ms", 1, ended)
            }
            length = 0
        }
    }

    @Test
    fun `headphones connected during the fade don't end it`() {
        playLive()
        countdownWith(6_000)
        val audio = context.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 2, 0)
        shadowOf(audio).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build()))
        hear(2_000)
        assertVolume("still fading", 40, 5)
    }

    @Test
    fun `without the timer an item still advances`() {
        playItem(library)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(1, ended)
    }

    @Test
    fun `seeking back from a held end plays from there`() {
        playItem(library)
        wrapper.setSleepTimer(EndOfTrack)
        vlc(MediaPlayer.Event.EndReached)
        wrapper.seekToPositionMs(10_000)
        opens { wrapper.resume() }
        assertEquals(0, ended)
        assertEquals(10_000L, wrapper.currentPositionMs())
    }

    @Test
    fun `end of chapter within a file pauses exactly on the next chapter`() {
        playItem(book)
        wrapper.setSleepTimer(EndOfChapter(160.0))
        time = 59_900
        hear(1_000)
        assertEquals(EndOfChapter(160.0), timer)
        time = 60_200
        hear(300)
        assertEquals(Off, timer)
        await("paused") { !vlcPlaying }
        await("back to the boundary") { time == 60_000L }
        vlc(MediaPlayer.Event.Paused, MediaPlayer.Event.Buffering) // libVLC re-buffers for the seek, paused or not
        assertEquals(PlaybackState.Paused, state)
        assertEquals(0, ended)
        opens { wrapper.togglePlayPause() }
    }

    @Test
    fun `end of chapter at the end of a file does not open the next file`() {
        playItem(book)
        wrapper.setSleepTimer(EndOfChapter(250.0))
        time = 150_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(150_000L, wrapper.currentPositionMs())
        assertEquals(0, ended)

        playItem(book)
        wrapper.setSleepTimer(EndOfChapter(300.0))
        time = 150_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("the chapter goes on in the next file", 1, ended)
        assertEquals(EndOfChapter(300.0), timer)
    }

    @Test
    fun `a chapter that ends with its file is held at the end, however close the tick comes`() {
        for (chapterEnd in listOf(249.6, 250.0, 250.4)) {
            ended = 0
            playItem(book) // its file: 100 to 250 s
            wrapper.setSleepTimer(EndOfChapter(chapterEnd))
            time = 150_400
            hear(300)
            assertEquals(Off, timer)
            assertEquals(PlaybackState.Paused, state)
            assertEquals(150_000L, wrapper.currentPositionMs())
            assertEquals(0, ended)
            wrapper.resume()
            assertEquals("$chapterEnd: on to the next file", 1, ended)
        }
    }

    // ---- Chromecast ------------------------------------------------------------------

    private fun castRadio() {
        casting.value = true
        wrapper.play(station)
        advance(2_000) // the debounce, if any
        remote.value = PlaybackState.Playing
        advance(0)
        assertEquals(PlaybackState.Playing, state)
    }

    @Test
    fun `casting, it fades the stream, pauses the receiver and gives the volume back`() {
        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        advance(295_000)
        assertEquals(0.5, castVolumes.last(), 0.04)
        advance(5_500)
        verify(exactly = 1) { cast.pause() }
        assertEquals(PlaybackState.Paused, state)
        advance(1_000)
        assertEquals(1.0, castVolumes.last(), 0.0)
        assertVolume("local", 100)
    }

    @Test
    fun `stopping or starting music during the fade gives the receiver its volume back`() {
        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        advance(296_000)
        assertTrue(castVolumes.last() < 0.5)
        wrapper.stop()
        assertEquals(1.0, castVolumes.last(), 0.0)
        verifyOrder { // a stopped receiver has no stream to set a volume on
            cast.setStreamVolume(1.0)
            cast.stop()
        }

        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        advance(296_000)
        assertTrue(castVolumes.last() < 0.5)
        wrapper.playLibraryTrack("http://127.0.0.1/t", library, 0)
        advance(1_000)
        assertEquals(1.0, castVolumes.last(), 0.0)
    }

    @Test
    fun `the phone stays awake from the moment the receiver plays, until the timer is over`() {
        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        assertTrue("set", wakeLockHeld)
        remote.value = PlaybackState.Paused
        advance(60_000)
        assertFalse("paused", wakeLockHeld)
        remote.value = PlaybackState.Playing
        shadowOf(android.os.Looper.getMainLooper()).idle() // no tick yet
        assertTrue("playing again", wakeLockHeld)
        assertEquals(300_000.0, (timer as Countdown).remainingMs.toDouble(), 2_000.0)
        advance(200_000)
        assertTrue(wakeLockHeld)
        advance(120_000)
        assertEquals(Off, timer)
        assertFalse("fired", wakeLockHeld)
    }

    @Test
    fun `a Cast session that ends or comes back after a fire starts nothing`() {
        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        advance(301_000)
        casting.value = false
        cast.onCastSessionEnded!!()
        advance(5_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("not on the phone", 0, live.sockets.size)

        casting.value = true
        cast.onCastSessionStarted!!()
        verify(exactly = 1) { cast.loadMedia(any(), any(), any()) } // only castRadio's
        wrapper.resume()
        verify(exactly = 2) { cast.loadMedia(any(), any(), any()) }
    }

    // v41, 81t: a session the Cast SDK resumes after a drop is not one the listener started.

    @Test
    fun `a Cast session that comes back after a drop leaves a paused receiver paused (v41)`() {
        castRadio()
        wrapper.pause()
        advance(0)
        cast.onCastSessionResumed!!()
        advance(0)
        verify(exactly = 1) { cast.loadMedia(any(), any(), any()) } // only castRadio's: no autoplay
        verify(exactly = 1) { cast.pauseOnFirstStatus() }
        assertEquals(PlaybackState.Paused, state)
        wrapper.resume()
        verify(exactly = 2) { cast.loadMedia(any(), any(), any()) }
    }

    @Test
    fun `a Cast session that comes back after a drop keeps a playing receiver playing`() {
        castRadio()
        cast.onCastSessionResumed!!()
        verify(exactly = 2) { cast.loadMedia(any(), any(), any()) }
        verify(exactly = 0) { cast.pause() }
    }

    @Test
    fun `a fire while the Cast session is suspended pauses the receiver when it comes back (81t)`() {
        castRadio()
        wrapper.setSleepTimer(Countdown(5))
        every { cast.pause() } answers { } // suspended: the pause never arrives
        advance(301_000)
        assertEquals(Off, timer)
        every { cast.pause() } answers { remote.value = PlaybackState.Paused }
        cast.onCastSessionResumed!!()
        advance(0)
        verify(exactly = 1) { cast.pause() } // the fire's, lost
        verify(exactly = 1) { cast.pauseOnFirstStatus() } // and again on the way back
        verify(exactly = 1) { cast.loadMedia(any(), any(), any()) }
        assertEquals(PlaybackState.Paused, state)
    }

    @Test
    fun `a Cast session that ends while paused leaves the phone paused, one that ends while playing does not`() {
        castRadio()
        wrapper.pause()
        advance(0)
        remote.value = PlaybackState.Idle // the receiver closes before the session does
        advance(0)
        casting.value = false
        cast.onCastSessionEnded!!()
        advance(5_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("not on the phone", 0, live.sockets.size)
        wrapper.resume()
        await("play starts it on the phone") { live.sockets.size == 1 }

        wrapper.stop()
        castRadio()
        casting.value = false
        cast.onCastSessionEnded!!()
        await("goes on on the phone") { live.sockets.size >= 2 }
    }

    @Test
    fun `a Cast session starting during a call plays the held station there, once, and nothing after the call (461t)`() {
        val audio = context.getSystemService(AudioManager::class.java)
        playLive()
        audio.mode = AudioManager.MODE_IN_CALL
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        val other = channel("b", live.url + "/b")
        wrapper.play(other)
        advance(2_000)
        assertEquals(STARTS_AFTER_CALL, wrapper.pausedMessage.value)
        casting.value = true
        cast.onCastSessionStarted!!()
        verify(exactly = 1) { cast.loadMedia(other, any(), any()) }
        audio.mode = AudioManager.MODE_NORMAL
        advance(5_000)
        Thread.sleep(100)
        verify(exactly = 1) { cast.loadMedia(any(), any(), any()) }
        assertEquals("not on the phone too", 1, live.sockets.size)
    }
}
