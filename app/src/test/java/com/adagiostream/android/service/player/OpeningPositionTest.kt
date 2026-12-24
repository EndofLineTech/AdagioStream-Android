package com.adagiostream.android.service.player

import android.app.Application
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AbsAudioTrack
import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AbsPlaybackSession
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookTimeline
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobook
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeOrder
import com.adagiostream.android.service.audiobookshelf.PodcastPlaybackContext
import com.adagiostream.android.testutil.TestFixtures
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.videolan.libvlc.MediaPlayer
import java.io.File

/**
 * beads_adagio-g9y: libVLC reports Playing, at time 0, before it has sought to `:start-time`. Until the
 * new place is heard nothing may read, store or sync the player's own time. The real wrapper and
 * coordinator around a fake player.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OpeningPositionTest : FakeVlcTest() {
    override fun createWrapper() = VLCPlayerWrapper(context, 1, CastManager(context))

    private enum class Kind { OneFile, SeveralFiles, Offline, Podcast }

    private val deep = 18_000.0 // 5 h
    private val synced = mutableListOf<Double>()
    private var nowMs = 0L
    private val main = CoroutineScope(Dispatchers.Main)

    private fun timeline(kind: Kind): AudiobookTimeline {
        val scheme = if (kind == Kind.Offline) "file://" else ""
        fun file(index: Int, start: Double, duration: Double) = AbsAudioTrack(index, start, duration, null, "$scheme/f$index.m4b")
        return AudiobookTimeline(
            if (kind == Kind.SeveralFiles) listOf(file(0, 0.0, 14_400.0), file(1, 14_400.0, 21_600.0)) else listOf(file(0, 0.0, 36_000.0)),
            if (kind == Kind.Podcast) emptyList()
            else listOf(AbsChapter(0, "1", 0.0, 600.0), AbsChapter(1, "2", 600.0, 17_000.0), AbsChapter(2, "3", 17_000.0, 19_000.0), AbsChapter(3, "4", 19_000.0, 36_000.0)),
        )
    }

    /** Opens [kind] at 5 h and stops where libVLC is Playing, at 0, before its seek. */
    private fun open(kind: Kind, refused: Boolean = false): AudiobookPlaybackCoordinator {
        synced.clear()
        val files = timeline(kind)
        val api = mockk<AudiobookshelfApi>(relaxed = true) {
            if (kind == Kind.Offline) coEvery { openPlaybackSession(any(), any(), any(), any()) } throws java.io.IOException()
            else coEvery { openPlaybackSession(any(), any(), any(), any()) } returns AbsPlaybackSession(
                id = "s", playMethod = 0, currentTime = deep, duration = 36_000.0, chapters = files.chapters, audioTracks = files.files, displayTitle = "B",
            )
            coEvery { syncSession(any(), any(), any(), any()) } answers { synced += secondArg<Double>() }
            every { resolveContentUrl(any()) } answers { ("http://127.0.0.1" + firstArg<String>()).toHttpUrl() }
            every { coverUrl(any(), any(), any()) } returns null
        }
        val offline = mockk<OfflineAudiobookSource>(relaxed = true) {
            coEvery { completeBook(any(), any()) } returns OfflineAudiobook("b", "B", null, null, deep, files, "a")
            coEvery { savePosition(any(), any(), any(), any(), any()) } answers { synced += arg<Double>(4) }
        }
        val coordinator = AudiobookPlaybackCoordinator(
            player = wrapper,
            queue = ABSProgressSyncQueue(File(context.cacheDir, "q${System.nanoTime()}.json")),
            apiFactory = { _, _, _, _, _ -> api },
            playerState = wrapper.playbackState,
            playbackSource = wrapper.playbackSource,
            offlineBooks = offline,
            scope = main,
            mainDispatcher = Dispatchers.Main.immediate,
            clock = { nowMs },
        )
        val account = Account(id = "a", name = "A", type = AccountType.Audiobookshelf(host = "http://127.0.0.1", username = "u", accessToken = "a", refreshToken = "r"))
        val start = {
            main.launch {
                if (kind == Kind.Podcast) coordinator.playPodcastEpisode(account, "b", "e", PodcastPlaybackContext("b", "Show", emptyList(), PodcastEpisodeOrder.NEWEST_FIRST))
                else coordinator.playAudiobook(account, "b")
            }
        }
        if (refused) return coordinator.also { start(); advance(100) } // nothing opens
        opens { start() }
        time = 0
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(PlaybackState.Playing, state)
        return coordinator
    }

    /** Does [action] in the window, for every kind of item, and checks every place written anywhere. */
    private fun inWindow(syncs: Boolean = true, action: (AudiobookPlaybackCoordinator) -> Unit) {
        for (kind in Kind.entries) {
            val coordinator = open(kind)
            action(coordinator)
            advance(3_000)
            assertEquals("$kind", deep, coordinator.globalPositionSeconds(), 0.0)
            if (syncs) assertTrue("$kind synced", synced.isNotEmpty())
            coordinator.stop()
            advance(100)
            assertEquals("$kind synced", listOf(deep), synced.distinct())
        }
        main.cancel()
    }

    @Test
    fun `end of chapter aims at the chapter being opened and does not fire`() = inWindow(syncs = false) { c ->
        c.chapterEndAhead()?.let { end ->
            assertEquals(19_000.0, end, 0.0)
            wrapper.setSleepTimer(SleepTimer.EndOfChapter(end))
            advance(3_000)
            assertEquals(SleepTimer.EndOfChapter(19_000.0), wrapper.sleepTimer.value)
            assertEquals(PlaybackState.Playing, state)
        }
    }

    @Test
    fun `a pause stores the place being opened`() = inWindow {
        wrapper.pause()
        vlc(MediaPlayer.Event.Paused)
    }

    @Test
    fun `a call stores the place being opened`() = inWindow {
        focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        vlc(MediaPlayer.Event.Paused)
    }

    @Test
    fun `the periodic sync sends the place being opened`() = inWindow { c ->
        nowMs += 20_000
        c.onTick()
    }

    @Test
    fun `going to the background sends the place being opened`() = inWindow { it.onAppBackground() }

    @Test
    fun `a failure keeps the place being opened`() = inWindow(syncs = false) {
        time = 500
        vlc(MediaPlayer.Event.EncounteredError)
        assertTrue("$state", state is PlaybackState.Error)
    }

    @Test
    fun `a countdown that fires before a seek lands pauses at the seek's target`() {
        for (kind in Kind.entries) {
            val c = open(kind)
            played = 500
            time = 100_000
            wrapper.setSleepTimer(SleepTimer.Countdown(5))
            repeat(2_995) { played++; advance(100) }
            synced.clear()
            c.seekTo(deep + 60)
            await("sought") { time > 100_000 }
            time = 100_000 // libVLC still reports the old place
            advance(1_400)
            assertEquals("$kind fired", SleepTimer.Off, wrapper.sleepTimer.value)
            vlc(MediaPlayer.Event.Paused)
            advance(100)
            c.stop()
            advance(100)
            assertEquals("$kind", listOf(deep + 60), synced.distinct())
        }
        main.cancel()
    }

    @Test
    fun `once heard, the player's own time counts, wherever it plays from`() {
        val c = open(Kind.OneFile)
        time = 18_001_000
        played = 5
        assertEquals("landed", deep + 1, c.globalPositionSeconds(), 0.0)
        time = 3_000 // the seek failed: it plays from the start
        played = 200
        assertEquals("playing from 0", 3.0, c.globalPositionSeconds(), 0.0)
        c.seekTo(deep)
        await("sought") { time != 3_000L }
        time = 3_000
        assertEquals("seeking", deep, c.globalPositionSeconds(), 0.0)
        wrapper.seekToPositionMs(10_000)
        await("sought again") { time == 10_000L }
        played++
        time = 10_500
        assertEquals("sought", 10.5, c.globalPositionSeconds(), 0.0)
        main.cancel()
    }

    @Test
    fun `music keeps its place too, and a failure re-opens there`() {
        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 90_000) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        assertEquals(90_000, wrapper.currentPositionMs())
        wrapper.seekToPositionMs(120_000)
        await("sought") { time == 120_000L }
        time = 1_000
        assertEquals(120_000, wrapper.currentPositionMs())
        vlc(MediaPlayer.Event.EncounteredError)
        assertEquals(120_000, wrapper.currentPositionMs())
    }

    @Test
    fun `a chapter end that the real place is far past is no place to pause at`() {
        val c = open(Kind.OneFile)
        played = 500
        time = 18_000_000
        wrapper.setSleepTimer(SleepTimer.EndOfChapter(600.0))
        advance(1_500)
        vlc(MediaPlayer.Event.Paused)
        assertEquals(SleepTimer.Off, wrapper.sleepTimer.value)
        assertEquals(deep, c.globalPositionSeconds(), 0.0)
        main.cancel()
    }

    @Test
    fun `a new item counts as heard only from its first sound`() {
        open(Kind.OneFile)
        wrapper.setSleepTimer(SleepTimer.Countdown(5))
        played = 100
        advance(1_000)
        val before = (wrapper.sleepTimer.value as SleepTimer.Countdown).remainingMs
        played = 0 // the next item, not heard yet
        advance(5_000)
        assertEquals(before.toDouble(), (wrapper.sleepTimer.value as SleepTimer.Countdown).remainingMs.toDouble(), 0.0)
        main.cancel()
    }

    @Test
    fun `a pause while the next episode is looked up holds at the end, and play looks again`() {
        var lookups = 0
        wrapper.onAudiobookFileEnded = { lookups++ }
        val episode = PlaybackSource.Audiobook("b", "E", null, null, 400.0, null, fileEndSeconds = 400.0, episodeId = "e")
        opens { wrapper.playAudiobookFile("http://127.0.0.1/e", episode, 0, 1f) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 400_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(1, lookups)
        assertEquals(PlaybackState.Buffering, state)
        wrapper.pause()
        assertEquals(PlaybackState.Paused, state)
        assertEquals(400_000, wrapper.currentPositionMs())
        wrapper.resume()
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(2, lookups)
        wrapper.pause()
        assertEquals("again", PlaybackState.Paused, state)
    }

    @Test
    fun `only playing something else or stopping counts as a choice, and only the listener's pause holds`() {
        fun choices(what: String, expected: Int, action: () -> Unit) {
            val before = wrapper.listenerChoices
            action()
            assertEquals(what, expected, wrapper.listenerChoices - before)
        }
        val tracks = TestFixtures.makeTracks(2)
        fun play(index: Int) = wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(tracks, index), 0)
        choices("a track", 1) { opens { play(0) } }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        choices("a call", 0) {
            focus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            assertEquals("a call", 0, wrapper.listenerPause)
            focus(AudioManager.AUDIOFOCUS_GAIN)
        }
        wrapper.onLibraryTrackEnded = { play(1) }
        vlc(MediaPlayer.Event.Playing)
        choices("the next track by itself", 0) { opens { vlc(MediaPlayer.Event.EndReached) } }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        wrapper.onLibraryTrackEnded = { wrapper.stop() }
        choices("the end of the queue", 0) { vlc(MediaPlayer.Event.EndReached) }
        choices("a station, however late it starts", 1) { wrapper.play(station); advance(2_000) }
        assertEquals(0, wrapper.listenerPause)
        choices("pause", 0) { wrapper.pause() }
        val pause = wrapper.listenerPause
        assertTrue(pause != 0)
        wrapper.pause()
        assertTrue("another one", wrapper.listenerPause !in listOf(0, pause))
        choices("play", 0) { wrapper.resume() }
        assertEquals(0, wrapper.listenerPause)
        choices("stop", 1) { wrapper.stop() }
    }

    @Test
    fun `once landed, the place never jumps back to the target`() {
        val c = open(Kind.OneFile)
        played = 10
        time = 18_009_000
        assertEquals(deep + 9, c.globalPositionSeconds(), 0.0)
        played = 12 // few, very long buffers
        time = 18_011_000
        assertEquals(deep + 11, c.globalPositionSeconds(), 0.0)
        wrapper.seekToPositionMs(100_000)
        await("sought") { time == 100_000L }
        time = 18_011_000
        assertEquals("seeking", 100.0, c.globalPositionSeconds(), 0.0)
        main.cancel()
    }

    @Test
    fun `an item that is still opening shows pause, and pausing it keeps it from starting`() {
        val track = PlaybackSource.Library(TestFixtures.makeTracks(1), 0)
        val book = PlaybackSource.Audiobook("b", "B", null, null, 400.0, null, fileEndSeconds = 400.0)
        for (source in listOf(track, book)) {
            opens {
                if (source === track) wrapper.playLibraryTrack("http://127.0.0.1/t", track, 30_000)
                else wrapper.playAudiobookFile("http://127.0.0.1/b", book, 30_000, 1f)
            }
            assertEquals(ToggleAction.Pause, PlaybackContract.toggleAction(state, source))
            val before = stops.get()
            wrapper.togglePlayPause()
            assertEquals(PlaybackState.Paused, state)
            await("stopped") { stops.get() > before }
            assertEquals(30_000, wrapper.currentPositionMs())
            opens { wrapper.togglePlayPause() }
            assertEquals(30_000, wrapper.currentPositionMs())
        }
    }

    @Test
    fun `the next episode can only be looked up again by play`() {
        var lookups = 0
        wrapper.onAudiobookFileEnded = { lookups++ }
        val episode = PlaybackSource.Audiobook("b", "E", null, null, 400.0, null, fileEndSeconds = 400.0, episodeId = "e")
        opens { wrapper.playAudiobookFile("http://127.0.0.1/e", episode, 0, 1f) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 400_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(1, lookups)
        val before = plays.get()
        wrapper.resume()
        assertEquals("play", 2, lookups)
        wrapper.giveUpNext("No")
        assertEquals(PlaybackState.Error("No"), state)
        assertEquals(400_000, wrapper.currentPositionMs())
        networkIsBack()
        assertEquals("given up", 2, lookups)
        wrapper.togglePlayPause()
        assertEquals("retry", 3, lookups)
        wrapper.pause()
        networkIsBack()
        assertEquals("paused", 3, lookups)
        assertEquals("the ended episode is never started over", before, plays.get())
    }

    @Test
    fun `an item paused for hours is opened again where it was, not skipped`() {
        val track = PlaybackSource.Library(TestFixtures.makeTracks(1), 0)
        var ended = 0
        wrapper.onLibraryTrackEnded = { ended++ }
        fun pauseAt90(url: String) {
            opens { wrapper.playLibraryTrack(url, track, 0) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            played = 100
            time = 90_000
            wrapper.pause()
            await("paused") { !vlcPlaying }
            vlc(MediaPlayer.Event.Paused)
        }
        pauseAt90("http://127.0.0.1/t")
        advance(3_600_000)
        val before = stops.get()
        opens { wrapper.resume() }
        assertTrue("re-opened", stops.get() > before)
        assertEquals(90_000, wrapper.currentPositionMs())

        pauseAt90("http://127.0.0.1/t") // the server closes the stream meanwhile
        time = 0
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("not skipped", 0, ended)
        assertEquals(90_000, wrapper.currentPositionMs())
        opens { wrapper.resume() }
        assertEquals(90_000, wrapper.currentPositionMs())

        for ((url, pauseMs) in listOf("http://127.0.0.1/t" to 20_000L, "file:///t.mp3" to 3_600_000L)) {
            pauseAt90(url)
            advance(pauseMs)
            val stopped = stops.get()
            opens { wrapper.resume() }
            assertEquals("$url goes on in place", stopped, stops.get())
        }
    }

    @Test
    fun `a stream cut in the middle keeps its place, and play or the network opens it there`() {
        var ended = 0
        wrapper.onAudiobookFileEnded = { ended++ }
        val episode = PlaybackSource.Audiobook("b", "E", null, null, 400.0, null, fileEndSeconds = 400.0, episodeId = "e")
        fun cutAt(ms: Long) {
            wrapper.stop() // forgets the cut before
            opens { wrapper.playAudiobookFile("http://127.0.0.1/e", episode, 0, 1f) }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
            played = 100
            time = ms
            vlc(MediaPlayer.Event.EndReached)
        }
        fun assertCut() {
            // parity-gyw: paused, as on iOS, and not by the listener.
            assertEquals(PlaybackState.Paused, state)
            assertEquals("The connection was lost. Press Play to go on from here.", wrapper.pausedMessage.value)
            assertEquals(0, wrapper.listenerPause)
            assertEquals(200_000, wrapper.currentPositionMs())
            assertEquals("not ended", 0, ended)
        }
        cutAt(200_000)
        assertCut()
        vlc(MediaPlayer.Event.EncounteredError) // late: the pause stays
        assertCut()
        opens { wrapper.togglePlayPause() }
        assertEquals("play", 200_000, wrapper.currentPositionMs())
        assertEquals(null, wrapper.pausedMessage.value)

        cutAt(200_000)
        opens { networkIsBack() }
        assertEquals("network", 200_000, wrapper.currentPositionMs())

        cutAt(200_000)
        advance(5 * 60_000 + 1_000L)
        var before = plays.get()
        networkIsBack()
        assertCut()
        assertEquals("too late to start by itself", before, plays.get())
        opens { wrapper.resume() }

        advance(60_000)
        cutAt(200_000)
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        advance(0)
        before = plays.get()
        networkIsBack()
        assertEquals("not on the speaker", before, plays.get())
        opens { wrapper.resume() }
        assertEquals(200_000, wrapper.currentPositionMs())

        advance(60_000)
        cutAt(391_000)
        assertEquals("the real end", 1, ended)
    }

    @Test
    fun `cut just after the network changed, the stream is opened again at once`() {
        val book = PlaybackSource.Audiobook("b", "B", null, null, 400.0, null, fileEndSeconds = 400.0)
        opens { wrapper.playAudiobookFile("http://127.0.0.1/b", book, 0, 1f) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 200_000
        networkIsBack() // mobile data took over; the buffer still plays
        advance(5_000)
        opens { vlc(MediaPlayer.Event.EndReached) }
        assertEquals(200_000, wrapper.currentPositionMs())
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 230_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("only once", PlaybackState.Paused, state)
    }

    @Test
    fun `unplugged while the next episode is looked for, it counts as a pause`() {
        wrapper.onAudiobookFileEnded = {}
        val episode = PlaybackSource.Audiobook("b", "E", null, null, 400.0, null, fileEndSeconds = 400.0, episodeId = "e")
        opens { wrapper.playAudiobookFile("http://127.0.0.1/e", episode, 0, 1f) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 400_000
        vlc(MediaPlayer.Event.EndReached)
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        advance(0)
        assertEquals(PlaybackState.Paused, state)
        assertTrue(wrapper.listenerPause != 0)
    }

    @Test
    fun `play with nothing loaded, as Media3 sends it, and the startup station are nobody's choice`() {
        wrapper.resume()
        assertEquals(0, wrapper.listenerChoices)
        wrapper.playStartupStation(station, listOf(station))
        assertEquals(0, wrapper.listenerChoices)
    }

    private val episode = PlaybackSource.Audiobook("b", "E", null, null, 1_850.0, null, fileEndSeconds = 1_850.0, episodeId = "e")

    private fun playTo(ms: Long, url: String = "http://127.0.0.1/e", startMs: Long = 0) {
        opens { wrapper.playAudiobookFile(url, episode, startMs, 1f) }
        heardTo(ms)
    }

    private fun heardTo(ms: Long) {
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = ms
    }

    @Test
    fun `a file shorter than the server says ends at its own end`() {
        var ended = 0
        wrapper.onAudiobookFileEnded = { ended++ }
        playTo(1_790_000, url = "file:///e.mp3")
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("a download is never cut off", 1, ended)

        playTo(1_790_000)
        length = 1_790_500
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("the player knows the length", 2, ended)
        length = 0

        playTo(1_790_000)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("could be a cut", 2, ended)
        opens { wrapper.resume() }
        heardTo(1_790_400)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("the same place again", 3, ended)

        playTo(1_790_000)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("known by now, also when it is chosen again", 4, ended)

        val other = PlaybackSource.Audiobook("b2", "E", null, null, 1_850.0, null, fileEndSeconds = 1_850.0)
        fun playOther() {
            opens { wrapper.playAudiobookFile("http://127.0.0.1/e", other, 0, 1f) }
            heardTo(1_790_000)
            vlc(MediaPlayer.Event.EndReached)
        }
        playOther()
        assertEquals("not for another one", 4, ended)
        playOther() // Play in the book's page opens a new session
        assertEquals(5, ended)

        playTo(900_000)
        vlc(MediaPlayer.Event.EndReached)
        opens { wrapper.resume() }
        heardTo(1_200_000)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("cut off somewhere else", 5, ended)

        for (bytes in listOf(0, 5_000)) {
            wrapper.stop()
            playTo(1_780_000)
            vlc(MediaPlayer.Event.EndReached)
            opens { wrapper.resume() }
            time = 0
            read = bytes
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EndReached) // not a sound
        }
        assertEquals("nothing left to play there, if the server answered", 6, ended)
    }

    @Test
    fun `a start refused during a call keeps the book, its place and its syncs`() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        val c = open(Kind.OneFile)
        played = 100
        time = 18_100_000
        advance(2_000)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        networkIsBack()
        assertTrue("$state", state is PlaybackState.Paused || state is PlaybackState.Error)
        advance(2_000)
        assertEquals(18_100.0, c.globalPositionSeconds(), 0.0)
        c.seekTo(18_500.0)
        assertEquals(18_500.0, c.globalPositionSeconds(), 0.0)

        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        opens { wrapper.resume() }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = 18_560_000
        nowMs += 60_000
        advance(2_000)
        assertTrue("$synced", 18_560.0 in synced)
        main.cancel()
    }

    @Test
    fun `after a cut off book a failed station reconnects, and music is left alone`() {
        playTo(900_000)
        vlc(MediaPlayer.Event.EndReached)
        wrapper.play(station)
        advance(2_000)
        val channelRetries = 4
        repeat(channelRetries) {
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
            advance(6_000)
        }
        await("failed") { state is PlaybackState.Error || run { vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError); advance(6_000); false } }
        networkIsBack()
        assertEquals("the station", PlaybackState.Buffering, state)
        assertEquals(station, wrapper.currentChannel.value)

        playTo(900_000)
        // Cut off within 30 s of a network change: the book is opened again at once. Wait for that open, or
        // the next opens {} can count it instead of the track's and send the track's events before its stop lands.
        opens { vlc(MediaPlayer.Event.EndReached) }
        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", PlaybackSource.Library(TestFixtures.makeTracks(1), 0), 0) }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        assertTrue("$state", state is PlaybackState.Error)
        networkIsBack()
        // Every open sets Buffering on Main first, so this needs no wait for the player's thread.
        assertTrue("$state", state is PlaybackState.Error)
    }

    @Test
    fun `the network opens a cut off book again for five minutes, also after a try that failed`() {
        playTo(900_000)
        vlc(MediaPlayer.Event.EndReached)
        repeat(2) {
            opens { networkIsBack() }
            vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
            assertTrue(state is PlaybackState.Error)
            assertEquals(900_000, wrapper.currentPositionMs())
        }
        advance(4 * 60_000)
        opens { wrapper.resume() } // still offline
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        advance(4 * 60_000)
        opens { networkIsBack() }
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EncounteredError)
        advance(61_000)
        val before = plays.get()
        networkIsBack()
        Thread.sleep(100)
        assertEquals("five minutes after play", before, plays.get())
    }

    @Test
    fun `seeking back while the next item is looked for plays from there`() {
        playTo(1_850_000)
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Buffering, state)
        opens { wrapper.seekToPositionMs(600_000) }
        assertEquals(600_000, wrapper.currentPositionMs())

        playTo(1_850_000)
        vlc(MediaPlayer.Event.EndReached)
        wrapper.giveUpNext("No")
        wrapper.seekToPositionMs(600_000)
        assertEquals(PlaybackState.Error("No"), state)
        opens { wrapper.resume() }
        assertEquals(600_000, wrapper.currentPositionMs())
    }

    @Test
    fun `while the next item is looked for the place is the end, whatever the player says`() {
        playTo(1_849_000)
        vlc(MediaPlayer.Event.EndReached)
        for (says in listOf(1_790_000L, 0L, -1L)) {
            time = says
            assertEquals("player says $says", 1_850_000, wrapper.currentPositionMs())
        }
    }

    @Test
    fun `a cut stream keeps the last place heard if the player forgets it`() {
        for (says in listOf(0L, -1L)) {
            wrapper.stop()
            playTo(900_000, startMs = 600_000)
            assertEquals(900_000, wrapper.currentPositionMs()) // the ticks read it
            time = says
            vlc(MediaPlayer.Event.EndReached)
            assertEquals(PlaybackState.Paused, state)
            assertEquals("player says $says", 900_000, wrapper.currentPositionMs())
        }
    }

    @Test
    fun `paused for long and without a network, what is buffered plays on`() {
        val track = PlaybackSource.Library(TestFixtures.makeTracks(1), 0)
        opens { wrapper.playLibraryTrack("http://127.0.0.1/t", track, 0) }
        heardTo(90_000)
        wrapper.pause()
        await("paused") { !vlcPlaying }
        vlc(MediaPlayer.Event.Paused)
        advance(120_000)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        val before = stops.get()
        opens { wrapper.resume() }
        assertEquals("in place", before, stops.get())

        var next = 0
        wrapper.onLibraryTrackEnded = { next++ }
        vlc(MediaPlayer.Event.Playing)
        length = 240_000
        time = 100_000
        vlc(MediaPlayer.Event.EndReached)
        assertEquals("the buffer is empty, the track has not ended", 0, next)
        assertTrue("$state", state is PlaybackState.Error)
        assertEquals(100_000, wrapper.currentPositionMs())
    }

    @Test
    fun `a first start refused during a call holds the book paused at its place, and play opens it there`() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val c = open(Kind.OneFile, refused = true)
        advance(2_000) // Main has seen the state
        assertEquals(PlaybackState.Paused, state)
        assertEquals("B", c.nowPlaying.value?.bookTitle)
        assertEquals(deep, c.globalPositionSeconds(), 0.0)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        opens { wrapper.resume() }
        assertEquals((deep * 1000).toLong(), wrapper.currentPositionMs())
        main.cancel()
    }

    @Test
    fun `a book chosen during a call keeps its place and its syncs, and opens there once the call ends (461t)`() {
        val audio = context.getSystemService(AudioManager::class.java)
        audio.mode = AudioManager.MODE_IN_COMMUNICATION // focus stays granted, as a VoIP app may leave it
        val c = open(Kind.OneFile, refused = true)
        advance(5_000)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("B", c.nowPlaying.value?.bookTitle)
        assertEquals("silent during the call", 0, plays.get())
        assertEquals(deep, c.globalPositionSeconds(), 0.0)
        audio.mode = AudioManager.MODE_NORMAL
        opens { advance(2_000) }
        assertEquals((deep * 1000).toLong(), wrapper.currentPositionMs())
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.Playing)
        played = 100
        time = (deep * 1000).toLong() + 60_000
        nowMs += 60_000
        advance(2_000)
        assertTrue("$synced", deep + 60 in synced)
        assertTrue("never before its place: $synced", synced.all { it >= deep })
        main.cancel()
    }

    @Test
    fun `a next file refused during a call waits at its start for play`() {
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        playTo(1_850_000)
        wrapper.onAudiobookFileEnded = {
            audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            wrapper.playAudiobookFile("http://127.0.0.1/e2", episode.copy(episodeId = "e2"), 42_000, 1f)
        }
        vlc(MediaPlayer.Event.EndReached)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(42_000, wrapper.currentPositionMs())
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        opens { wrapper.resume() }
        assertEquals(42_000, wrapper.currentPositionMs())
    }

    @Test
    fun `a stream that stops too early is never the end, however often it stops there`() {
        var ended = 0
        wrapper.onAudiobookFileEnded = { ended++ }
        val book = PlaybackSource.Audiobook("long", "B", null, null, 36_000.0, null, fileEndSeconds = 36_000.0)
        fun stopsAt(ms: Long, playerLengthMs: Long, source: PlaybackSource.Audiobook = book, times: Int = 3) {
            wrapper.stop()
            opens { wrapper.playAudiobookFile("http://127.0.0.1/b", source, 0, 1f) }
            repeat(times) {
                heardTo(ms)
                length = playerLengthMs
                vlc(MediaPlayer.Event.EndReached)
                assertEquals("$ms of $playerLengthMs, time ${it + 1}", 0, ended)
                assertEquals(PlaybackState.Paused, state)
                assertEquals(ms, wrapper.currentPositionMs())
                opens { wrapper.resume() }
            }
        }
        stopsAt(18_000_000, 0) // a tunnel
        stopsAt(18_000_000, 36_000_000)
        stopsAt(18_000_000, 18_000_500) // the player's length is far too short
        stopsAt(35_000_000, 36_000_000) // little is missing, but the player knows there is more
        stopsAt(925_000, 925_000, episode) // half a file
        stopsAt(925_000, 0, episode)
        length = 0

        wrapper.stop()
        opens { wrapper.playAudiobookFile("http://127.0.0.1/b", book, 0, 1f) }
        heardTo(18_000_000)
        vlc(MediaPlayer.Event.EndReached)
        opens { wrapper.resume() }
        time = 0
        read = 5_000
        vlc(MediaPlayer.Event.Opening, MediaPlayer.Event.EndReached) // data, but not a sound
        assertEquals(0, ended)
        assertEquals(PlaybackState.Paused, state)
        assertEquals(18_000_000, wrapper.currentPositionMs())
    }

    @Test
    fun `a second stop at a place counts only if the network was the same all along`() {
        var ended = 0
        wrapper.onAudiobookFileEnded = { ended++ }
        fun stopAgain() {
            heardTo(1_790_000)
            vlc(MediaPlayer.Event.EndReached)
        }
        playTo(1_790_000)
        vlc(MediaPlayer.Event.EndReached)
        opens { networkIsBack() } // opens it again
        stopAgain()
        assertEquals("it changed after the stop", 0, ended)

        opens { wrapper.resume() }
        networkIsBack() // while it opens
        opens { stopAgain() } // and once more at once
        assertEquals("it changed while playing", 0, ended)

        val network = shadowOf(context.getSystemService(ConnectivityManager::class.java))
        @Suppress("DEPRECATION") val info = context.getSystemService(ConnectivityManager::class.java).activeNetworkInfo
        network.setActiveNetworkInfo(null)
        stopAgain()
        assertEquals("it is gone", 0, ended)

        network.setActiveNetworkInfo(info)
        opens { wrapper.resume() }
        stopAgain()
        assertEquals("the same network", 1, ended)
    }

    @Test
    fun `without the server's length the player's decides, and without both it is the end`() {
        var ended = 0
        wrapper.onAudiobookFileEnded = { ended++ }
        val unknown = PlaybackSource.Audiobook("u", "U", null, null, 0.0, null)
        for ((playerLengthMs, isEnd) in listOf(1_000_000L to false, 605_000L to true, 0L to true)) {
            wrapper.stop()
            ended = 0
            opens { wrapper.playAudiobookFile("http://127.0.0.1/u", unknown, 0, 1f) }
            heardTo(600_000)
            length = playerLengthMs
            vlc(MediaPlayer.Event.EndReached)
            assertEquals("$playerLengthMs", if (isEnd) 1 else 0, ended)
        }
    }

    @Test
    fun `the button shows what a tap does in every state a book can stop in`() {
        var lookups = 0
        wrapper.onAudiobookFileEnded = { lookups++ }
        fun tapPauses(what: String) {
            assertTrue("$what: $state", PlaybackContract.buttonPauses(state))
            wrapper.togglePlayPause()
            assertEquals(what, PlaybackState.Paused, state)
        }
        fun tapOpens(what: String) {
            assertTrue("$what: $state", !PlaybackContract.buttonPauses(state))
            opens { wrapper.togglePlayPause() }
            assertEquals(what, PlaybackState.Buffering, state)
        }
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        wrapper.playAudiobookFile("http://127.0.0.1/e", episode, 0, 1f)
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        tapOpens("refused start")
        heardTo(900_000)
        vlc(MediaPlayer.Event.EndReached)
        tapOpens("cut off")
        tapPauses("opening again")
        tapOpens("paused while opening again")

        heardTo(1_850_000)
        vlc(MediaPlayer.Event.EndReached)
        tapPauses("looking for the next item")
        for (what in listOf("held at the end", "given up")) {
            val before = lookups
            assertTrue("$what: $state", !PlaybackContract.buttonPauses(state))
            wrapper.togglePlayPause()
            assertEquals("$what: looks again", before + 1, lookups)
            assertEquals(PlaybackState.Buffering, state)
            wrapper.giveUpNext("No")
        }
    }

    @Test
    fun `a tap on a station that was refused ends a pause too`() {
        var plays = 0
        wrapper.onListenerPlay = { plays++ }
        val audio = shadowOf(context.getSystemService(AudioManager::class.java))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        wrapper.play(station)
        wrapper.pause() // from a headset
        assertTrue("$state", !PlaybackContract.buttonPauses(state))
        audio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        wrapper.togglePlayPause()
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(0, wrapper.listenerPause)
        assertEquals("a held book may start", 1, plays)
    }

    @Test
    fun `zd9v a paused seek into another file stays paused at the new place, and play starts it there`() {
        val c = open(Kind.SeveralFiles) // 5 h: the second file
        wrapper.pause()
        vlc(MediaPlayer.Event.Paused)
        advance(100)
        synced.clear()
        val opened = plays.get()
        c.seekTo(600.0) // the first file: scrubber, chapter list, notification and car all seek here
        advance(100)
        assertEquals(PlaybackState.Paused, state)
        assertEquals("nothing starts", opened, plays.get())
        assertEquals(600.0, c.globalPositionSeconds(), 0.0)
        assertEquals(0.0, c.nowPlaying.value!!.fileStartSeconds, 0.0)
        assertEquals("the new place is saved", listOf(600.0), synced.distinct())
        opens { wrapper.togglePlayPause() }
        assertEquals(PlaybackState.Buffering, state)
        assertEquals(600_000, wrapper.currentPositionMs())
        heardTo(600_000)
        opens { c.seekTo(deep) } // playing, it still plays on in the other file
        assertEquals(PlaybackState.Buffering, state)
        main.cancel()
    }
}
