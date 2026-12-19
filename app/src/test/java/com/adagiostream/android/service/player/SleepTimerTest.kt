package com.adagiostream.android.service.player

import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.service.player.SleepTimer.Countdown
import com.adagiostream.android.service.player.SleepTimer.EndOfChapter
import com.adagiostream.android.service.player.SleepTimer.EndOfEpisode
import com.adagiostream.android.service.player.SleepTimer.EndOfTrack
import com.adagiostream.android.service.player.SleepTimer.Off
import com.adagiostream.android.testutil.TestFixtures
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** beads_adagio-g9y: the sleep timer's decisions, and [SleepTimerRunner] on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class SleepTimerTest {
    private val radio = PlaybackSource.Radio(TestFixtures.makeChannel(id = "a"))
    private val library = PlaybackSource.Library(TestFixtures.makeTracks(3), 0)
    private val book = PlaybackSource.Audiobook("b", "Book", null, null, 400.0, null, fileStartSeconds = 100.0, fileEndSeconds = 250.0)
    private val episode = PlaybackSource.Audiobook("show", "Ep", null, null, 400.0, null, episodeId = "e1")

    // ---- decisions -----------------------------------------------------------

    @Test
    fun `countdown counts real time while playing, and only then`() {
        val timer = Countdown(5_000, 5)
        assertEquals(Countdown(4_000, 5), SleepTimer.advance(timer, 1_000, playing = true, positionSeconds = 0.0))
        assertEquals(timer, SleepTimer.advance(timer, 60_000, playing = false, positionSeconds = 0.0))
        assertEquals(Off, SleepTimer.advance(timer, 5_000, playing = true, positionSeconds = 0.0))
    }

    @Test
    fun `end of chapter fires once the position reaches the chapter end while playing`() {
        assertEquals(EndOfChapter(90.0), SleepTimer.advance(EndOfChapter(90.0), 1_000, true, positionSeconds = 89.9))
        assertEquals(EndOfChapter(90.0), SleepTimer.advance(EndOfChapter(90.0), 1_000, false, positionSeconds = 90.0))
        assertEquals(Off, SleepTimer.advance(EndOfChapter(90.0), 1_000, true, positionSeconds = 90.0))
    }

    @Test
    fun `the other timers never fire on a tick`() {
        for (timer in listOf(Off, EndOfEpisode, EndOfTrack)) assertEquals(timer, SleepTimer.advance(timer, 9_999, true, 9_999.0))
    }

    @Test
    fun `the fade is a straight line over the last 10 s of a countdown`() {
        assertEquals(100, SleepTimer.fadePercent(Countdown(10_000, 5)))
        assertEquals(50, SleepTimer.fadePercent(Countdown(5_000, 5)))
        assertEquals(1, SleepTimer.fadePercent(Countdown(1, 5)))
        for (timer in listOf(Off, EndOfEpisode, EndOfTrack, EndOfChapter(1.0))) assertEquals(100, SleepTimer.fadePercent(timer))
    }

    @Test
    fun `an item timer ends with its own kind of item`() {
        assertTrue(SleepTimer.endsWith(EndOfTrack, library))
        assertTrue(SleepTimer.endsWith(EndOfEpisode, episode))
        assertFalse(SleepTimer.endsWith(EndOfEpisode, book))
        assertFalse(SleepTimer.endsWith(EndOfTrack, episode))
        for (source in listOf(library, episode, book, radio, null)) {
            assertFalse(SleepTimer.endsWith(Off, source))
            assertFalse(SleepTimer.endsWith(Countdown(1, 5), source))
        }
    }

    @Test
    fun `a chapter ends with the file its end falls in`() {
        assertTrue(SleepTimer.endsWith(EndOfChapter(250.0), book))
        assertTrue("imprecise marks", SleepTimer.endsWith(EndOfChapter(250.3), book))
        assertFalse("goes on in the next file", SleepTimer.endsWith(EndOfChapter(260.0), book))
        assertTrue("the last file is the end, whatever the mark says", SleepTimer.endsWith(EndOfChapter(405.0), book.copy(fileEndSeconds = 400.0)))
    }

    @Test
    fun `the item key changes with the item, not with its chapter, file or queue position`() {
        assertEquals(SleepTimer.itemKey(book), SleepTimer.itemKey(book.copy(chapterTitle = "2", fileStartSeconds = 250.0)))
        assertEquals(SleepTimer.itemKey(library), SleepTimer.itemKey(PlaybackSource.Library(library.queue.reversed(), 2)))
        assertNotEquals(SleepTimer.itemKey(library), SleepTimer.itemKey(library.copy(index = 1)))
        assertNotEquals("another episode of the show", SleepTimer.itemKey(episode), SleepTimer.itemKey(episode.copy(episodeId = "e2")))
        assertNotEquals(SleepTimer.itemKey(radio), SleepTimer.itemKey(PlaybackSource.Radio(TestFixtures.makeChannel(id = "b"))))
        assertEquals(null, SleepTimer.itemKey(null))
    }

    @Test
    fun `toast copy`() {
        assertEquals("Sleep timer off", SleepTimer.confirmation(Off))
        assertEquals("Sleep timer set for 30 minutes", SleepTimer.confirmation(Countdown(30)))
        assertEquals("Playback will pause at the end of this chapter", SleepTimer.confirmation(EndOfChapter(1.0)))
        assertEquals("Playback will pause at the end of this episode", SleepTimer.confirmation(EndOfEpisode))
        assertEquals("Playback will pause at the end of this track", SleepTimer.confirmation(EndOfTrack))
    }

    // ---- runner --------------------------------------------------------------

    private val ts = TestScope(UnconfinedTestDispatcher())
    private var audible = true
    private var stopped = false
    private var position = 0.0
    private var system = 7.0
    private var output = "speaker"
    private val volumes = mutableListOf<Int>()
    private val fired = mutableListOf<SleepTimer>()
    private val toasts = mutableListOf<String>()
    private val runner = SleepTimerRunner(
        scope = ts.backgroundScope, clock = { ts.testScheduler.currentTime },
        isAudible = { audible }, isStopped = { stopped }, bookPosition = { position }, systemVolume = { SystemVolume(output, system) },
        setVolume = { volumes += it }, pause = { fired += it },
    )
    private val timer get() = runner.timer.value
    private val volume get() = volumes.lastOrNull() ?: 100

    private fun play(source: PlaybackSource) {
        runner.onSource(source)
        state(PlaybackState.Playing)
        ts.backgroundScope.launch { runner.events.collect { toasts += it } }
    }

    private fun state(state: PlaybackState) {
        audible = PlaybackContract.countsListening(state)
        runner.onState(state)
    }

    private fun pass(ms: Long) { ts.advanceTimeBy(ms); ts.runCurrent() }

    /** A five-minute timer with [leftMs] to go. */
    private fun countdownWith(leftMs: Long, source: PlaybackSource = radio) {
        play(source)
        runner.choose(Countdown(5))
        pass(300_000 - leftMs)
        assertEquals(leftMs.toDouble(), (timer as Countdown).remainingMs.toDouble(), 250.0)
    }

    @Test
    fun `a countdown fades, pauses once, and only then gives the volume back`() {
        countdownWith(10_500)
        assertEquals(100, volume)
        pass(5_500)
        assertEquals(50.0, volume.toDouble(), 3.0)
        pass(5_000)
        assertEquals(Off, timer)
        assertEquals(1, fired.size)
        assertTrue("smooth: $volumes", (listOf(100) + volumes).zipWithNext().all { (a, b) -> a - b in 0..3 })
        pass(5_000)
        assertTrue("still silent until the player has paused", volume <= 3)
        state(PlaybackState.Paused)
        pass(1_000)
        assertEquals(100, volume)
        assertEquals("nothing is said on firing", listOf("Sleep timer set for 5 minutes"), toasts)
        pass(600_000)
        assertEquals("no repeat", 1, fired.size)
    }

    @Test
    fun `playing again right after a fire is audible at once`() {
        countdownWith(1_000)
        pass(2_000)
        state(PlaybackState.Paused)
        state(PlaybackState.Playing)
        assertEquals(100, volume)
    }

    @Test
    fun `a countdown is frozen while nothing is heard`() {
        countdownWith(200_000)
        val before = timer
        audible = false // paused, interrupted, buffering or reconnecting
        pass(3_600_000)
        assertEquals(before, timer)
        audible = true
        pass(10_000)
        assertEquals(190_000.0, (timer as Countdown).remainingMs.toDouble(), 1_500.0)
    }

    @Test
    fun `pausing during the fade gives the volume back and keeps the time left`() {
        for (silent in listOf(PlaybackState.Paused, PlaybackState.Error("x"))) {
            volumes.clear()
            countdownWith(5_000)
            assertTrue(volume < 60)
            state(silent)
            pass(1_000)
            assertEquals("$silent", 100, volume)
            state(PlaybackState.Playing)
            assertEquals("the fade goes on where it was", 50.0, volume.toDouble(), 4.0)
            runner.choose(Off)
        }
    }

    @Test
    fun `another station chosen during the fade starts at full volume, once the old one is silent`() {
        countdownWith(5_000)
        runner.onSource(PlaybackSource.Radio(radio.channel.copy(id = "other")))
        state(PlaybackState.Buffering) // the debounce: the old station plays on
        pass(1_500)
        assertTrue("the old one stays quiet", volume < 60)
        stopped = true
        state(PlaybackState.Buffering)
        assertEquals("before the new one is opened", 100, volume)
        stopped = false
        state(PlaybackState.Playing)
        pass(2_000)
        assertEquals("the listener is awake: no more fade", 100, volume)
        assertTrue(fired.isEmpty())
        pass(5_000)
        assertEquals(1, fired.size)
    }

    @Test
    fun `another station chosen while paused in the fade starts at full volume too`() {
        countdownWith(5_000)
        state(PlaybackState.Paused)
        pass(1_000)
        runner.onSource(PlaybackSource.Radio(radio.channel.copy(id = "other")))
        state(PlaybackState.Buffering)
        state(PlaybackState.Playing)
        assertTrue("still in the fade", SleepTimer.fadePercent(timer) < 100)
        assertEquals(100, volume)
        pass(2_000)
        assertEquals(100, volume)
        pass(5_000)
        assertEquals("and it still pauses at 0", 1, fired.size)
    }

    @Test
    fun `Off or another duration during the fade gives the volume back at once`() {
        countdownWith(3_000)
        runner.choose(Countdown(30))
        assertEquals(100, volume)
        assertEquals(Countdown(1_800_000, 30), timer)
        pass(1_790_000 + 5_000)
        assertTrue(volume < 60)
        runner.choose(Off)
        assertEquals(100, volume)
        assertEquals(Off, timer)
        pass(60_000)
        assertTrue(fired.isEmpty())
        assertEquals("Sleep timer off", toasts.last())
    }

    @Test
    fun `stopping during the fade turns the timer off quietly and gives the volume back`() {
        countdownWith(3_000)
        runner.onSource(null)
        assertTrue("not while it can still be heard", volume < 40)
        state(PlaybackState.Idle)
        pass(1_000)
        assertEquals(100, volume)
        assertEquals(Off, timer)
        assertEquals(1, toasts.size)
        assertTrue("stopping is not firing", fired.isEmpty())
    }

    @Test
    fun `the listener's own volume change ends the fade, not the timer`() {
        countdownWith(5_000)
        system = 3.0
        pass(400)
        assertEquals(100, volume)
        pass(2_000)
        assertEquals(100, volume)
        assertTrue(fired.isEmpty())
        pass(3_000)
        assertEquals(1, fired.size)
        assertEquals(100, volume)
    }

    @Test
    fun `headphones with another volume level are not the listener's change`() {
        countdownWith(8_000)
        output = "headphones"
        system = 3.0
        pass(2_000)
        assertEquals("the fade goes on", 60.0, volume.toDouble(), 4.0)
        system = 4.0
        pass(400)
        assertEquals("their volume was changed", 100, volume)
    }

    @Test
    fun `a countdown survives every switch, an item timer none`() {
        play(library)
        runner.choose(Countdown(30))
        for (next in listOf(library.copy(index = 1), radio, book, episode)) runner.onSource(next)
        assertTrue(timer is Countdown)

        for ((source, option) in listOf(library to EndOfTrack, episode to EndOfEpisode, book to EndOfChapter(250.0))) {
            runner.onSource(source)
            runner.choose(option)
            runner.onSource(source)
            assertEquals(option, timer)
            toasts.clear()
            runner.onSource(radio)
            assertEquals(Off, timer)
            assertEquals(listOf("Sleep timer turned off"), toasts)
        }
        assertTrue(fired.isEmpty())
    }

    @Test
    fun `end of chapter pauses within a quarter of a second, and a seek re-targets it`() {
        play(book)
        position = 200.0
        runner.choose(EndOfChapter(240.0))
        runner.retargetChapter(120.0)
        pass(400)
        assertTrue("the player hasn't done the seek yet: it still reports the old position", fired.isEmpty())
        position = 110.0
        pass(5_000)
        assertEquals(EndOfChapter(120.0), timer)
        position = 120.1
        pass(250)
        assertEquals(listOf<SleepTimer>(EndOfChapter(120.0)), fired)
        assertEquals(Off, timer)
        runner.retargetChapter(250.0)
        assertEquals("a seek doesn't revive it", Off, timer)
    }

    @Test
    fun `a seek out of every chapter turns end of chapter off, but not a countdown`() {
        play(book)
        runner.choose(EndOfChapter(240.0))
        runner.retargetChapter(null)
        assertEquals(Off, timer)
        assertEquals("Sleep timer turned off", toasts.last())
        runner.choose(Countdown(5))
        runner.retargetChapter(null)
        assertTrue(timer is Countdown)
    }

    @Test
    fun `an item timer fires once at the item's end`() {
        play(library)
        assertFalse(runner.firesAtEndOf(library))
        runner.choose(EndOfTrack)
        assertTrue(runner.firesAtEndOf(library))
        assertEquals(Off, timer)
        assertFalse(runner.firesAtEndOf(library))
    }

    @Test
    fun `nothing to time with nothing playing`() {
        runner.choose(Countdown(5))
        assertEquals(Off, timer)
    }
}
