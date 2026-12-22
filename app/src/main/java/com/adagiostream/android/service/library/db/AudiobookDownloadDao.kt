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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: AudiobookDownloadEntity)

    @Query("SELECT * FROM audiobook_downloads WHERE id = :id")
    suspend fun getById(id: String): AudiobookDownloadEntity?

    @Query("SELECT * FROM audiobook_downloads WHERE id = :id")
    fun observeById(id: String): Flow<AudiobookDownloadEntity?>

    @Query("SELECT * FROM audiobook_downloads ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<AudiobookDownloadEntity>>

    @Query("SELECT * FROM audiobook_downloads")
    suspend fun getAll(): List<AudiobookDownloadEntity>

    /** Only when the download is [accountId]'s: its place is that account's (beads_adagio-7ro9). */
    @Query("UPDATE audiobook_downloads SET currentTime = :seconds, updatedAt = :updatedAt WHERE id = :id AND accountId = :accountId")
    suspend fun updateCurrentTime(id: String, accountId: String, seconds: Double, updatedAt: Long)

    /** "Delete All My Data": every place goes, the downloads stay (beads_adagio-6qq5). */
    @Query("UPDATE audiobook_downloads SET currentTime = 0")
    suspend fun clearPlaces()

    /** UPDATE, not upsert: never resurrects a row deleted concurrently. */
    @Query("UPDATE audiobook_downloads SET status = :status, updatedAt = :updatedAt WHERE id = :id")
    suspend fun updateStatus(id: String, status: String, updatedAt: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(record: AudiobookDownloadEntity)

    /**
     * A download request (beads_adagio-cmk6), one statement so a place saved meanwhile is never rolled back.
     * Another account takes it over and starts from 0 (beads_adagio-odkb), a COMPLETED one with a missing file too:
     * only the active account can ask, so it must be downloaded for that one. The old owner's place is still in its
     * progress queue / on its server. A complete one with all its files never gets here (the manager returns first).
     */
    @Query(
        """UPDATE audiobook_downloads SET
            currentTime = CASE WHEN accountId = :accountId THEN currentTime ELSE 0 END,
            accountId = :accountId,
            status = '${DownloadStatus.QUEUED}', error = NULL, updatedAt = :updatedAt
        WHERE id = :id""",
    )
    suspend fun requestDownload(id: String, accountId: String, updatedAt: Long)

    /**
     * A tap on Download (beads_adagio-rsgs): [stub] if there's no row yet, then [requestDownload] for its account.
     * One transaction, so a delete in between can't leave the tap doing nothing.
     */
    @Transaction
    suspend fun insertOrRequestDownload(stub: AudiobookDownloadEntity) {
        insertIfAbsent(stub)
        requestDownload(stub.id, stub.accountId, stub.updatedAt)
    }

    // The downloader's writes (beads_adagio-cmk6): download fields only, never currentTime or accountId, and only
    // while [accountId] still owns the row. 0 rows changed = the owner changed (or the row is gone): stop.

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

    @Query("DELETE FROM audiobook_downloads WHERE id = :id")
    suspend fun deleteById(id: String)

    /** 0 = the row is gone or another account owns it now (beads_adagio-j7t6). */
    @Query("DELETE FROM audiobook_downloads WHERE id = :id AND accountId = :accountId")
    suspend fun deleteByIdOwnedBy(id: String, accountId: String): Int
}
