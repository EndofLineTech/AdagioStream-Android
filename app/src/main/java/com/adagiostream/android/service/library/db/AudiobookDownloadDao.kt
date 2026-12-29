package com.adagiostream.android.service.library.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * DAO for the `audiobook_downloads` manifest table (beads_adagio-59p.1.6).
 *
 * Flow queries back the reactive UI (download button + storage screen);
 * suspend queries back the worker and offline-playback lookups.
 */
@Dao
interface AudiobookDownloadDao {

    /** [accountId]'s copy of [id]: every account has its own (beads_adagio-aqd3). */
    @Query("SELECT * FROM audiobook_downloads WHERE id = :id AND accountId = :accountId")
    suspend fun getById(id: String, accountId: String): AudiobookDownloadEntity?

    @Query("SELECT * FROM audiobook_downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<AudiobookDownloadEntity>>

    /** [accountId]'s copy of [id], live: the detail screen's button (beads_adagio-grgw). */
    @Query("SELECT * FROM audiobook_downloads WHERE id = :id AND accountId = :accountId")
    fun observeDownload(id: String, accountId: String): Flow<AudiobookDownloadEntity?>

    /**
     * [accountId]'s rows whose id starts with [prefix], live: one show's episodes (beads_adagio-grgw). substr, not
     * LIKE: ids may hold `_` and `%`, which LIKE reads as wildcards.
     */
    @Query("SELECT * FROM audiobook_downloads WHERE accountId = :accountId AND substr(id, 1, length(:prefix)) = :prefix")
    fun observeRecordsStartingWith(prefix: String, accountId: String): Flow<List<AudiobookDownloadEntity>>

    @Query("SELECT * FROM audiobook_downloads")
    suspend fun getAll(): List<AudiobookDownloadEntity>

    /**
     * Only when the download is [accountId]'s: its place is that account's (beads_adagio-7ro9), and [placeUser]'s, the
     * user who heard it (beads_adagio-y99u).
     */
    @Query(
        "UPDATE audiobook_downloads SET currentTime = :seconds, placeUser = :placeUser, placeAt = :updatedAt, updatedAt = :updatedAt " +
            "WHERE id = :id AND accountId = :accountId",
    )
    suspend fun updateCurrentTime(id: String, accountId: String, placeUser: String, seconds: Double, updatedAt: Long)

    /**
     * [accountId]'s places with no user (saved before v4) become [placeUser]'s, the account's user before an edit to
     * another one (beads_adagio-y99u). Places, rows and files are kept. Safe to repeat.
     */
    @Query("UPDATE audiobook_downloads SET placeUser = :placeUser WHERE accountId = :accountId AND placeUser IS NULL")
    suspend fun keepPlacesWith(accountId: String, placeUser: String): Int

    /**
     * The user's place on the server at download time (beads_adagio-z79a), [placeUser]'s, read at [at] (its
     * `lastUpdate`): an offline open with no other place starts there, not at 0. Not over a later place of the same
     * user's (a place with no user is the account's current user's). A place from before v5 has no placeAt, so its time
     * is the row's updatedAt, which this download's own writes just moved to now: such a place is always kept.
     */
    @Query(
        """UPDATE audiobook_downloads SET currentTime = :seconds, placeUser = :placeUser, placeAt = :at
        WHERE id = :id AND accountId = :accountId AND NOT (
            (placeUser IS NULL OR placeUser = :placeUser) AND currentTime > 0 AND COALESCE(placeAt, updatedAt) >= :at
        )""",
    )
    suspend fun setServerPlace(id: String, accountId: String, placeUser: String, seconds: Double, at: Long): Int

    /** "Delete All My Data": every place goes, the downloads stay (beads_adagio-6qq5). */
    @Query("UPDATE audiobook_downloads SET currentTime = 0, placeAt = NULL")
    suspend fun clearPlaces()

    /** UPDATE, not upsert: never resurrects a row deleted concurrently. */
    @Query("UPDATE audiobook_downloads SET status = :status, updatedAt = :updatedAt WHERE id = :id AND accountId = :accountId")
    suspend fun updateStatus(id: String, accountId: String, status: String, updatedAt: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(record: AudiobookDownloadEntity)

    /**
     * A download request (beads_adagio-cmk6), one statement so a place saved meanwhile is never rolled back.
     * [accountId]'s own row only: another account's copy is never touched (beads_adagio-aqd3). A complete one with
     * all its files never gets here (the manager returns first).
     */
    @Query(
        """UPDATE audiobook_downloads SET status = '${DownloadStatus.QUEUED}', error = NULL, updatedAt = :updatedAt
        WHERE id = :id AND accountId = :accountId""",
    )
    suspend fun requestDownload(id: String, accountId: String, updatedAt: Long)

    /**
     * A tap on Download (beads_adagio-rsgs): [stub] if its account has no row yet, then [requestDownload] for that
     * account. One transaction, so a delete in between can't leave the tap doing nothing.
     */
    @Transaction
    suspend fun insertOrRequestDownload(stub: AudiobookDownloadEntity) {
        insertIfAbsent(stub)
        requestDownload(stub.id, stub.accountId, stub.updatedAt)
    }

    // The downloader's writes (beads_adagio-cmk6): download fields only, never currentTime, and only to [accountId]'s
    // row. 0 rows changed = the row is gone (deleted): stop.

    @Query("UPDATE audiobook_downloads SET status = :status, error = :error, updatedAt = :updatedAt WHERE id = :id AND accountId = :accountId")
    suspend fun setDownloadStatus(id: String, accountId: String, status: String, error: String?, updatedAt: Long): Int

    @Query(
        """UPDATE audiobook_downloads SET title = :title, author = :author, duration = :duration,
            filesJson = :filesJson, chaptersJson = :chaptersJson, updatedAt = :updatedAt
        WHERE id = :id AND accountId = :accountId""",
    )
    suspend fun setManifest(
        id: String, accountId: String, title: String, author: String?, duration: Double?,
        filesJson: String, chaptersJson: String, updatedAt: Long,
    ): Int

    @Query("UPDATE audiobook_downloads SET filesJson = :filesJson, updatedAt = :updatedAt WHERE id = :id AND accountId = :accountId")
    suspend fun setFiles(id: String, accountId: String, filesJson: String, updatedAt: Long): Int

    @Query("UPDATE audiobook_downloads SET coverPath = :coverPath, updatedAt = :updatedAt WHERE id = :id AND accountId = :accountId")
    suspend fun setCoverPath(id: String, accountId: String, coverPath: String, updatedAt: Long): Int

    /**
     * beads_adagio-m4no: rows from before aqd3 have no owner, so no account sees them. Gives each to [accountId] as
     * it is (files, cover and place stay; paths are recorded, not derived from the owner). OR IGNORE: one whose item
     * [accountId] already has its own row of is skipped, so that row is never overwritten and the ownerless one stays.
     * One transaction: a failure changes nothing, and a second run gives nothing more.
     */
    @Transaction
    suspend fun giveOwnerlessTo(accountId: String): OwnerlessResult =
        OwnerlessResult(given = giveOwnerlessRows(accountId), kept = countOwnerless())

    @Query("UPDATE OR IGNORE audiobook_downloads SET accountId = :accountId WHERE TRIM(accountId) = ''")
    suspend fun giveOwnerlessRows(accountId: String): Int

    @Query("SELECT COUNT(*) FROM audiobook_downloads WHERE TRIM(accountId) = ''")
    suspend fun countOwnerless(): Int

    /** [accountId]'s copy only; another account's copy of [id] stays (beads_adagio-aqd3). */
    @Query("DELETE FROM audiobook_downloads WHERE id = :id AND accountId = :accountId")
    suspend fun deleteById(id: String, accountId: String)
}

/** What [AudiobookDownloadDao.giveOwnerlessTo] did: rows given, and ownerless rows kept because the account had its own. */
data class OwnerlessResult(val given: Int, val kept: Int)
