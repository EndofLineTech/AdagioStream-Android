package com.adagiostream.android.service.download

import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import com.adagiostream.android.util.DebugLogger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Single-drainer queue for Audiobookshelf book/episode downloads
 * (beads_adagio-250) — the ABS counterpart of the Navidrome drainer
 * ([DownloadWorker], beads_adagio-acq).
 *
 * One [AudiobookDownloadWorker] drains every QUEUED `audiobook_downloads` row
 * sequentially and holds ONE dataSync foreground notification for the batch.
 * The old worker-per-book design called `setForeground` in every worker; any
 * worker that started after the app left the foreground hit
 * ForegroundServiceStartNotAllowedException (Android 12+), which was silently
 * swallowed — so the book downloaded invisibly as throttled background work.
 *
 * A `setForeground` failure can still happen when WorkManager itself (re)starts
 * the drainer from the background (retry backoff, process-death resume,
 * network constraint met later) — Android forbids that start. It is logged and
 * the queue keeps downloading without the notification; rows are never dropped.
 *
 * Cancellation: [cancelAndRemove] cancels the record's in-flight transfer
 * (structured — [AudiobookDownloader] deletes its partial file on
 * cancellation) and waits for it to unwind before the caller removes files +
 * row, so a deleted book can't be resurrected by a late upsert. Other rows keep
 * draining.
 */
@Singleton
class AudiobookDownloadQueue @Inject constructor(
    private val dao: AudiobookDownloadDao,
) {
    /** Keyed by (record id, account): each account has its own row (beads_adagio-aqd3). */
    private val inFlight = ConcurrentHashMap<Pair<String, String>, Job>()

    /** Serializes "pick next row + register its job" against [cancelAndRemove]. */
    private val lock = Mutex()

    /**
     * One per (record id, account): its removal against its requests (beads_adagio-grgw). Not [lock]: a cancelled
     * transfer can take a read timeout to unwind, and other items' requests must not wait for that.
     * ponytail: one small Mutex per key ever requested or removed in this process, never dropped; prune if it shows.
     */
    private val keyLocks = ConcurrentHashMap<Pair<String, String>, Mutex>()

    private fun keyLock(recordId: String, accountId: String) = keyLocks.getOrPut(recordId to accountId) { Mutex() }

    /**
     * Runs [request] (a download request for [accountId]'s [recordId]) never in the middle of that row's
     * [cancelAndRemove] (beads_adagio-grgw): otherwise a request between its file delete and its row delete is lost
     * with the row. It waits for the removal, then sees no row and makes a fresh one.
     */
    suspend fun <T> request(recordId: String, accountId: String, request: suspend () -> T): T =
        keyLock(recordId, accountId).withLock { request() }

    /**
     * Cancels [accountId]'s transfer of [recordId] if it's in flight, waits for it to unwind,
     * then runs [remove] (files THEN row). Under the pick lock, so the drainer
     * can't pick the row between the cancel and the removal. Another account's
     * transfer of the same item keeps going (beads_adagio-aqd3).
     *
     * NonCancellable (review M1): callers run in viewModelScope — a screen
     * closed mid-join must not skip [remove], or the row stays DOWNLOADING with
     * its files and the next pass re-downloads the deleted book.
     */
    suspend fun cancelAndRemove(
        recordId: String,
        accountId: String,
        remove: suspend () -> Unit,
    ) = withContext(NonCancellable) {
        keyLock(recordId, accountId).withLock {
            lock.withLock {
                inFlight[recordId to accountId]?.cancelAndJoin()
                remove()
            }
        }
    }

    /**
     * Drains the queue. [notify] is the `setForeground` call — its failure is
     * logged and survived. Returns true if any row failed (caller retries).
     */
    suspend fun drain(
        notify: suspend (String) -> Unit,
        downloadOne: suspend (
            row: AudiobookDownloadEntity,
            progress: suspend (String) -> Unit,
        ) -> AudiobookDownloader.Outcome,
    ): Boolean {
        var foregroundFailureLogged = false
        val safeNotify: suspend (String) -> Unit = { text ->
            try {
                notify(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!foregroundFailureLogged) {
                    foregroundFailureLogged = true
                    DebugLogger.log(
                        "ABS drainer: setForeground failed (${e::class.simpleName}) — downloading without notification",
                        DebugLogger.Category.DOWNLOAD,
                    )
                }
            }
        }
        safeNotify("Starting…")

        // Only one drainer chain runs, so any DOWNLOADING row is stale (process
        // death, network loss). FAILED rows get one fresh attempt per pass —
        // this is what makes the worker's Result.retry() re-attempt them.
        // Terminal failures (hostile id, inactive account) are left alone.
        dao.getAll().forEach { row ->
            val requeue = row.status == DownloadStatus.DOWNLOADING ||
                (row.status == DownloadStatus.FAILED && !row.isTerminallyFailed())
            if (requeue) dao.updateStatus(row.id, row.accountId, DownloadStatus.QUEUED, System.currentTimeMillis())
        }

        val parent = currentCoroutineContext().job
        val attempted = mutableSetOf<Pair<String, String>>()
        var anyFailed = false
        while (true) {
            val (row, label, job) = lock.withLock {
                val queued = dao.getAll()
                    .filter { it.status == DownloadStatus.QUEUED && it.key !in attempted }
                    .sortedBy { it.createdAt }
                val next = queued.firstOrNull() ?: return@withLock null
                attempted += next.key
                val label = "${next.title} (${attempted.size} of ${attempted.size - 1 + queued.size})"
                Triple(next, label, Job(parent).also { inFlight[next.key] = it })
            } ?: break

            safeNotify(label)
            val outcome = try {
                withContext(job) { downloadOne(row) { safeNotify("$label · $it") } }
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive() // drainer itself cancelled → propagate
                null // this record was cancelled via cancelAndRemove
            } catch (e: Exception) {
                // Never strand the row in DOWNLOADING; unless it was deleted meanwhile (beads_adagio-15nb).
                val error = e.message ?: e::class.simpleName
                if (dao.setDownloadStatus(row.id, row.accountId, DownloadStatus.FAILED, error, System.currentTimeMillis()) == 0) {
                    AudiobookDownloader.Outcome.RowGone
                } else {
                    AudiobookDownloader.Outcome.Failed(e)
                }
            } finally {
                job.complete()
                // By identity (review L1): an overlapping drainer may have
                // registered its own job for this row — don't drop its handle.
                inFlight.remove(row.key, job)
            }
            when (outcome) {
                is AudiobookDownloader.Outcome.Failed -> {
                    // A terminal failure (review L2) would only burn retries.
                    if (dao.getById(row.id, row.accountId)?.isTerminallyFailed() != true) anyFailed = true
                    DebugLogger.log("ABS download failed: ${row.id} — ${outcome.cause.javaClass.simpleName}", DebugLogger.Category.DOWNLOAD)
                }
                null -> DebugLogger.log("ABS download cancelled: ${row.id}", DebugLogger.Category.DOWNLOAD)
                AudiobookDownloader.Outcome.Complete -> Unit
                // beads_adagio-cmk6: its row was deleted meanwhile.
                AudiobookDownloader.Outcome.RowGone -> DebugLogger.log("ABS download gone: ${row.id}", DebugLogger.Category.DOWNLOAD)
            }
        }
        DebugLogger.log("ABS drainer done: attempted=${attempted.size} anyFailed=$anyFailed", DebugLogger.Category.DOWNLOAD)
        return anyFailed
    }
}

