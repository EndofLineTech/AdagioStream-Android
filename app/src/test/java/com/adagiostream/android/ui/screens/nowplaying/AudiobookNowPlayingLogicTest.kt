package com.adagiostream.android.ui.screens.nowplaying

import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AudiobookTimeline
import com.adagiostream.android.service.audiobookshelf.SleepTimer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** beads_adagio-ir7.15.2: pure logic behind the audiobook full player (iOS NowPlayingView audiobook mode). */
class AudiobookNowPlayingLogicTest {

    private val ch1 = AbsChapter(id = 1, title = "One", start = 0.0, end = 600.0)
    private val ch2 = AbsChapter(id = 2, title = "Two", start = 600.0, end = 1500.0)
    private val ch3 = AbsChapter(id = 3, title = "Three", start = 1500.0, end = 3600.0)
    private val chapters = listOf(ch1, ch2, ch3)

    // --- scrub scope (iOS 4xw.3: chapter-relative when chaptered, whole book otherwise) ---

    @Test
    fun `chaptered book scrubs within the current chapter`() {
        val scope = audiobookScrubScope(ch2, totalSeconds = 3600.0)
        assertEquals(600.0, scope.startSeconds, 0.0)
        assertEquals(900.0, scope.durationSeconds, 0.0)
        assertEquals(150.0, scope.positionOf(750.0), 0.0)
    }

    @Test
    fun `book without chapters scrubs the whole book`() {
        val scope = audiobookScrubScope(null, totalSeconds = 3600.0)
        assertEquals(0.0, scope.startSeconds, 0.0)
        assertEquals(3600.0, scope.durationSeconds, 0.0)
        assertEquals(1234.0, scope.positionOf(1234.0), 0.0)
    }

    @Test
    fun `scrub position clamps into the chapter`() {
        val scope = audiobookScrubScope(ch2, totalSeconds = 3600.0)
        assertEquals(0.0, scope.positionOf(10.0), 0.0)
        assertEquals(900.0, scope.positionOf(3000.0), 0.0)
    }

    @Test
    fun `scrub value converts back to a book-global seek target, clamped to the chapter`() {
        val scope = audiobookScrubScope(ch2, totalSeconds = 3600.0)
        assertEquals(750.0, scope.globalOf(150.0), 0.0)
        assertEquals(600.0, scope.globalOf(-5.0), 0.0)
        assertEquals(1500.0, scope.globalOf(99_999.0), 0.0)
    }

    @Test
    fun `degenerate chapter has zero duration, never negative`() {
        val bad = AbsChapter(id = 9, title = "x", start = 100.0, end = 50.0)
        assertEquals(0.0, audiobookScrubScope(bad, 3600.0).durationSeconds, 0.0)
    }

    // --- "Chapter X of Y • time left in book" (iOS 3h6.8) ---

    @Test
    fun `caption gives the 1-based chapter index and time left in book`() {
        assertEquals(
            "Chapter 2 of 3 • 50:00 left in book",
            bookProgressCaption(chapters, ch2, globalSeconds = 600.0, totalSeconds = 3600.0),
        )
    }

    @Test
    fun `remaining time uses hours and never goes negative`() {
        assertEquals(
            "Chapter 1 of 3 • 1:00:00 left in book",
            bookProgressCaption(chapters, ch1, globalSeconds = 0.0, totalSeconds = 3600.0),
        )
        assertEquals(
            "Chapter 3 of 3 • 0:00 left in book",
            bookProgressCaption(chapters, ch3, globalSeconds = 4000.0, totalSeconds = 3600.0),
        )
    }

    @Test
    fun `position past the last chapter's end stays in the last chapter, clamped`() {
        // Timeline.chapterAt falls back to the last chapter that started (book shorter than its chapters claim).
        val past = 4000.0
        val current = AudiobookTimeline(emptyList(), chapters.reversed()).chapterAt(past)
        assertEquals(ch3, current)
        val scope = audiobookScrubScope(current, totalSeconds = 3600.0)
        assertEquals(2100.0, scope.positionOf(past), 0.0) // pinned to the chapter end
        assertEquals("Chapter 3 of 3 • 0:00 left in book", bookProgressCaption(chapters, current, past, 3600.0))
    }

    @Test
    fun `caption omits time left when the duration is unknown`() {
        assertEquals("Chapter 3 of 3", bookProgressCaption(chapters, ch3, 2000.0, totalSeconds = 0.0))
    }

    @Test
    fun `no caption without chapters or a current chapter`() {
        assertNull(bookProgressCaption(emptyList(), null, 0.0, 3600.0))
        assertNull(bookProgressCaption(chapters, null, 0.0, 3600.0))
        assertNull(bookProgressCaption(chapters, AbsChapter(id = 7, title = "other", start = 1.0, end = 2.0), 0.0, 3600.0))
    }

    // --- time formatting ---

    @Test
    fun `playback time is m-ss under an hour and h-mm-ss above`() {
        assertEquals("0:00", formatPlaybackTime(0))
        assertEquals("9:05", formatPlaybackTime(545))
        assertEquals("59:59", formatPlaybackTime(3599))
        assertEquals("1:00:00", formatPlaybackTime(3600))
        assertEquals("10:02:03", formatPlaybackTime(36_123))
        assertEquals("0:00", formatPlaybackTime(-5))
    }

    // --- speed menu (iOS 72i.3) ---

    @Test
    fun `speed labels drop trailing zeros`() {
        assertEquals("1x", speedLabel(1.0f))
        assertEquals("2x", speedLabel(2.0f))
        assertEquals("0.75x", speedLabel(0.75f))
        assertEquals("1.25x", speedLabel(1.25f))
        assertEquals("1.5x", speedLabel(1.5f))
    }

    @Test
    fun `the selected speed step tolerates float noise`() {
        assertTrue(isSelectedSpeed(1.25f, 1.2500001f))
        assertFalse(isSelectedSpeed(1.25f, 1.5f))
    }

    // --- sleep timer (ir7.15.4) ---

    @Test
    fun `sleep timer label rounds the countdown up to whole seconds`() {
        assertEquals("Sleep timer", sleepTimerLabel(SleepTimer.Off))
        assertEquals("End of chapter", sleepTimerLabel(SleepTimer.EndOfChapter(90.0)))
        assertEquals("5:00", sleepTimerLabel(SleepTimer.Countdown(300_000, 5)))
        assertEquals("5:00", sleepTimerLabel(SleepTimer.Countdown(299_001, 5)))
        assertEquals("4:59", sleepTimerLabel(SleepTimer.Countdown(299_000, 5)))
        assertEquals("0:01", sleepTimerLabel(SleepTimer.Countdown(1, 5)))
        assertEquals("1:00:00", sleepTimerLabel(SleepTimer.Countdown(3_600_000, 5)))
    }
}
