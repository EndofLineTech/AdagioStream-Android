package com.adagiostream.android.service.audiobookshelf

import com.adagiostream.android.service.library.db.AudiobookDownloadEntity

/**
 * A fully-downloaded book, ready for offline playback (beads_adagio-59p.1.6).
 *
 * [timeline] is rebuilt from the persisted download manifest with `file://`
 * content URLs; [currentTime] is the manifest-cached last-known position —
 * offline resume precedence level below the pending sync-queue position.
 */
data class OfflineAudiobook(
    val libraryItemId: String,
    val title: String,
    val author: String?,
    /** Local path of the cached cover image, or null. */
    val coverPath: String?,
    /** Manifest-cached last-known global position (seconds). */
    val currentTime: Double,
    val timeline: AudiobookTimeline,
    /** The account that downloaded it: [currentTime] is that account's place. */
    val accountId: String,
    /** Whose place [currentTime] is, see [AudiobookDownloadEntity.placeUser]: null for one saved before it was kept. */
    val placeUser: String? = null,
    /**
     * When [currentTime] was saved, or null when not known (parity-txt): the row's placeAt (beads_adagio-z79a).
     * ponytail: a place from before v5 has none, so its row's updatedAt, which a later status/cover write also moves:
     * such a place looks newer than it is, so it beats the list place, as before.
     */
    val placeAt: Long? = null,
) {
    /**
     * [currentTime] when it is [user]'s place ([ABSProgressSyncQueue.userOf] of the account playing it), else null: an
     * edit to another user keeps the account, and another user's place is no resume point (beads_adagio-y99u). One
     * with no user is the account's current user's.
     */
    fun placeOf(user: String?): Double? = currentTime.takeIf { placeUser == null || placeUser == placeUserOf(user) }
}

/**
 * What a download keeps of the [user] whose place it has (beads_adagio-y99u): a SHA-256 of it, never the user. No
 * user known: '', which no known user's hash matches.
 */
fun placeUserOf(user: String?): String = user?.let {
    java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) }
}.orEmpty()

/**
 * The [AudiobookPlaybackCoordinator]'s window onto offline downloads —
 * implemented by the download manager, faked in tests (mirrors the
 * `DownloadLocator` seam on the music side).
 */
interface OfflineAudiobookSource {

    /** [accountId]'s copy of the book, if COMPLETE (all files on disk); else null. Never another account's (beads_adagio-aqd3). */
    suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook?

    /**
     * [accountId]'s copy of the episode, if COMPLETE — keyed by the composite
     * (show, episode) download id so it never collides with the show's book id
     * or sibling episodes (bead .2.3).
     */
    suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String): OfflineAudiobook?

    /**
     * Persists the last playback position into the manifest for offline resume.
     * [episodeId] null = book (keyed by libraryItemId); non-null = episode
     * (keyed by the composite (show, episode) id). Only for the account the download belongs to, see
     * [OfflineAudiobook.accountId], and kept as [user]'s, who heard it (beads_adagio-y99u).
     */
    suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double)

    /**
     * Deletes an episode's downloaded copy (files + manifest row). Backs the
     * auto-delete-after-played path (bead .2.3): [accountId]'s copy only, no-op
     * when it has none (beads_adagio-j7t6, aqd3).
     */
    suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String)

    /** Forgets every download's place, keeping the downloads: "Delete All My Data" (beads_adagio-6qq5). */
    suspend fun forgetPlaces()
}
