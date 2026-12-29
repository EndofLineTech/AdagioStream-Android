package com.adagiostream.android.service.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobook
import com.adagiostream.android.service.audiobookshelf.OfflineAudiobookSource
import com.adagiostream.android.service.audiobookshelf.placeUserOf
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.util.DebugLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Download/delete surface for audiobook offline copies (beads_adagio-59p.1.6).
 *
 * This is the injectable seam the library-UI detail screen (parallel branch)
 * wires its download button to at integration time; the storage screen uses it
 * today. Implemented by [AudiobookDownloadManager].
 */
interface AudiobookDownloadActions {

    /**
     * Every account's manifest rows, newest first — the storage screen listing. A screen for one account filters by
     * [AudiobookDownloadEntity.accountId]: each account has its own copy (beads_adagio-aqd3).
     */
    fun observeAll(): Flow<List<AudiobookDownloadEntity>>

    /** [accountId]'s copy of the book [libraryItemId], live; null when it has none (beads_adagio-grgw). */
    fun observeBook(accountId: String, libraryItemId: String): Flow<AudiobookDownloadEntity?>

    /** [accountId]'s downloads of the show [showLibraryItemId]'s episodes, live (beads_adagio-grgw). */
    fun observeShowEpisodes(accountId: String, showLibraryItemId: String): Flow<List<AudiobookDownloadEntity>>

    /**
     * Queues the book for download. [title]/[author] pre-fill the manifest for
     * immediate UI feedback; the worker overwrites them from the server.
     */
    suspend fun download(account: Account, libraryItemId: String, title: String? = null, author: String? = null)

    /** Cancels [accountId]'s in-flight work and removes its files + manifest row; other accounts' copies stay. */
    suspend fun delete(accountId: String, libraryItemId: String)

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

