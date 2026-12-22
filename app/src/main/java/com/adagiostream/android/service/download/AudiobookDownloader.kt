package com.adagiostream.android.service.download

import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.DownloadStatus
import kotlinx.coroutines.CancellationException

/**
 * Audiobook download state-machine driver (beads_adagio-59p.1.6) — the book
 * counterpart of [TrackDownloader].
 *
 * Network is behind two injected seams ([fetchPlan]/[fetchFile], plus the
 * optional [fetchCover]) so the full lifecycle — manifest creation, per-file
 * download, file-granular resume, failure — is unit tested with fakes; only
 * the OkHttp/WorkManager wiring in [AudiobookDownloadWorker] is device-only.
 *
 * Resume contract (file granularity, matching iOS): the manifest is persisted
 * BEFORE any bytes move, each file's `localPath` is written as it completes,
 * and a re-run skips files already present on disk. A partially-written file
 * is deleted on failure so the retry re-fetches it whole.
 */
class AudiobookDownloader(
    private val dao: AudiobookDownloadDao,
    private val files: DownloadFileStore,
    /** Opens a playback session + expanded item and joins them into a [Plan]. */
    private val fetchPlan: suspend (libraryItemId: String) -> Plan,
    /** Streams `GET /api/items/{id}/file/{ino}/download` to [DownloadFileStore] path. */
    private val fetchFile: suspend (file: AudiobookDownloadFile, destPath: String) -> Unit,
    /** Caches the cover image to a local path; null skips cover caching. */
    private val fetchCover: (suspend (destPath: String) -> Unit)? = null,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    /**
     * Everything the manifest needs from the server, captured at download time:
     * session `audioTracks[]` (startOffset/duration) joined with the expanded
     * item's `audioFiles[]` (ino) by index.
     */
    data class Plan(
        val title: String,
        val author: String?,
        val duration: Double?,
        val files: List<AudiobookDownloadFile>,
        val chapters: List<AbsChapter>,
    )

    sealed interface Outcome {
        data object Complete : Outcome
        data class Failed(val cause: Throwable) : Outcome

        /**
         * The row is no longer [download]'s account's (or it is gone): nothing more was written or fetched
         * (beads_adagio-cmk6). It stays QUEUED for its new owner, whose request kicked a pass of its own.
         */
        data object OwnerChanged : Outcome
    }

    /**
     * Downloads (or resumes) the book [libraryItemId] for [accountId], the owner the worker picked it for.
     * Idempotent: an existing manifest is reused so a re-enqueue never re-fetches the plan or files already present.
     *
     * beads_adagio-cmk6: writes only the download fields (status, manifest, files, cover), never the place or the
     * owner, and each write only while [accountId] still owns the row; if another account took it over, it stops
     * ([Outcome.OwnerChanged]) instead of fetching with this account's connection.
     */
    suspend fun download(libraryItemId: String, accountId: String): Outcome {
        // No row means it was deleted: never made again here (beads_adagio-rsgs); every write below then changes 0 rows.
        if (!DownloadPaths.isSafeRecordId(libraryItemId)) {
            return fail(libraryItemId, accountId, UnsafeDownloadPathException("invalid item id"))
        }
        val existing = dao.getById(libraryItemId) ?: return Outcome.OwnerChanged
        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.DOWNLOADING, null, now()) == 0) {
            return Outcome.OwnerChanged
        }

        // Reuse the persisted manifest (resume); fetch the plan only once.
        var manifest = existing.manifestFiles()
        if (manifest.isEmpty()) {
            val plan = try {
                fetchPlan(libraryItemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return fail(libraryItemId, accountId, e)
            }
            if (plan.files.isEmpty()) {
                return fail(libraryItemId, accountId, IllegalStateException("book has no audio files"))
            }
            manifest = plan.files
            val written = dao.setManifest(
                libraryItemId, accountId, plan.title, plan.author, plan.duration,
                encodeManifestFiles(plan.files), encodeManifestChapters(plan.chapters), now(),
            )
            if (written == 0) return Outcome.OwnerChanged
        }

        // Cover — best-effort, never fails the book.
        val coverPath = existing.coverPath
        if (fetchCover != null && (coverPath == null || !files.exists(coverPath))) {
            try {
                // Absolute, like every new row (see DownloadFileStore.resolve).
                val coverDest = files.resolve(DownloadPaths.audiobookCoverFileName(libraryItemId)) ?: error("unresolvable cover")
                fetchCover.invoke(coverDest)
                dao.setCoverPath(libraryItemId, accountId, coverDest, now())
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Cover is cosmetic.
            }
        }

        // Per-file download, skipping files already present (file-granular resume).
        for ((i, file) in manifest.withIndex()) {
            val presentPath = file.localPath
            if (presentPath != null && files.exists(presentPath) && files.sizeOf(presentPath) > 0) continue

            val dest = try {
                files.resolve(DownloadPaths.audiobookFileName(libraryItemId, file.ino, file.ext))
                    ?: throw UnsafeDownloadPathException("unresolvable file ${file.ino}")
            } catch (e: UnsafeDownloadPathException) {
                return fail(libraryItemId, accountId, e)
            }
            // Still this account's before each fetch (beads_adagio-rsgs): a takeover stops it here, not a whole file
            // later. Also shows Downloading again after a same-owner re-tap set it back to Queued.
            if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.DOWNLOADING, null, now()) == 0) {
                return Outcome.OwnerChanged
            }
            try {
                files.delete(dest) // partial from a failed attempt — re-fetch whole
                fetchFile(file, dest)
            } catch (e: CancellationException) {
                files.delete(dest)
                throw e
            } catch (e: Exception) {
                files.delete(dest)
                return fail(libraryItemId, accountId, e)
            }
            manifest = manifest.toMutableList().also { it[i] = file.copy(localPath = dest) }
            // Per-file persist → process death resumes here. The file stays on disk if the owner changed: the new
            // owner's pass fetches it again whole, and deleting the download removes it by its name.
            if (dao.setFiles(libraryItemId, accountId, encodeManifestFiles(manifest), now()) == 0) return Outcome.OwnerChanged
        }

        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.COMPLETED, null, now()) == 0) {
            return Outcome.OwnerChanged
        }
        return Outcome.Complete
    }

    private suspend fun fail(libraryItemId: String, accountId: String, cause: Throwable): Outcome {
        val error = cause.message ?: cause::class.simpleName
        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.FAILED, error, now()) == 0) return Outcome.OwnerChanged
        return Outcome.Failed(cause)
    }
}

