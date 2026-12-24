package com.adagiostream.android.service.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.library.db.DownloadDao
import com.adagiostream.android.service.library.db.DownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.service.navidrome.Track
import com.adagiostream.android.util.DebugLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Public entry point for offline downloads (baw.6.1, beads_adagio-acq).
 *
 * Writes `queued` rows to the `downloads` table and kicks ONE unique
 * queue-draining [DownloadWorker] (`APPEND_OR_REPLACE` — a running drainer
 * gets a follow-up pass appended, so a row enqueued in the race window where
 * the drainer just saw an empty queue is never stranded). The drainer holds a
 * single foreground notification for the whole batch; a worker per track lost
 * the notification once the app was backgrounded.
 *
 * Owns the delete/cancel ordering (file THEN row). Cancelling in-flight work is
 * row-driven: the drainer aborts the current transfer when it notices the row
 * is gone. The worker resolves the authenticated `download.view` URL itself at
 * run time, so a rotated auth token never strands queued work.
 */
@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadDao: DownloadDao,
    private val libraryRepository: MusicLibraryRepository,
    private val fileStore: DownloadFileStore,
) {

    private val now: () -> Long = { System.currentTimeMillis() }
    private val workManager: WorkManager get() = WorkManager.getInstance(context)

    /** Stops the drainer — a seam so tests run without WorkManager. */
    internal var cancelQueue: () -> Unit = { workManager.cancelUniqueWork(QUEUE_WORK_NAME) }

    companion object {
        /** Single unique work name for the queue-draining worker (beads_adagio-acq). */
        const val QUEUE_WORK_NAME = "downloads-queue"
    }

    /**
     * Queues [track] for download. Caches the track for offline browse, writes the
     * `queued` row, and kicks the drainer. A second tap just rewrites the row —
     * the drainer is idempotent.
     */
    suspend fun enqueue(track: Track) {
        if (upsertQueuedRow(track)) kickWorker()
    }

    /** Bulk enqueue for album/playlist "Download All" — one drainer kick for the batch. */
    suspend fun enqueueAll(tracks: List<Track>) {
        if (tracks.map { upsertQueuedRow(it) }.any { it }) kickWorker()
    }

    /** Retries a failed/paused download — the drainer resumes from the stored offset. */
    suspend fun retry(track: Track) {
        // An empty/hostile id can never download — retry clears the dead row
        // instead (beads_adagio-ir7.9). A completed legacy row is left alone.
        if (!DownloadPaths.isSafeComponent(track.id)) {
            if (downloadDao.getById(track.id)?.status != DownloadStatus.COMPLETED) delete(track.id)
            return
        }
        downloadDao.updateStatus(track.id, DownloadStatus.QUEUED, now())
        kickWorker()
    }

    /**
     * Writes the queued row; an unsafe id is written terminally FAILED instead —
     * unless a COMPLETED row exists, which is left untouched (never hide a good
     * file). Returns true if queued.
     */
    private suspend fun upsertQueuedRow(track: Track): Boolean {
        val safe = DownloadPaths.isSafeComponent(track.id)
        if (safe) libraryRepository.cacheTrackForDownload(track)
        val existing = downloadDao.getById(track.id)
        if (!safe && existing?.status == DownloadStatus.COMPLETED) return false
        downloadDao.upsert(
            DownloadEntity(
                id = track.id,
                status = if (safe) DownloadStatus.QUEUED else DownloadStatus.FAILED,
                localPath = existing?.localPath,
                resumeOffset = existing?.resumeOffset ?: 0,
                bytesTotal = existing?.bytesTotal ?: 0,
                error = if (safe) null else "invalid track id",
                createdAt = existing?.createdAt ?: now(),
                updatedAt = now(),
            ),
        )
        return safe
    }

    private fun kickWorker() {
        workManager.enqueueUniqueWork(
            QUEUE_WORK_NAME,
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            buildRequest(),
        )
    }

    /**
     * Kicks the drainer if any download rows are still pending (beads_adagio-0wj).
     *
     * Called once at app startup. Heals rows stranded when nothing else will
     * kick the drainer: legacy per-track works no-op'd across the
     * beads_adagio-acq update, or a process killed before WorkManager's retry
     * fired. Rows that aren't music tracks are skipped by the drainer itself,
     * so a spurious kick is a fast no-op pass.
     */
    suspend fun resumePendingOnStartup() {
        // FAILED counts as pending: rows the pre-drainer build's workers left
        // FAILED have no retry scheduled anywhere — the drainer re-queues them
        // for one fresh attempt per kick.
        val pending = downloadDao.getByStatus(DownloadStatus.QUEUED) +
            downloadDao.getByStatus(DownloadStatus.DOWNLOADING) +
            downloadDao.getByStatus(DownloadStatus.FAILED).filterNot { it.isTerminallyFailed() }
        DebugLogger.log("Startup: ${pending.size} pending download rows", DebugLogger.Category.DOWNLOAD)
        if (pending.isNotEmpty()) kickWorker()
    }

    /** Cancels an in-flight/queued download and removes the partial file + row (file THEN row). */
    suspend fun cancel(trackId: String) = delete(trackId)

    /**
     * Deletes a download: removes the file FIRST, then the row.
     *
     * Ordering matters — deleting the row first then crashing would orphan the file
     * with nothing pointing at it. File-then-row leaves at worst a row whose file is
     * already gone, which the next access cleans up. If the drainer is mid-transfer
     * on this track it notices the missing row at its next progress checkpoint,
     * aborts, and deletes the re-created partial file.
     */
    suspend fun delete(trackId: String) {
        val row = downloadDao.getById(trackId)
        row?.localPath?.let { fileStore.delete(it) }
        downloadDao.deleteById(trackId)
    }

    /**
     * Deletes every download (storage screen "Delete All", Delete All My Data). The cancel is not waited for: a
     * transfer still unwinding finds its row gone and deletes what it wrote since ([TrackDownloader]).
     *
     * The files go twice (beads_adagio-gmq0): an append landing between the first delete and the row delete re-creates
     * the file, and that transfer's cancel still saw its row and kept it. NonCancellable (ho3i): a caller's scope
     * closing mid-wipe must not leave rows or files behind.
     */
    suspend fun deleteAll() = withContext(Dispatchers.IO + NonCancellable) {
        cancelQueue()
        val paths = downloadDao.getAll().mapNotNull { it.localPath }
        paths.forEach { fileStore.delete(it) }
        downloadDao.deleteAll()
        paths.forEach { fileStore.delete(it) }
    }

    private fun buildRequest() =
        OneTimeWorkRequestBuilder<DownloadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
}

/** Title for a download row whose track is missing/blank (beads_adagio-ir7.9, iOS gnm.5). */
const val UNKNOWN_TRACK_TITLE = "Unknown Track"

fun downloadDisplayTitle(title: String?, id: String): String =
    title?.takeIf { it.isNotBlank() } ?: id.ifBlank { UNKNOWN_TRACK_TITLE }

/** [DownloadEntity.error] for a track whose server suffix can't be a filename — never retried automatically. */
const val UNSAFE_SUFFIX_ERROR = "unsafe suffix"

/** A row that can never download: hostile id or unsafe suffix. Startup and the drainer don't re-queue it. */
fun DownloadEntity.isTerminallyFailed(): Boolean =
    !DownloadPaths.isSafeComponent(id) || error == UNSAFE_SUFFIX_ERROR