    /**
     * Cancels [accountId]'s in-flight episode work and removes its files + manifest row; other accounts' copies, finished
     * or in flight, stay (beads_adagio-j7t6, aqd3). Also [OfflineAudiobookSource.deleteEpisode].
     */
    suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String)

    /** Cancels and removes every book/episode download of [accountId] — the account is being deleted. */
    suspend fun deleteAllForAccount(accountId: String)

    /** Gives the downloads from before per-account rows to [accountId], the only ABS account (beads_adagio-m4no). */
    suspend fun giveOwnerlessTo(accountId: String)

    /**
     * [accountId] is about to be edited from [user] to another user (beads_adagio-y99u): its places with no user stay
     * [user]'s ([ABSProgressSyncQueue.userOf]; unknown: nobody's). Before the edit is saved, so an edit that fails or
     * is cut short leaves only correctly kept places. Places and files are kept.
     */
    suspend fun keepPlacesWith(accountId: String, user: String?)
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
    /** Lazy: the account manager gives this manager the ownerless downloads. */
    private val accounts: dagger.Lazy<AccountRepository>,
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

    override fun observeAll(): Flow<List<AudiobookDownloadEntity>> = dao.observeAll()

    override fun observeBook(accountId: String, libraryItemId: String): Flow<AudiobookDownloadEntity?> =
        dao.observeDownload(libraryItemId, accountId)

    override fun observeShowEpisodes(accountId: String, showLibraryItemId: String): Flow<List<AudiobookDownloadEntity>> =
        dao.observeRecordsStartingWith(episodeRecordId(showLibraryItemId, ""), accountId)

    // Under the row's request lock (beads_adagio-grgw): a delete of it in progress finishes first.
    override suspend fun download(account: Account, libraryItemId: String, title: String?, author: String?) =
        queue.request(libraryItemId, account.id) { requestBook(account, libraryItemId, title, author) }

    private suspend fun requestBook(account: Account, libraryItemId: String, title: String?, author: String?) {
        val existing = dao.getById(libraryItemId, account.id)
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

    override suspend fun delete(accountId: String, libraryItemId: String) {
        queue.cancelAndRemove(libraryItemId, accountId) { removeOwnCopy(libraryItemId, accountId) }
    }

    /**
     * beads_adagio-15sp: [accountId]'s copy of [recordId] and, when it is the only Audiobookshelf account, the
     * ownerless one kept apart for it (m4no), which would otherwise be given to it at the next account change. The
     * ownerless one goes first: a crash in between leaves the account's own copy, so a delete again finishes the job.
     */
    private suspend fun removeOwnCopy(recordId: String, accountId: String) {
        val soleAbs = accounts.get().accounts.value.singleOrNull { it.type is AccountType.Audiobookshelf }?.id
        if (soleAbs == accountId && dao.getById(recordId, accountId) != null) {
            removeAudiobookDownload(recordId, "", dao, fileStore)
        }
        removeAudiobookDownload(recordId, accountId, dao, fileStore)
    }

    override suspend fun downloadEpisode(
        account: Account,
        showLibraryItemId: String,
        episodeId: String,
        title: String?,
        author: String?,
    ) {
        val recordId = episodeRecordId(showLibraryItemId, episodeId)
        queue.request(recordId, account.id) { // beads_adagio-grgw
            val existing = dao.getById(recordId, account.id)
            if (existing?.status == DownloadStatus.COMPLETED && existing.allFilesPresent(fileStore)) return@request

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
    }

    override suspend fun deleteEpisode(accountId: String, showLibraryItemId: String, episodeId: String) {
        val recordId = episodeRecordId(showLibraryItemId, episodeId)
        queue.cancelAndRemove(recordId, accountId) { removeOwnCopy(recordId, accountId) }
    }

    // beads_adagio-295: otherwise its rows stay QUEUED forever with no account to drain them.
    // NonCancellable like cancelAndRemove (review M1): the account is already gone, a half-done loop strands rows.
    // IO: callers (AccountsViewModel) run on Main and files.delete blocks.
    override suspend fun deleteAllForAccount(accountId: String) = deleteWhere { it.accountId == accountId }

    /** Delete All My Data (beads_adagio-awjr): every account's books and episodes, in flight too. */
    suspend fun deleteAll() = deleteWhere { true }

    private suspend fun deleteWhere(which: (AudiobookDownloadEntity) -> Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        dao.getAll().filter(which).forEach { row ->
            queue.cancelAndRemove(row.id, row.accountId) { removeAudiobookDownload(row.id, row.accountId, dao, fileStore) }
        }
    }

    override suspend fun giveOwnerlessTo(accountId: String) {
        val result = dao.giveOwnerlessTo(accountId)
        if (result.given == 0 && result.kept == 0) return
        // Counts only: no account, login or address.
        DebugLogger.log(
            "Gave ${result.given} earlier ABS downloads to the only ABS account; ${result.kept} kept apart (it has its own copy)",
            DebugLogger.Category.DOWNLOAD,
        )
        if (result.given > 0 && dao.getAll().any { it.isPendingDownload() }) kick()
    }

    // ---- OfflineAudiobookSource -------------------------------------------

    override suspend fun completeBook(accountId: String, libraryItemId: String): OfflineAudiobook? =
        offlineFrom(dao.getById(libraryItemId, accountId), libraryItemId)

    override suspend fun completeEpisode(accountId: String, showLibraryItemId: String, episodeId: String): OfflineAudiobook? =
        offlineFrom(dao.getById(episodeRecordId(showLibraryItemId, episodeId), accountId), showLibraryItemId)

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
            placeUser = row.placeUser,
            placeAt = row.placeAt ?: row.updatedAt,
        )
    }

    override suspend fun savePosition(accountId: String, libraryItemId: String, episodeId: String?, user: String?, seconds: Double) {
        val id = if (episodeId != null) episodeRecordId(libraryItemId, episodeId) else libraryItemId
        dao.updateCurrentTime(id, accountId, placeUserOf(user), seconds, now())
    }

    override suspend fun keepPlacesWith(accountId: String, user: String?) {
        dao.keepPlacesWith(accountId, placeUserOf(user))
    }

    override suspend fun forgetPlaces() = dao.clearPlaces()

    /**
     * Each download's saved cover as a file address, by account and the item the car lists it under: a book's id, or
     * an episode's show (its cover is the show's). Only covers whose file is there (beads_adagio-7jhi).
     */
    fun observeCovers(): Flow<Map<Pair<String, String>, String>> = dao.observeAll().map { rows ->
        rows.mapNotNull { row ->
            val path = row.coverPath?.takeIf(fileStore::exists)?.let(fileStore::resolve) ?: return@mapNotNull null
            (row.accountId to parseRecordId(row.id).first) to File(path).toURI().toString()
        }.toMap()
    }.flowOn(Dispatchers.IO)

    // ---- storage accounting -----------------------------------------------

    /** On-disk size of one book (files + cover), from File.length sums. */
    fun sizeOf(row: AudiobookDownloadEntity): Long =
        row.manifestFiles().sumOf { f -> f.localPath?.let { fileStore.sizeOf(it) } ?: 0L } +
            (row.coverPath?.let { fileStore.sizeOf(it) } ?: 0L)
}