/**
 * Deletes a downloaded book's files + cover + manifest row (files FIRST, then
 * the row — same crash-ordering rationale as [DownloadManager.delete]).
 * Shared by [AudiobookDownloadManager.delete] and tests.
 *
 * Also deletes each file's and the cover's deterministic name (beads_adagio-8no):
 * a cancel between `fetchFile` returning and the per-file upsert, or during the
 * cover fetch, leaves a file the row doesn't point at.
 */
suspend fun removeAudiobookDownload(
    libraryItemId: String,
    dao: AudiobookDownloadDao,
    files: DownloadFileStore,
    owner: String? = null,
) {
    val row = dao.getById(libraryItemId) ?: return
    // beads_adagio-j7t6: [owner]'s copy only. Row first, in one statement: a request by another account (which doesn't
    // take the queue lock) has made the row and its files that account's, so they stay.
    // ponytail: dying between the two steps leaves files without a row; space, not data, is lost.
    if (owner != null && dao.deleteByIdOwnedBy(libraryItemId, owner) == 0) return
    val unrecorded = row.manifestFiles().map { f ->
        runCatching { DownloadPaths.audiobookFileName(libraryItemId, f.ino, f.ext) }.getOrNull()
    } + runCatching { DownloadPaths.audiobookCoverFileName(libraryItemId) }.getOrNull()
    (row.manifestFiles().map { it.localPath } + row.coverPath + unrecorded)
        .filterNotNull()
        .forEach { files.delete(it) }
    if (owner == null) dao.deleteById(libraryItemId)
}
