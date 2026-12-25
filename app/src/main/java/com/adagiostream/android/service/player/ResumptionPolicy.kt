package com.adagiostream.android.service.player

import com.adagiostream.android.model.CarResume
import com.adagiostream.android.model.Channel
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.service.persistence.LastPlayed

/**
 * Pure, fully unit-testable routing for Media3's `onPlaybackResumption`
 * callback (baw.10 — fired when a fresh MediaController — lock screen /
 * Bluetooth / Android Auto — reconnects to a session with no active item,
 * e.g. after process death).
 *
 * Before baw.10 the service resolved [LastPlayed] against `accountManager.channels`
 * ONLY, so a paused library (Subsonic) track resumed to nothing or the last
 * radio station. This maps the persisted [LastPlayed] entry to a [Plan] the
 * service can act on directly — mirrors [PlaybackContract]'s pattern of keeping
 * the branch logic itself out of the Android-framework-coupled service class.
 */
object ResumptionPolicy {

    sealed interface Plan {
        data class ResumeChannel(val channel: Channel) : Plan
        data class ResumeLibraryTrack(
            val queue: List<Track>,
            val index: Int,
            val positionMs: Long,
            val albumTitle: String?,
        ) : Plan

        /** A podcast episode of the show [itemId] when [episodeId] is set. Its launcher knows the place. */
        data class ResumeAudiobook(val accountId: String, val itemId: String, val episodeId: String? = null) : Plan
        object NothingToResume : Plan
    }

    /**
     * @param channels the current channel pool to resolve a persisted channel id against.
     * @param hasSubsonicApi whether a Subsonic account/API is currently resolvable —
     *   without it a library track's stream URL can't be built, so resume is a no-op.
     * @param audiobookshelfIds the enabled Audiobookshelf accounts. A book plays only on its own one; a record
     *   without an account, from an earlier version, on the first.
     */
    fun resolve(
        lastPlayed: LastPlayed?,
        channels: List<Channel>,
        hasSubsonicApi: Boolean,
        audiobookshelfIds: List<String> = emptyList(),
        channelId: (String) -> String = { it },
    ): Plan {
        fun account(id: String?) = audiobookshelfIds.firstOrNull { id == null || it == id }
        return when (lastPlayed) {
            null -> Plan.NothingToResume
            is LastPlayed.Audiobook ->
                account(lastPlayed.accountId)?.let { Plan.ResumeAudiobook(it, lastPlayed.itemId) } ?: Plan.NothingToResume
            is LastPlayed.PodcastEpisode ->
                account(lastPlayed.accountId)?.let { Plan.ResumeAudiobook(it, lastPlayed.showId, lastPlayed.episodeId) }
                    ?: Plan.NothingToResume
            is LastPlayed.Channel -> {
                val channel = savedChannel(lastPlayed.channelId, channels, channelId)
                if (channel != null) Plan.ResumeChannel(channel) else Plan.NothingToResume
            }
            is LastPlayed.LibraryTrack -> {
                if (!hasSubsonicApi || lastPlayed.index !in lastPlayed.queue.indices) {
                    Plan.NothingToResume
                } else {
                    Plan.ResumeLibraryTrack(
                        queue = lastPlayed.queue,
                        index = lastPlayed.index,
                        // Paused at the very end (sleep timer, End of track): nothing would play from there.
                        positionMs = lastPlayed.positionMs.takeUnless {
                            val durationMs = (lastPlayed.queue[lastPlayed.index].duration ?: 0) * 1000L
                            durationMs > 0 && it >= durationMs - 1_000
                        } ?: 0L,
                        albumTitle = lastPlayed.albumTitle,
                    )
                }
            }
        }
    }
}

/**
 * iOS's `carPlayResumeDecision`: what the setting wants plays only if nothing at all speaks against it. Without its
 * one-attempt input: [CarConnection.tryResume] makes the one attempt, before any of this is known. [isStartup]: the
 * startup station plays whatever the setting, as on CarPlay connect (beads_adagio-4he5).
 */
internal fun shouldResumeInCar(
    setting: CarResume,
    isStartup: Boolean,
    targetExists: Boolean,
    somethingLoaded: Boolean,
    isInCall: Boolean,
): Boolean = (setting != CarResume.OFF || isStartup) && targetExists && !somethingLoaded && !isInCall
