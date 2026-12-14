package com.adagiostream.android.service.metadata

import com.adagiostream.android.model.TrackMetadata

/**
 * Talk-channel ad hold (beads_adagio-ir7.5, iOS parity: qz8). Non-music
 * StellarTunerLog channels keep their last real segment through Spot/Promo
 * cuts instead of falling back to the channel name; music channels still
 * clear. Pure so the decisions are unit-testable with an injected clock.
 */
object SxmAdHold {
    /**
     * ponytail: fixed 15-min ceiling — talk ad breaks very rarely run longer,
     * and idle Perm stretches (Play-by-Play between games) clear after it
     * instead of showing a final score for hours. Tune here if breaks outlast it.
     */
    const val AD_HOLD_LIMIT_MS = 15 * 60 * 1000L

    /** Non-music channel whose last real track is recent enough to hold through an ad cut. */
    fun shouldHold(isNonMusic: Boolean, lastRealSeenMs: Long?, nowMs: Long): Boolean =
        isNonMusic && lastRealSeenMs != null && nowMs - lastRealSeenMs < AD_HOLD_LIMIT_MS

    /**
     * Next channel-list feed: every fetched row, plus each [previous] row the
     * fetch dropped (ad cut) that [shouldHold] keeps, aged by [lastRealSeen].
     * Keys are app channel IDs.
     */
    fun mergeFeed(
        previous: Map<String, TrackMetadata>,
        fetched: Map<String, TrackMetadata>,
        lastRealSeen: Map<String, Long>,
        isNonMusic: (String) -> Boolean,
        nowMs: Long,
    ): Map<String, TrackMetadata> {
        val held = previous.filterKeys {
            it !in fetched && shouldHold(isNonMusic(it), lastRealSeen[it], nowMs)
        }
        return held + fetched
    }
}
