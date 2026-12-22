package com.adagiostream.android.service.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.adagiostream.android.model.Account
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobook
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.util.DebugLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Download/delete surface for audiobook offline copies (beads_adagio-59p.1.6).
 *
 * This is the injectable seam the library-UI detail screen (parallel branch)
 * wires its download button to at integration time; the storage screen uses it
 * today. Implemented by [AudiobookDownloadManager].
 */
interface AudiobookDownloadActions {

    /** Live manifest row for one book (null = not downloaded). */
    fun observe(libraryItemId: String): Flow<AudiobookDownloadEntity?>

    /** All manifest rows, newest first — the storage screen listing. */
    fun observeAll(): Flow<List<AudiobookDownloadEntity>>

    /**
     * Queues the book for download. [title]/[author] pre-fill the manifest for
     * immediate UI feedback; the worker overwrites them from the server.
     */
    suspend fun download(account: Account, libraryItemId: String, title: String? = null, author: String? = null)

    /** Cancels any in-flight work and removes files + manifest row. */
    suspend fun delete(libraryItemId: String)

    /** Live manifest row for one episode (null = not downloaded). */
    fun observeEpisode(showLibraryItemId: String, episodeId: String): Flow<AudiobookDownloadEntity?>

    /**
     * Queues one podcast episode for download (bead .2.3). Reuses the book
     * manifest/worker — one episode = one file — under a composite record id so
     * it never collides with the show's book id or a sibling episode.
     */
    suspend fun downloadEpisode(
        account: Account,
        showLibraryItemId: String,
        episodeId: String,
        title: String? = null,
        author: String? = null,
    )

    /** Cancels any in-flight episode work and removes its files + manifest row. */
    suspend fun deleteEpisode(showLibraryItemId: String, episodeId: String)

    /** Cancels and removes every book/episode download of [accountId] — the account is being deleted. */
    suspend fun deleteAllForAccount(accountId: String)
}

/**
 * Public entry point for audiobook offline downloads — the book counterpart of
 * [DownloadManager]. Writes QUEUED manifest rows and kicks ONE unique
 * queue-draining [AudiobookDownloadWorker] (beads_adagio-250, `APPEND_OR_REPLACE`
 * like the Navidrome drainer — a running drainer gets a follow-up pass
 * appended, so a row queued as the drainer finishes is never stranded). The
 * worker skips files already on disk, so re-enqueue = file-granular resume.
 *
 * Also the [OfflineAudiobookSource] backing the playback coordinator's
 * offline path: timeline reconstruction from the manifest + position cache.
 */