/** A row's identity: (record id, account) — beads_adagio-aqd3. */
private val AudiobookDownloadEntity.key: Pair<String, String> get() = id to accountId

/** [AudiobookDownloadEntity.error] when the row's account isn't the active ABS account — never retried automatically. */
const val ACCOUNT_UNAVAILABLE_ERROR = "Audiobookshelf account not available"

/**
 * A row that can never download on its own: hostile id, or its account isn't
 * active (re-tapping Download re-queues it). The drainer, its retry mapping
 * and the startup kick all ignore it (review L2).
 */
fun AudiobookDownloadEntity.isTerminallyFailed(): Boolean =
    !DownloadPaths.isSafeRecordId(id) || error == ACCOUNT_UNAVAILABLE_ERROR

/** Work the drainer still owes this row — what the startup kick looks for (beads_adagio-0wj). */
fun AudiobookDownloadEntity.isPendingDownload(): Boolean =
    status == DownloadStatus.QUEUED || status == DownloadStatus.DOWNLOADING ||
        (status == DownloadStatus.FAILED && !isTerminallyFailed())

/** Marks the picked [row] terminally FAILED: its account isn't the active ABS account. Not if it was deleted since. */
internal suspend fun failAccountUnavailable(dao: AudiobookDownloadDao, row: AudiobookDownloadEntity): AudiobookDownloader.Outcome {
    val written = dao.setDownloadStatus(row.id, row.accountId, DownloadStatus.FAILED, ACCOUNT_UNAVAILABLE_ERROR, System.currentTimeMillis())
    if (written == 0) return AudiobookDownloader.Outcome.RowGone
    return AudiobookDownloader.Outcome.Failed(IllegalStateException(ACCOUNT_UNAVAILABLE_ERROR))
}
