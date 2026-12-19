package com.adagiostream.android.ui.screens.nowplaying

import com.adagiostream.android.service.player.PlaybackSource
import com.adagiostream.android.service.player.SleepTimer
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** beads_adagio-g9y: the sleep timer's copy, seen and spoken, and which end-of-item row a source gets. */
class SleepTimerMenuTest {
    @Test
    fun `the pill rounds the countdown up to whole seconds`() {
        assertEquals("Sleep timer", sleepTimerLabel(SleepTimer.Off))
        assertEquals("30:00", sleepTimerLabel(SleepTimer.Countdown(30)))
        assertEquals("29:59", sleepTimerLabel(SleepTimer.Countdown(1_799_000, 30)))
        assertEquals("0:42", sleepTimerLabel(SleepTimer.Countdown(41_001, 5)))
        assertEquals("1:00:00", sleepTimerLabel(SleepTimer.Countdown(60)))
        assertEquals("End of chapter", sleepTimerLabel(SleepTimer.EndOfChapter(90.0)))
        assertEquals("End of episode", sleepTimerLabel(SleepTimer.EndOfEpisode))
        assertEquals("End of track", sleepTimerLabel(SleepTimer.EndOfTrack))
    }

    @Test
    fun `TalkBack hears whole minutes, rounded up`() {
        fun spoken(ms: Long) = sleepTimerSpoken(SleepTimer.Countdown(ms, 30))
        assertEquals("Sleep timer, off", sleepTimerSpoken(SleepTimer.Off))
        assertEquals("Sleep timer, 30 minutes remaining", spoken(1_800_000))
        assertEquals("Sleep timer, 30 minutes remaining", spoken(1_740_001))
        assertEquals("Sleep timer, 2 minutes remaining", spoken(60_001))
        assertEquals("Sleep timer, 1 minute remaining", spoken(60_000))
        assertEquals("Sleep timer, less than a minute remaining", spoken(59_999))
        assertEquals("Sleep timer, end of chapter", sleepTimerSpoken(SleepTimer.EndOfChapter(90.0)))
        assertEquals("Sleep timer, end of episode", sleepTimerSpoken(SleepTimer.EndOfEpisode))
        assertEquals("Sleep timer, end of track", sleepTimerSpoken(SleepTimer.EndOfTrack))
    }

    @Test
    fun `each source gets the one end-of-item row that fits it`() {
        val book = PlaybackSource.Audiobook("b", "Book", null, null, 400.0, null)
        assertNull(endOfItemOption(PlaybackSource.Radio(TestFixtures.makeChannel()), false, null))
        assertNull("a book without chapters", endOfItemOption(book, hasChapters = false, chapterEnd = null))
        assertEquals(EndOfItemOption("End of track", SleepTimer.EndOfTrack), endOfItemOption(PlaybackSource.Library(TestFixtures.makeTracks(1), 0), false, null))
        assertEquals(EndOfItemOption("End of episode", SleepTimer.EndOfEpisode), endOfItemOption(book.copy(episodeId = "e"), false, null))
        assertEquals(EndOfItemOption("End of chapter", SleepTimer.EndOfChapter(90.0)), endOfItemOption(book, true, 90.0))
        assertEquals("shown but disabled in a gap", EndOfItemOption("End of chapter", null), endOfItemOption(book, true, null))
    }
}