@Singleton
class AudiobookDownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: AudiobookDownloadDao,
    private val fileStore: DownloadFileStore,
    private val queue: AudiobookDownloadQueue,
) : AudiobookDownloadActions, OfflineAudiobookSource {

    private val now: () -> Long = { System.currentTimeMillis() }
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** Drainer kick — a seam so tests run without WorkManager. */
    internal var kick: () -> Unit = { kickDrainer(workManager) }

    companion object {
        /** Input key of legacy per-book work requests (pre-drainer); the drainer itself has no input. */
        const val KEY_ITEM_ID = "libraryItemId"

        /** Single unique work name for the ABS queue drainer (beads_adagio-250). */
        const val QUEUE_WORK_NAME = "absdownloads-queue"

        fun kickDrainer(workManager: WorkManager) {
            workManager.enqueueUniqueWork(
                QUEUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<AudiobookDownloadWorker>()
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .setRequiresStorageNotLow(true) // GB-scale books
                            .build(),
                    )
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
                    .build(),
            )
        }

        /** Inverse of [episodeRecordId]: (libraryItemId, episodeId?) — a book's record id is its item id. */
        fun parseRecordId(recordId: String): Pair<String, String?> {
            val parts = recordId.split(':')
            return if (parts.size == 3 && parts[0] == "episode") parts[1] to parts[2] else recordId to null
        }

        /**
         * Composite manifest/work id for a downloaded episode (bead .2.3, iOS
         * parity `AudiobookDownloadRecord.episodeRecordID`). The `episode:`
         * prefix + both ids keep it collision-free against book ids (which are
         * bare library-item ids) and sibling episodes of the same show.
         */
        fun episodeRecordId(showLibraryItemId: String, episodeId: String): String =
            "episode:$showLibraryItemId:$episodeId"
    }

    // ---- AudiobookDownloadActions -----------------------------------------

    override fun observe(libraryItemId: String): Flow<AudiobookDownloadEntity?> =
        dao.observeById(libraryItemId)

    override fun observeAll(): Flow<List<AudiobookDownloadEntity>> = dao.observeAll()

    override suspend fun download(account: Account, libraryItemId: String, title: String?, author: String?) {
        val existing = dao.getById(libraryItemId)
        if (existing?.status == DownloadStatus.COMPLETED && existing.allFilesPresent(fileStore)) return

        // Stub row for immediate UI feedback; the worker fills/overwrites the
        // manifest from the playback session. Preserves an existing manifest so
        // re-enqueue resumes at file granularity.
        // beads_adagio-cmk6: never writes back a place it read.
        dao.insertOrRequestDownload(
            AudiobookDownloadEntity(
                id = libraryItemId,
                accountId = account.id,
                title = title ?: "Audiobook",
                author = author,
                status = DownloadStatus.QUEUED,
                createdAt = now(),
                updatedAt = now(),
            ),
        )
        kick()
    }

    /**
     * Kicks the drainer if any row is still pending (review M2, the ABS mirror
     * of [DownloadManager.resumePendingOnStartup] / beads_adagio-0wj). Called
     * once at app startup: heals rows stranded after a chain ended in
     * `Result.failure()`, rows appended behind a failing retry, and
     * process-death leftovers — nothing else would kick the drainer for them.
     */
    suspend fun resumePendingOnStartup() {
        val pending = dao.getAll().count { it.isPendingDownload() }
        DebugLogger.log("Startup: $pending pending ABS download rows", DebugLogger.Category.DOWNLOAD)
        if (pending > 0) kick()
    }

    override suspend fun delete(libraryItemId: String) {
        queue.cancelAndRemove(libraryItemId) { removeAudiobookDownload(libraryItemId, dao, fileStore) }
    }

    override fun observeEpisode(showLibraryItemId: String, episodeId: String): Flow<AudiobookDownloadEntity?> =
        dao.observeById(episodeRecordId(showLibraryItemId, episodeId))

    override suspend fun downloadEpisode(
        account: Account,
        showLibraryItemId: String,
        episodeId: String,
        title: String?,
        author: String?,
    ) {
        val recordId = episodeRecordId(showLibraryItemId, episodeId)
        val existing = dao.getById(recordId)
        if (existing?.status == DownloadStatus.COMPLETED && existing.allFilesPresent(fileStore)) return

        dao.insertOrRequestDownload( // beads_adagio-cmk6
            AudiobookDownloadEntity(
                id = recordId,
                accountId = account.id,
                title = title ?: "Episode",
                author = author,
                status = DownloadStatus.QUEUED,
                createdAt = now(),
                updatedAt = now(),
            ),
        )
        kick()
    }

    override suspend fun deleteEpisode(showLibraryItemId: String, episodeId: String) {
        val recordId = episodeRecordId(showLibraryItemId, episodeId)
        queue.cancelAndRemove(recordId) { removeAudiobookDownload(recordId, dao, fileStore) }
    }

    // beads_adagio-j7t6: accounts can share an episode id, and the row is the one copy on the device. Only its owner's
    // finish deletes it; a blank owner never matches, so a row we can't place is kept. One check, under the queue lock
    // and before the cancel: another owner's in-flight download (a takeover) keeps going. Requests don't take that
    // lock, so the removal checks the owner again as it deletes the row.
    override suspend fun deleteEpisodeOwnedBy(accountId: String, showLibraryItemId: String, episodeId: String) {
        val recordId = episodeRecordId(showLibraryItemId, episodeId)
        queue.cancelAndRemove(recordId, onlyIf = { dao.getById(recordId)?.accountId == accountId }) {
            removeAudiobookDownload(recordId, dao, fileStore, owner = accountId)
        }
    }

    // beads_adagio-295: otherwise its rows stay QUEUED forever with no account to drain them.
    // NonCancellable like cancelAndRemove (review M1): the account is already gone, a half-done loop strands rows.
    // IO: callers (AccountsViewModel) run on Main and files.delete blocks.
    override suspend fun deleteAllForAccount(accountId: String) = withContext(NonCancellable + Dispatchers.IO) {
        dao.getAll().filter { it.accountId == accountId }.forEach { row ->
            queue.cancelAndRemove(row.id) { removeAudiobookDownload(row.id, dao, fileStore) }
        }
    }

    // ---- OfflineAudiobookSource -------------------------------------------

    override suspend fun completeBook(libraryItemId: String): OfflineAudiobook? =
        offlineFrom(dao.getById(libraryItemId), libraryItemId)

    override suspend fun completeEpisode(showLibraryItemId: String, episodeId: String): OfflineAudiobook? =
        offlineFrom(dao.getById(episodeRecordId(showLibraryItemId, episodeId)), showLibraryItemId)

    /**
     * Builds an [OfflineAudiobook] from a complete manifest row. [playItemId] is
     * the id the coordinator plays under — the show's library-item id for an
     * episode (so progress keys by show+episode), the book id for a book —
     * NOT the composite record id.
     */
    private fun offlineFrom(row: AudiobookDownloadEntity?, playItemId: String): OfflineAudiobook? {
        if (row == null || !row.allFilesPresent(fileStore)) return null
        return OfflineAudiobook(
            libraryItemId = playItemId,
            title = row.title,
            author = row.author,
            coverPath = row.coverPath?.takeIf { fileStore.exists(it) }?.let(fileStore::resolve),
            currentTime = row.currentTime,
            timeline = row.offlineTimeline(fileStore),
            accountId = row.accountId,
        )
    }

    override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, seconds: Double) {
        val id = if (episodeId != null) episodeRecordId(libraryItemId, episodeId) else libraryItemId
        dao.updateCurrentTime(id, accountId, seconds, now())
    }

    override suspend fun forgetPlaces() = dao.clearPlaces()

    // ---- storage accounting -----------------------------------------------

    /** On-disk size of one book (files + cover), from File.length sums. */
    fun sizeOf(row: AudiobookDownloadEntity): Long =
        row.manifestFiles().sumOf { f -> f.localPath?.let { fileStore.sizeOf(it) } ?: 0L } +
            (row.coverPath?.let { fileStore.sizeOf(it) } ?: 0L)
}
