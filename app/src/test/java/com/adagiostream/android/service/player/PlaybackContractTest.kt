package com.adagiostream.android.service.player

import androidx.media3.common.C
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the live-vs-library playback contract (baw.3.7 DESIGN GATE).
 *
 * The Radio / null cases here are the REGRESSION GUARD for live IPTV playback:
 * the live path has always emitted isSeekable=false, durationUs=TIME_UNSET,
 * isDynamic=true, and treated EndReached as a retryable error. VLCSessionPlayer
 * and VLCPlayerWrapper now read those decisions from [PlaybackContract], so if a
 * future change flips any of them for live, these tests fail in CI.
 */
class PlaybackContractTest {

    private val channel = TestFixtures.makeChannel(id = "ch-1", name = "Live FM")
    private val radio = PlaybackSource.Radio(channel)

    private fun library(durationSeconds: Int? = 180): PlaybackSource.Library =
        PlaybackSource.Library(
            queue = listOf(TestFixtures.makeTrack(id = "t-1", duration = durationSeconds)),
            index = 0,
        )

    // ---- isSeekable -------------------------------------------------------

    @Test
    fun `live radio is never seekable`() {
        assertFalse(PlaybackContract.isSeekable(radio))
    }

    @Test
    fun `null source defaults to non-seekable (conservative live default)`() {
        assertFalse(PlaybackContract.isSeekable(null))
    }

    @Test
    fun `library track is seekable`() {
        assertTrue(PlaybackContract.isSeekable(library()))
    }

    // ---- durationUs -------------------------------------------------------

    @Test
    fun `live radio reports TIME_UNSET duration`() {
        assertEquals(C.TIME_UNSET, PlaybackContract.durationUs(radio))
    }

    @Test
    fun `null source reports TIME_UNSET duration`() {
        assertEquals(C.TIME_UNSET, PlaybackContract.durationUs(null))
    }

    @Test
    fun `library track reports real duration in microseconds`() {
        assertEquals(180_000_000L, PlaybackContract.durationUs(library(durationSeconds = 180)))
    }

    @Test
    fun `library track with unknown duration reports TIME_UNSET`() {
        assertEquals(C.TIME_UNSET, PlaybackContract.durationUs(library(durationSeconds = null)))
    }

    @Test
    fun `library track with zero duration reports TIME_UNSET`() {
        assertEquals(C.TIME_UNSET, PlaybackContract.durationUs(library(durationSeconds = 0)))
    }

    // ---- isDynamic --------------------------------------------------------

    @Test
    fun `live radio playlist is dynamic`() {
        assertTrue(PlaybackContract.isDynamic(radio))
    }

    @Test
    fun `null source is dynamic (conservative live default)`() {
        assertTrue(PlaybackContract.isDynamic(null))
    }

    @Test
    fun `library track window is not dynamic`() {
        assertFalse(PlaybackContract.isDynamic(library()))
    }

    // ---- endReachedPolicy -------------------------------------------------

    @Test
    fun `live radio EndReached retries as error`() {
        assertEquals(EndReachedPolicy.RetryAsError, PlaybackContract.endReachedPolicy(radio))
    }

    @Test
    fun `null source EndReached retries as error (conservative live default)`() {
        assertEquals(EndReachedPolicy.RetryAsError, PlaybackContract.endReachedPolicy(null))
    }

    @Test
    fun `library EndReached auto-advances`() {
        assertEquals(EndReachedPolicy.AutoAdvance, PlaybackContract.endReachedPolicy(library()))
    }

    // ---- terminalEventAction (beads_adagio-ir7.2, iOS j41/mal) ------------

    private val book = PlaybackSource.Audiobook("book-1", "Book", null, "Ch 1", 3600.0, null)

    private fun action(source: PlaybackSource?, event: TerminalEvent, bytes: Long, played: Boolean) =
        PlaybackContract.terminalEventAction(
            source, event, readBytes = bytes,
            playedAbuffers = if (played) 42 else 0, timeMs = if (played) 5_000 else 0,
        )

    @Test
    fun `terminal event matrix - source x event x bytes x played`() {
        val fail = TerminalAction.FailNeverPlayed
        val retry = TerminalAction.RetryZeroBytes
        val default = TerminalAction.Default
        // (event, bytes, played) -> expected, per source kind.
        val onDemand = mapOf(
            Triple(TerminalEvent.Stopped, 0L, false) to default,
            Triple(TerminalEvent.Stopped, 0L, true) to default,
            Triple(TerminalEvent.Stopped, 1L, false) to fail,
            Triple(TerminalEvent.Stopped, 1L, true) to default,
            Triple(TerminalEvent.EndReached, 0L, false) to fail, // iOS: .ended never-played fails regardless of bytes
            Triple(TerminalEvent.EndReached, 0L, true) to default, // auto-advance
            Triple(TerminalEvent.EndReached, 1L, false) to fail,
            Triple(TerminalEvent.EndReached, 1L, true) to default,
            Triple(TerminalEvent.Error, 0L, false) to fail,
            Triple(TerminalEvent.Error, 0L, true) to fail,
            Triple(TerminalEvent.Error, 1L, false) to fail,
            Triple(TerminalEvent.Error, 1L, true) to fail,
        )
        val live = mapOf(
            Triple(TerminalEvent.Stopped, 0L, false) to retry,
            Triple(TerminalEvent.Stopped, 0L, true) to retry,
            Triple(TerminalEvent.Stopped, 1L, false) to fail,
            Triple(TerminalEvent.Stopped, 1L, true) to default,
            Triple(TerminalEvent.EndReached, 0L, false) to retry,
            Triple(TerminalEvent.EndReached, 0L, true) to retry,
            Triple(TerminalEvent.EndReached, 1L, false) to fail,
            Triple(TerminalEvent.EndReached, 1L, true) to default, // existing reconnect
            Triple(TerminalEvent.Error, 0L, false) to default, // existing retry path
            Triple(TerminalEvent.Error, 0L, true) to default,
            Triple(TerminalEvent.Error, 1L, false) to default,
            Triple(TerminalEvent.Error, 1L, true) to default,
        )
        val cases = listOf(library() to onDemand, book to onDemand, radio to live)
        for ((source, table) in cases) {
            for ((key, expected) in table) {
                val (event, bytes, played) = key
                assertEquals("$source $event bytes=$bytes played=$played", expected, action(source, event, bytes, played))
            }
        }
    }

    @Test
    fun `null source (intentional stop) is never misread as a failure`() {
        for (event in TerminalEvent.entries) for (bytes in listOf(0L, 1L)) for (played in listOf(false, true)) {
            assertEquals(TerminalAction.Default, action(null, event, bytes, played))
        }
    }

    @Test
    fun `played buffers OR advanced time counts as played`() {
        // Never played = 0 played buffers AND time 0; either signal alone means it played.
        assertEquals(
            TerminalAction.Default,
            PlaybackContract.terminalEventAction(library(), TerminalEvent.EndReached, 1, playedAbuffers = 3, timeMs = 0),
        )
        assertEquals(
            TerminalAction.Default,
            PlaybackContract.terminalEventAction(library(), TerminalEvent.EndReached, 1, playedAbuffers = 0, timeMs = 1_000),
        )
    }

    @Test
    fun `unset player time (-1) with no played buffers counts as never played`() {
        assertEquals(
            TerminalAction.FailNeverPlayed,
            PlaybackContract.terminalEventAction(library(), TerminalEvent.Stopped, 1, playedAbuffers = 0, timeMs = -1),
        )
    }
}
