package com.adagiostream.android.service.player

import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * beads_adagio-ir7.1 (port of iOS lir): what to do on audio-focus regain after
 * a TRANSIENT loss. On-demand sources restart at the captured position (the
 * paused HTTP stream may have been closed by the server); a capture whose
 * source is no longer the loaded one is dropped and never resumed over it.
 */
class FocusResumePlanTest {

    private val channel = TestFixtures.makeChannel(id = "ch-1", name = "Live FM")
    private val otherChannel = TestFixtures.makeChannel(id = "ch-2", name = "Other FM")
    private val t1 = TestFixtures.makeTrack(id = "t-1")
    private val t2 = TestFixtures.makeTrack(id = "t-2")
    private val book = PlaybackSource.Audiobook("book-1", "Book", null, "Ch 1", 3600.0, null)

    private fun plan(captured: PlaybackSource, current: PlaybackSource?, positionMs: Long = 42_000L) =
        PlaybackContract.focusResumePlan(captured, current, positionMs)

    @Test
    fun `library restarts at the captured elapsed position`() {
        val lib = PlaybackSource.Library(listOf(t1, t2), 1)
        assertEquals(FocusResumePlan.Restart(lib, 42_000L), plan(lib, lib))
    }

    @Test
    fun `library restart uses the current snapshot when the queue was reordered`() {
        val captured = PlaybackSource.Library(listOf(t1, t2), 1)
        val reordered = PlaybackSource.Library(listOf(t2, t1), 0)
        assertEquals(FocusResumePlan.Restart(reordered, 42_000L), plan(captured, reordered))
    }

    @Test
    fun `audiobook restarts at the captured file position`() {
        assertEquals(FocusResumePlan.Restart(book, 42_000L), plan(book, book))
    }

    @Test
    fun `radio keeps the time-shift resume path`() {
        val radio = PlaybackSource.Radio(channel)
        assertEquals(FocusResumePlan.ResumeRadio, plan(radio, radio))
    }

    @Test
    fun `capture is dropped when playback was stopped or the queue finished`() {
        assertEquals(FocusResumePlan.Drop, plan(PlaybackSource.Library(listOf(t1), 0), null))
        assertEquals(FocusResumePlan.Drop, plan(PlaybackSource.Radio(channel), null))
        assertEquals(FocusResumePlan.Drop, plan(book, null))
    }

    @Test
    fun `capture is dropped when another source started during the interruption`() {
        val lib = PlaybackSource.Library(listOf(t1, t2), 0)
        assertEquals(FocusResumePlan.Drop, plan(lib, book))
        assertEquals(FocusResumePlan.Drop, plan(lib, PlaybackSource.Library(listOf(t1, t2), 1)))
        assertEquals(FocusResumePlan.Drop, plan(book, book.copy(libraryItemId = "book-2")))
        assertEquals(FocusResumePlan.Drop, plan(PlaybackSource.Radio(channel), PlaybackSource.Radio(otherChannel)))
        assertEquals(FocusResumePlan.Drop, plan(PlaybackSource.Radio(channel), lib))
    }
}
