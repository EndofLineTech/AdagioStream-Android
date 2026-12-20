package com.adagiostream.android.ui.components

import com.adagiostream.android.ui.screens.music.DownloadUiState
import com.adagiostream.android.ui.screens.music.trackDownloadLabel
import org.junit.Assert.assertEquals
import org.junit.Test

/** beads_adagio-h50: TalkBack label wording (matches iOS VoiceOver). */
class A11yLabelsTest {
    @Test fun `move targets by position`() {
        assertEquals(listOf("Move Down" to 1), A11yLabels.moveTargets(0, 2))
        assertEquals(listOf("Move Up" to 0, "Move Down" to 2), A11yLabels.moveTargets(1, 2))
        assertEquals(listOf("Move Up" to 1), A11yLabels.moveTargets(2, 2))
        assertEquals(emptyList<Pair<String, Int>>(), A11yLabels.moveTargets(0, 0))
    }

    @Test fun `download labels name the track`() {
        val t = "So What"
        assertEquals("Download So What", trackDownloadLabel(DownloadUiState.NOT_DOWNLOADED, t))
        assertEquals("Queued — tap to cancel download of So What", trackDownloadLabel(DownloadUiState.QUEUED, t))
        assertEquals("Downloading So What — tap to cancel", trackDownloadLabel(DownloadUiState.DOWNLOADING, t))
        assertEquals("Downloaded — tap to delete So What", trackDownloadLabel(DownloadUiState.COMPLETED, t))
        assertEquals("Download failed — tap to retry So What", trackDownloadLabel(DownloadUiState.FAILED, t))
    }

    @Test fun `play count is spoken as words`() {
        assertEquals("played 1 time", A11yLabels.playedTimes(1))
        assertEquals("played 12 times", A11yLabels.playedTimes(12))
    }

    @Test fun `group header and state`() {
        assertEquals("Sports, 12 channels", A11yLabels.groupHeader("Sports", 12))
        assertEquals("Sports, 1 channel", A11yLabels.groupHeader("Sports", 1))
        assertEquals("Expanded", A11yLabels.expandedState(true))
        assertEquals("Collapsed", A11yLabels.expandedState(false))
        assertEquals("3 of 12 complete", A11yLabels.downloadAllProgress(3, 12))
    }

    @Test fun `base runners`() {
        assertEquals("Bases empty", A11yLabels.baseRunners(false, false, false))
        assertEquals("Bases loaded", A11yLabels.baseRunners(true, true, true))
        assertEquals("Runner on second", A11yLabels.baseRunners(false, true, false))
        assertEquals("Runners on first and third", A11yLabels.baseRunners(true, false, true))
    }

    @Test fun `channel favorite button names the channel and its state`() {
        assertEquals("Add ESPN to favorites", A11yLabels.favoriteChannel("ESPN", false))
        assertEquals("Remove ESPN from favorites", A11yLabels.favoriteChannel("ESPN", true))
        assertEquals("Favorited", A11yLabels.favoritedState(true))
        assertEquals("Not favorited", A11yLabels.favoritedState(false))
    }

    // beads_adagio-ayw: "1:05" is read as a time of day, or as digits.
    @Test fun `clock times are spoken as durations`() {
        assertEquals("Playing, 1 minute 5 seconds", A11yLabels.spokenTimes("Playing \u00B7 1:05"))
        assertEquals("Paused, 0 seconds", A11yLabels.spokenTimes("Paused \u00B7 0:00"))
        assertEquals("Chapter 1 of 2, 4 hours 32 minutes 10 seconds left in book", A11yLabels.spokenTimes("Chapter 1 of 2 \u2022 4:32:10 left in book"))
        assertEquals("1 hour", A11yLabels.spokenTimes("1:00:00"))
        assertEquals("Connection lost", A11yLabels.spokenTimes("Connection lost"))
    }

    @Test fun `running times can change every ten seconds only`() {
        assertEquals("Paused, 1 minute", A11yLabels.spokenTimes("Paused \u00B7 1:09", stepSeconds = 10))
        assertEquals("0 seconds", A11yLabels.spokenTimes("0:09", stepSeconds = 10))
    }

    @Test fun `addresses and versions are not times`() {
        for (text in listOf("1.5:8009", "192.168.1.5:80", "host:8009", "12:345", "1:02:03:04")) {
            assertEquals(text, A11yLabels.spokenTimes(text))
        }
    }

    @Test fun `up next rows say the track or its place`() {
        assertEquals("So What, now playing", A11yLabels.upNext("So What", 0, playing = true))
        assertEquals("So What, track 3", A11yLabels.upNext("So What", 2, playing = false))
    }
}
