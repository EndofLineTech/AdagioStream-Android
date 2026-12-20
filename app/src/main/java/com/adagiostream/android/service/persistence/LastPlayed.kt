package com.adagiostream.android.service.persistence

import com.adagiostream.android.service.navidrome.Track
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Identity of whatever was last playing, persisted so [onPlaybackResumption]
 * (lock screen / Bluetooth / Android Auto reconnecting to a killed process)
 * can rebuild playback (baw.10).
 *
 * Radio keeps the pre-existing shape (just a channel id). Library tracks
 * additionally carry the queue they were playing in + the active index +
 * elapsed position, so resume restarts the exact track at the exact spot
 * with next/prev still working — [Track] is already `@Serializable` and a
 * queue (one album's worth of tracks) is cheap to persist verbatim, so this
 * stores the queue rather than re-deriving it from a bare track id.
 *
 * Books and episodes are only their ids (parity-t68.14): the place comes from the server or the
 * download, and everything else about them may hold the account's token. The account is its id too; null in
 * records from before it was saved.
 */
@Serializable
sealed interface LastPlayed {

    @Serializable
    @SerialName("channel")
    data class Channel(val channelId: String) : LastPlayed

    @Serializable
    @SerialName("library_track")
    data class LibraryTrack(
        val queue: List<Track>,
        val index: Int,
        val positionMs: Long = 0L,
        val albumTitle: String? = null,
    ) : LastPlayed

    @Serializable
    @SerialName("audiobook")
    data class Audiobook(val itemId: String, val accountId: String? = null) : LastPlayed

    @Serializable
    @SerialName("podcast_episode")
    data class PodcastEpisode(val showId: String, val episodeId: String, val accountId: String? = null) : LastPlayed
}
