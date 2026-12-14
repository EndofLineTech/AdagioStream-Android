package com.adagiostream.android.service.metadata

import com.adagiostream.android.model.TrackMetadata
import com.adagiostream.android.service.metadata.SxmAdHold.AD_HOLD_LIMIT_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure ad-hold decisions (beads_adagio-ir7.5, iOS parity: SXMAdHoldTests).
 */
class SxmAdHoldTest {

    private val now = 10_000_000L
    private val talk = TrackMetadata(artist = "Host", title = "Segment")
    private val song = TrackMetadata(artist = "Artist", title = "Song")
    private val nonMusic = setOf("talk")

    @Test
    fun `non-music channel holds within the limit`() {
        assertTrue(SxmAdHold.shouldHold(isNonMusic = true, lastRealSeenMs = now - 60_000L, nowMs = now))
    }

    @Test
    fun `music channel never holds`() {
        assertFalse(SxmAdHold.shouldHold(isNonMusic = false, lastRealSeenMs = now, nowMs = now))
    }

    @Test
    fun `no real track seen yet means no hold`() {
        assertFalse(SxmAdHold.shouldHold(isNonMusic = true, lastRealSeenMs = null, nowMs = now))
    }

    @Test
    fun `hold expires at the limit`() {
        assertFalse(SxmAdHold.shouldHold(true, now - AD_HOLD_LIMIT_MS, now))
        assertTrue(SxmAdHold.shouldHold(true, now - AD_HOLD_LIMIT_MS + 1, now))
    }

    @Test
    fun `feed holds non-music row and clears music row during spot`() {
        val previous = mapOf("talk" to talk, "music" to song)
        val seen = mapOf("talk" to now - 30_000L, "music" to now - 30_000L)

        val merged = SxmAdHold.mergeFeed(previous, emptyMap(), seen, { it in nonMusic }, now)

        assertEquals(mapOf("talk" to talk), merged)
    }

    @Test
    fun `fetched rows replace held rows`() {
        val next = TrackMetadata(artist = "Host", title = "Next segment")
        val merged = SxmAdHold.mergeFeed(
            mapOf("talk" to talk),
            mapOf("talk" to next),
            mapOf("talk" to now - 30_000L),
            { it in nonMusic },
            now,
        )
        assertEquals(mapOf("talk" to next), merged)
    }

    @Test
    fun `feed hold clears once the limit passes`() {
        val merged = SxmAdHold.mergeFeed(
            mapOf("talk" to talk),
            emptyMap(),
            mapOf("talk" to now - AD_HOLD_LIMIT_MS),
            { it in nonMusic },
            now,
        )
        assertTrue(merged.isEmpty())
    }

    // MARK: - Stale feed rows (beads_adagio-ir7.7)

    @Test
    fun `drops feed rows the feed has not confirmed within the limit`() {
        val rows = mapOf("fresh" to song, "old" to talk, "unseen" to song)
        val seen = mapOf("fresh" to now - AD_HOLD_LIMIT_MS + 1, "old" to now - AD_HOLD_LIMIT_MS)

        assertEquals(mapOf("fresh" to song), SxmAdHold.dropStaleFeedRows(rows, seen, now))
    }
}
