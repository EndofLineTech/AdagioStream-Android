package com.adagiostream.android.service.player

import androidx.media3.common.C
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.testutil.TestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        val playbackError = TerminalAction.FailPlaybackError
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
            Triple(TerminalEvent.Error, 0L, true) to playbackError, // S1: mid-track error isn't "couldn't be played"
            Triple(TerminalEvent.Error, 1L, false) to fail,
            Triple(TerminalEvent.Error, 1L, true) to playbackError,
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

    // ---- playlist expansion (beads_adagio-te9) -----------------------------

    @Test
    fun `EndReached on a parent that expanded to sub-items plays the sub-item, not a failure or retry`() {
        // A remote .m3u: libVLC read the playlist bytes, played nothing, then EndReached.
        for (source in listOf(radio, library(), book)) {
            assertEquals(
                "$source",
                TerminalAction.PlaySubItem,
                PlaybackContract.terminalEventAction(source, TerminalEvent.EndReached, 120, playedAbuffers = 0, timeMs = -1, subItems = 1),
            )
        }
        // Without sub-items the same numbers are the existing never-played failure.
        assertEquals(
            TerminalAction.FailNeverPlayed,
            PlaybackContract.terminalEventAction(radio, TerminalEvent.EndReached, 120, playedAbuffers = 0, timeMs = -1, subItems = 0),
        )
    }

    @Test
    fun `only EndReached expands - Error, Stopped and a user stop keep existing behaviour`() {
        assertEquals(TerminalAction.Default,
            PlaybackContract.terminalEventAction(radio, TerminalEvent.Error, 120, 0, -1, subItems = 1))
        assertEquals(TerminalAction.FailNeverPlayed,
            PlaybackContract.terminalEventAction(radio, TerminalEvent.Stopped, 120, 0, -1, subItems = 1))
        assertEquals(TerminalAction.Default,
            PlaybackContract.terminalEventAction(null, TerminalEvent.EndReached, 120, 0, -1, subItems = 1))
    }

    @Test
    fun `nested expansion is capped so a self-referencing playlist fails instead of looping`() {
        val below = PlaybackContract.terminalEventAction(radio, TerminalEvent.EndReached, 120, 0, -1,
            subItems = 1, expansions = MAX_PLAYLIST_EXPANSIONS - 1)
        val at = PlaybackContract.terminalEventAction(radio, TerminalEvent.EndReached, 120, 0, -1,
            subItems = 1, expansions = MAX_PLAYLIST_EXPANSIONS)
        assertEquals(TerminalAction.PlaySubItem, below)
        assertEquals(TerminalAction.FailNeverPlayed, at)
    }

    @Test
    fun `an item that played and then ended normally auto-advances even if it has sub-items`() {
        // An on-demand file libVLC also exposes sub-items for (e.g. chapters) finished playing.
        assertEquals(TerminalAction.Default,
            PlaybackContract.terminalEventAction(library(), TerminalEvent.EndReached, 5_000_000, playedAbuffers = 900, timeMs = 180_000, subItems = 1))
        assertEquals(TerminalAction.Default,
            PlaybackContract.terminalEventAction(radio, TerminalEvent.EndReached, 5_000_000, playedAbuffers = 900, timeMs = 60_000, subItems = 1))
    }

    @Test
    fun `playlist entries with a space, pipe, caret or bare percent are playable (beads_adagio-2jx)`() {
        for (uri in listOf("http://a/x y.mp3", "https://a/s|t", "http://a/s^t", "http://a/100%")) {
            assertTrue(uri, PlaybackContract.isPlayableSubItemUri(uri))
        }
        assertEquals("http://a/x y|z", PlaybackContract.liveStreamUrl("http://a/c", "http://a/c", "http://a/x y|z"))
    }

    @Test
    fun `a playlist entry may only open stream schemes, never local files or descriptors`() {
        for (uri in listOf("http://a/s.mp3", "https://a/s", "rtsp://a/s", "rtmp://a/s", "mms://a/s", "HTTP://a/s")) {
            assertTrue(uri, PlaybackContract.isPlayableSubItemUri(uri))
        }
        for (uri in listOf(null, "", "file:///data/data/com.adagiostream.android/cache/x.mp4", "fd://3",
            "content://x/y", "/sdcard/x.mp3", "smb://h/x", "javascript:alert(1)", "not a uri",
            // dr2 / PR #41 review N3: lookalike and case-variant schemes.
            " http://a", "httpfoo://a", "http/file:///x", "vlc://quit", "FILE:///x")) {
            assertFalse("$uri", PlaybackContract.isPlayableSubItemUri(uri))
        }
    }

    @Test
    fun `time-shift and Cast use the resolved playlist entry once known, http(s) only (beads_adagio-4f3)`() {
        val station = "http://radio.example/station.pls"
        assertEquals(station, PlaybackContract.liveStreamUrl(station, station, null))
        assertEquals("https://cdn.example/live.mp3", PlaybackContract.liveStreamUrl(station, station, "https://cdn.example/live.mp3"))
        assertEquals("http://cdn.example/live", PlaybackContract.liveStreamUrl(station, station, "http://cdn.example/live"))
        // Cast and OkHttp speak only http(s): a non-http entry falls back to the channel URL.
        for (entry in listOf("rtsp://a/s", "mms://a/s", "file:///x", "fd://3", "")) {
            assertEquals(entry, station, PlaybackContract.liveStreamUrl(station, station, entry))
        }
    }

    @Test
    fun `a resolved entry never crosses stations (beads_adagio-4f3 review)`() {
        // play() debounce: _currentChannel is already the new station while the old
        // station's resolved entry is still held — it must not be used for the new one.
        val newStation = "http://radio.example/new.mp3"
        assertEquals(newStation, PlaybackContract.liveStreamUrl(newStation, "http://radio.example/old.pls", "https://cdn.example/old.mp3"))
        // No owner (resolved during on-demand playback) is never used for a station either.
        assertEquals(newStation, PlaybackContract.liveStreamUrl(newStation, null, "https://cdn.example/old.mp3"))
    }

    // ---- terminalGuard (beads_adagio-ir7.2 review S2) ---------------------

    private fun guard(
        retryPending: Boolean = false, isError: Boolean = false, switching: Boolean = false,
        captured: Boolean = false, bufferedFile: Boolean = false, hasMedia: Boolean = true,
    ) = PlaybackContract.terminalGuard(retryPending, isError, switching, captured, bufferedFile, hasMedia)

    @Test
    fun `guard - dedupe wins over every exclusion, exclusions keep existing behaviour`() {
        assertEquals(TerminalGuard.Evaluate, guard())
        assertEquals(TerminalGuard.Ignore, guard(retryPending = true))
        assertEquals(TerminalGuard.Ignore, guard(isError = true))
        assertEquals(TerminalGuard.Ignore, guard(isError = true, switching = true, captured = true, hasMedia = false))
        assertEquals(TerminalGuard.Default, guard(switching = true))
        assertEquals(TerminalGuard.Default, guard(captured = true))
        assertEquals(TerminalGuard.Default, guard(bufferedFile = true))
        assertEquals(TerminalGuard.Default, guard(hasMedia = false))
    }

    /**
     * Runs a libVLC event sequence through guard + contract the way
     * VLCPlayerWrapper does, applying each action's effect on the guard inputs.
     * Returns the non-Default actions taken.
     */
    private fun run(source: PlaybackSource, bytes: Long, played: Boolean, captured: Boolean, vararg events: TerminalEvent): List<TerminalAction> {
        var retryPending = false
        var isError = false
        val taken = mutableListOf<TerminalAction>()
        for (event in events) {
            if (guard(retryPending, isError, captured = captured) != TerminalGuard.Evaluate) continue
            val a = action(source, event, bytes, played)
            when (a) {
                TerminalAction.FailNeverPlayed, TerminalAction.FailPlaybackError -> isError = true
                TerminalAction.RetryZeroBytes -> retryPending = true
                TerminalAction.Default, TerminalAction.PlaySubItem -> Unit
            }
            if (a != TerminalAction.Default) taken += a
        }
        return taken
    }

    @Test
    fun `EndReached then Stopped for one failure acts once`() {
        assertEquals(listOf(TerminalAction.FailNeverPlayed),
            run(library(), 1, played = false, captured = false, TerminalEvent.EndReached, TerminalEvent.Stopped))
        assertEquals(listOf(TerminalAction.RetryZeroBytes),
            run(radio, 0, played = false, captured = false, TerminalEvent.EndReached, TerminalEvent.Stopped))
    }

    @Test
    fun `Error then Stopped for one failure acts once`() {
        assertEquals(listOf(TerminalAction.FailNeverPlayed),
            run(book, 1, played = false, captured = false, TerminalEvent.Error, TerminalEvent.Stopped))
        assertEquals(listOf(TerminalAction.FailPlaybackError),
            run(library(), 1, played = true, captured = false, TerminalEvent.Error, TerminalEvent.Stopped))
    }

    @Test
    fun `EndReached with a focus capture pending does not fail`() {
        assertEquals(TerminalGuard.Default, guard(captured = true))
        assertEquals(emptyList<TerminalAction>(),
            run(library(), 1, played = false, captured = true, TerminalEvent.EndReached, TerminalEvent.Stopped))
    }

    // ---- toggleAction (beads_adagio-ir7.2 review B1) ----------------------

    @Test
    fun `toggle - Error or Idle re-opens on-demand, replays the channel for radio`() {
        for (state in listOf(PlaybackState.Error("x"), PlaybackState.Idle)) {
            assertEquals(ToggleAction.ReopenOnDemand, PlaybackContract.toggleAction(state, library()))
            assertEquals(ToggleAction.ReopenOnDemand, PlaybackContract.toggleAction(state, book))
            assertEquals(ToggleAction.PlayChannel, PlaybackContract.toggleAction(state, radio))
            assertEquals(ToggleAction.PlayChannel, PlaybackContract.toggleAction(state, null))
        }
    }

    @Test
    fun `toggle - Playing pauses, Paused resumes, opening states keep the channel path`() {
        for (source in listOf(library(), book, radio, null)) {
            assertEquals(ToggleAction.Pause, PlaybackContract.toggleAction(PlaybackState.Playing, source))
            assertEquals(ToggleAction.Resume, PlaybackContract.toggleAction(PlaybackState.Paused, source))
            assertEquals(ToggleAction.PlayChannel, PlaybackContract.toggleAction(PlaybackState.Buffering, source))
            assertEquals(ToggleAction.PlayChannel, PlaybackContract.toggleAction(PlaybackState.CatchingUp, source))
        }
    }

    // ---- resumeRoute (beads_adagio-ir7.3 review #1/#2) --------------------

    private fun route(
        state: PlaybackState,
        source: PlaybackSource?,
        casting: Boolean = false,
        hasChannel: Boolean = source is PlaybackSource.Radio,
        capture: Boolean = false,
        played: Boolean = true,
    ) = PlaybackContract.resumeRoute(state, source, casting, hasChannel, capture, played)

    @Test
    fun `resume - on-demand Error while a cast session is connected re-opens locally, never cast-plays`() {
        assertEquals(ResumeRoute.Reopen, route(PlaybackState.Error("x"), library(), casting = true))
        assertEquals(ResumeRoute.Reopen, route(PlaybackState.Error("x"), book, casting = true))
        assertEquals(ResumeRoute.ResumeLocal, route(PlaybackState.Paused, library(), casting = true))
    }

    @Test
    fun `resume - cast owns transport only when a channel is loaded`() {
        for (state in listOf(PlaybackState.Paused, PlaybackState.Error("x"), PlaybackState.Idle)) {
            assertEquals(ResumeRoute.CastPlay, route(state, radio, casting = true))
        }
        assertTrue(PlaybackContract.castOwnsTransport(isCasting = true, hasChannel = true))
        assertFalse(PlaybackContract.castOwnsTransport(isCasting = true, hasChannel = false))
        assertFalse(PlaybackContract.castOwnsTransport(isCasting = false, hasChannel = true))
    }

    @Test
    fun `resume - radio Error replays the channel instead of resuming dead media`() {
        assertEquals(ResumeRoute.PlayChannel, route(PlaybackState.Error("x"), radio))
        assertEquals(ResumeRoute.PlayChannel, route(PlaybackState.Error("x"), radio, played = false))
    }

    @Test
    fun `resume - radio Paused resumes locally, on-demand Idle re-opens`() {
        assertEquals(ResumeRoute.ResumeLocal, route(PlaybackState.Paused, radio))
        assertEquals(ResumeRoute.Reopen, route(PlaybackState.Idle, library()))
        assertEquals(ResumeRoute.Reopen, route(PlaybackState.Paused, library(), played = false))
        assertEquals(ResumeRoute.ResumeLocal, route(PlaybackState.Paused, library()))
    }

    @Test
    fun `resume - an interruption capture wins over reopen and channel replay`() {
        assertEquals(ResumeRoute.FocusPlan, route(PlaybackState.Paused, library(), capture = true))
        assertEquals(ResumeRoute.FocusPlan, route(PlaybackState.Error("x"), radio, capture = true))
    }

    @Test
    fun `resume - Error with no channel and no source falls back to local resume`() {
        assertEquals(ResumeRoute.ResumeLocal, route(PlaybackState.Error("x"), null))
    }

    // ---- timeShiftAfterResume (PR #38 review) ------------------------------

    @Test
    fun `time shift - radio resume adds the pause to the shift (live behaviour unchanged)`() {
        assertEquals(7_000L, PlaybackContract.timeShiftAfterResume(radio, shiftMs = 2_000L, pausedAtMs = 10_000L, nowMs = 15_000L))
        // null = conservative live default, like the rest of the contract.
        assertEquals(5_000L, PlaybackContract.timeShiftAfterResume(null, shiftMs = 0L, pausedAtMs = 10_000L, nowMs = 15_000L))
    }

    @Test
    fun `time shift - on-demand resume never accumulates a shift`() {
        assertEquals(0L, PlaybackContract.timeShiftAfterResume(library(), shiftMs = 0L, pausedAtMs = 10_000L, nowMs = 15_000L))
        assertEquals(0L, PlaybackContract.timeShiftAfterResume(book, shiftMs = 0L, pausedAtMs = 10_000L, nowMs = 15_000L))
        // Nonzero incoming shift passes through unchanged, so "always 0" can't satisfy this test.
        assertEquals(3_000L, PlaybackContract.timeShiftAfterResume(library(), shiftMs = 3_000L, pausedAtMs = 10_000L, nowMs = 15_000L))
        assertEquals(3_000L, PlaybackContract.timeShiftAfterResume(book, shiftMs = 3_000L, pausedAtMs = 10_000L, nowMs = 15_000L))
    }

    @Test
    fun `time shift - not paused leaves the shift alone`() {
        assertEquals(2_000L, PlaybackContract.timeShiftAfterResume(radio, shiftMs = 2_000L, pausedAtMs = 0L, nowMs = 15_000L))
    }

    @Test
    fun `time shift - not paused on-demand leaves the shift alone`() {
        assertEquals(2_000L, PlaybackContract.timeShiftAfterResume(library(), shiftMs = 2_000L, pausedAtMs = 0L, nowMs = 15_000L))
    }

    // ---- sleep-timer pause post (ir7.15.6) -------------------------------

    @Test
    fun `a sleep pause posted for one book does not hold a book started before it ran`() {
        // A's timer fires (pause queued on Main); user starts book B before the post runs.
        val bookB = PlaybackSource.Audiobook("book-2", "Other", null, null, 3600.0, null)
        assertFalse(PlaybackContract.sleepPauseApplies(bookB, book.libraryItemId))
    }

    // Review M (ir7.15.6): a transient loss while the file opens stops the player
    // (a generation bump) and captures it; the queued sleep pause must still drop
    // that capture and hold, or focus regain resumes the book past the sleep timer.
    @Test
    fun `a sleep pause survives a focus-loss stop while the file opens`() {
        val focus = FocusResumeState()
        // sleep pause queued on Main; then the focus loss's opening branch stops + captures
        focus.capture(book, "http://x", 0L, 1.0f, playerStopped = true)
        if (PlaybackContract.sleepPauseApplies(book, book.libraryItemId)) { // the post runs
            focus.cancel() // pause() drops the capture
            focus.holdForSleep()
        }
        assertTrue(focus.sleepHold)
        assertNull(focus.onGain(book, restartAfterMs = 0L).plan) // regain must not resume
    }

    @Test
    fun `a sleep pause posted for the playing book applies`() {
        assertTrue(PlaybackContract.sleepPauseApplies(book, book.libraryItemId))
        assertFalse(PlaybackContract.sleepPauseApplies(radio, book.libraryItemId)) // music/radio took over
        assertFalse(PlaybackContract.sleepPauseApplies(null, book.libraryItemId))
    }

    // ---- session listening timer reset (beads_adagio-5p5; iOS AudioPlayerService) ----

    @Test
    fun `radio listening time resets only when the channel changes`() {
        assertFalse(PlaybackContract.resetsListeningTime(radio, PlaybackSource.Radio(channel))) // retry / replay
        assertTrue(PlaybackContract.resetsListeningTime(radio, PlaybackSource.Radio(TestFixtures.makeChannel(id = "ch-2"))))
        assertTrue(PlaybackContract.resetsListeningTime(null, radio)) // after stop
        assertTrue(PlaybackContract.resetsListeningTime(library(), radio))
    }

    @Test
    fun `library listening time resets on every track start`() {
        assertTrue(PlaybackContract.resetsListeningTime(library(), library()))
        assertTrue(PlaybackContract.resetsListeningTime(radio, library()))
    }

    @Test
    fun `reopening the same item to resume does not reset but a repeat-one loop does`() {
        val same = library()
        assertTrue(PlaybackContract.resetsListeningTime(same, same)) // repeat-one loop / replay: genuine start
        assertFalse(PlaybackContract.resetsListeningTime(same, same, isReopen = true)) // focus Restart / ResumeRoute.Reopen
        assertFalse(PlaybackContract.resetsListeningTime(book, book, isReopen = true))
    }

    @Test
    fun `audiobook listening time carries across files of the same book`() {
        assertFalse(PlaybackContract.resetsListeningTime(book, book.copy(chapterTitle = "Ch 2")))
        assertTrue(PlaybackContract.resetsListeningTime(book, book.copy(libraryItemId = "book-2")))
        assertTrue(PlaybackContract.resetsListeningTime(radio, book))
    }
}
