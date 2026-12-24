package com.adagiostream.android.service.download

import com.adagiostream.android.service.library.db.DownloadDao
import com.adagiostream.android.service.library.db.DownloadEntity
import com.adagiostream.android.service.library.db.DownloadStatus
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * The pure download state-machine driver (baw.6.1).
 *
 * Owns the queued → downloading → completed / failed transitions and byte-range
 * resume. Network, files, time and persistence are all injected seams, so the
 * full lifecycle — including "retry resumes from the stored offset" — is unit
 * tested with fakes; only the real OkHttp/file/WorkManager wiring is device-only.
 *
 * Resume contract: the offset is taken from the **actual bytes on disk**
 * ([DownloadFileStore.sizeOf]), which is also mirrored into
 * [DownloadEntity.resumeOffset]. If the server ignores the Range request (HTTP
 * 200 rather than 206) the partial file is truncated and the download restarts.
 */
class TrackDownloader(
    private val dao: DownloadDao,
    private val source: ByteRangeDownloader,
    private val files: DownloadFileStore,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val onBytes: (suspend (trackId: String, written: Long, total: Long?) -> Unit)? = null,
) {

    companion object {
        private const val BUFFER_SIZE = 64 * 1024
    }

    /**
     * Downloads [trackId] from [url], resuming from any partial file on disk.
     *
     * Idempotent: a track already [DownloadStatus.COMPLETED] with its file present
     * returns [DownloadOutcome.AlreadyComplete] without touching the network.
     */
    suspend fun download(trackId: String, url: String, suffix: String? = null): DownloadOutcome {
        val existing = dao.getById(trackId)
        // New rows store the resolved absolute path (see DownloadFileStore.resolve).
        val path = existing?.localPath ?: try {
            files.resolve(DownloadPaths.trackFileName(trackId, suffix))
                ?: throw UnsafeDownloadPathException("unresolvable name for $trackId")
        } catch (e: UnsafeDownloadPathException) {
            // Terminal: the drainer/startup never re-queue it (isTerminallyFailed).
            upsertProgress(trackId, DownloadStatus.FAILED, 0, existing?.bytesTotal ?: 0, null, UNSAFE_SUFFIX_ERROR, existing?.createdAt ?: now())
            return DownloadOutcome.Failed(0, e)
        }

        // Idempotent short-circuit for completed downloads whose file still exists.
        if (existing?.status == DownloadStatus.COMPLETED && files.exists(path) && files.sizeOf(path) > 0) {
            return DownloadOutcome.AlreadyComplete(path, files.sizeOf(path))
        }

        var offset = files.sizeOf(path)

        // Persist the downloading state, mirroring the resume offset. Only the manager makes rows: one deleted since
        // the drainer listed it (or since it was read here) stays deleted (beads_adagio-gmq0).
        if (!updateIfPresent(trackId, DownloadStatus.DOWNLOADING, offset, existing?.bytesTotal ?: 0, path, null)) {
            return gone(path)
        }

        var total: Long? = existing?.bytesTotal?.takeIf { it > 0 }
        return try {
            val response = try {
                source.open(url, offset)
            } catch (e: RangeNotSatisfiableException) {
                // On-disk bytes at/past the server's size — the local partial
                // can't be trusted (ponytail: could be a complete file whose row
                // lost its status, but integrity is unverifiable) — restart clean.
                files.truncate(path)
                offset = 0
                source.open(url, 0)
            }
            try {
                // Server ignored the Range request — restart from byte 0.
                if (offset > 0 && !response.partial) {
                    files.truncate(path)
                    offset = 0
                }
                total = response.totalBytes ?: total

                val buffer = ByteArray(BUFFER_SIZE)
                var written = offset
                while (true) {
                    val read = response.read(buffer)
                    if (read < 0) break
                    // Don't append once cancelled mid-read (PR #48 review L1).
                    currentCoroutineContext().ensureActive()
                    if (read > 0) {
                        files.append(path, buffer, read)
                        written += read
                        onBytes?.invoke(trackId, written, total)
                    }
                }

                val finalSize = files.sizeOf(path)
                if (!updateIfPresent(trackId, DownloadStatus.COMPLETED, finalSize, total ?: finalSize, path, null)) {
                    return gone(path)
                }
                DownloadOutcome.Completed(path, finalSize, total)
            } finally {
                response.close()
            }
        } catch (e: CancellationException) {
            // Deleted mid-write (beads_adagio-awjr): the last append made a new partial after the delete removed the
            // file. Left there, a later download of the track would resume from it.
            withContext(NonCancellable) { if (dao.getById(trackId) == null) files.delete(path) }
            throw e
        } catch (e: IOException) {
            val onDisk = files.sizeOf(path)
            // NonCancellable (ho3i): an IOException after a cancel must still reach gone(), or the partial stays.
            val present = withContext(NonCancellable) {
                updateIfPresent(trackId, DownloadStatus.FAILED, onDisk, total ?: 0, path, e.message ?: "I/O error")
            }
            if (!present) return gone(path)
            DownloadOutcome.Failed(onDisk, e)
        }
    }

    /** Writes the row only while it is there: a deleted download is not put back (beads_adagio-awjr, as 15nb for books). */
    private suspend fun updateIfPresent(
        id: String,
        status: String,
        resumeOffset: Long,
        bytesTotal: Long,
        localPath: String,
        error: String?,
    ): Boolean = dao.updateProgress(id, status, resumeOffset, bytesTotal, localPath, error, now()) > 0

    /** The row was deleted during the download: its file goes too, also what was written after the delete. */
    private fun gone(path: String): DownloadOutcome {
        files.delete(path)
        return DownloadOutcome.RowGone
    }

    private suspend fun upsertProgress(
        id: String,
        status: String,
        resumeOffset: Long,
        bytesTotal: Long,
        localPath: String?,
        error: String?,
        createdAt: Long,
    ) {
        dao.upsert(
            DownloadEntity(
                id = id,
                status = status,
                localPath = localPath,
                resumeOffset = resumeOffset,
                bytesTotal = bytesTotal,
                error = error,
                createdAt = createdAt,
                updatedAt = now(),
            ),
        )
    }
}

/** Result of a [TrackDownloader.download] attempt. */
sealed interface DownloadOutcome {
    data class Completed(val localPath: String, val bytesWritten: Long, val totalBytes: Long?) : DownloadOutcome
    data class Failed(val bytesOnDisk: Long, val cause: Throwable) : DownloadOutcome
    data class AlreadyComplete(val localPath: String, val bytesOnDisk: Long) : DownloadOutcome

    /** The row was deleted while it downloaded; nothing of it is left. */
    data object RowGone : DownloadOutcome
}
