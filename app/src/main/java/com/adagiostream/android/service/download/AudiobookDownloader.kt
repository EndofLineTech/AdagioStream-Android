package com.adagiostream.android.service.download

import com.adagiostream.android.service.audiobookshelf.AbsChapter
import com.adagiostream.android.service.audiobookshelf.AbsMediaProgress
import com.adagiostream.android.service.audiobookshelf.placeUserOf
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
    /** The user's progress on the server (`GET /api/me/progress`), kept with the download (beads_adagio-z79a). */
    private val fetchPlace: (suspend () -> AbsMediaProgress?)? = null,
    /** [placeUserOf] the user [fetchPlace] reads for. */
    private val placeUser: String = placeUserOf(null),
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
         * [download]'s row (its record for that account) is gone, deleted: nothing more was written or fetched
         * (beads_adagio-cmk6).
         * Rows are per account (beads_adagio-aqd3), so another account's request never ends a download.
         */
        data object RowGone : Outcome
    }

    /**
     * Downloads (or resumes) the book [libraryItemId] for [accountId], the owner the worker picked it for.
     * Idempotent: an existing manifest is reused so a re-enqueue never re-fetches the plan or files already present.
     *
     * beads_adagio-cmk6: writes only the download fields (status, manifest, files, cover), and the server's place
     * ([savePlace], never over a later own one), and only to
     * [accountId]'s row; if that row was deleted, it stops ([Outcome.RowGone]). Files carry the account in their
     * names (beads_adagio-aqd3), so another account's copy of the same item is never overwritten.
     */
    suspend fun download(libraryItemId: String, accountId: String): Outcome {
        // No row means it was deleted: never made again here (beads_adagio-rsgs); every write below then changes 0 rows.
        if (!DownloadPaths.isSafeRecordId(libraryItemId)) {
            return fail(libraryItemId, accountId, UnsafeDownloadPathException("invalid item id"))
        }
        val existing = dao.getById(libraryItemId, accountId) ?: return Outcome.RowGone
        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.DOWNLOADING, null, now()) == 0) {
            return Outcome.RowGone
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
            if (written == 0) return Outcome.RowGone
        }

        // Cover — best-effort, never fails the book.
        val coverPath = existing.coverPath
        if (fetchCover != null && (coverPath == null || !files.exists(coverPath))) {
            try {
                // Absolute, like every new row (see DownloadFileStore.resolve).
                val coverDest = files.resolve(DownloadPaths.audiobookCoverFileName(accountId, libraryItemId)) ?: error("unresolvable cover")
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
                files.resolve(DownloadPaths.audiobookFileName(accountId, libraryItemId, file.ino, file.ext))
                    ?: throw UnsafeDownloadPathException("unresolvable file ${file.ino}")
            } catch (e: UnsafeDownloadPathException) {
                return fail(libraryItemId, accountId, e)
            }
            // Still there before each fetch (beads_adagio-rsgs): a delete stops it here, not a whole file later. Also
            // shows Downloading again after a re-tap set it back to Queued.
            if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.DOWNLOADING, null, now()) == 0) {
                return Outcome.RowGone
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
            // Per-file persist → process death resumes here. If the row was deleted meanwhile, the delete removes the
            // file by its name.
            if (dao.setFiles(libraryItemId, accountId, encodeManifestFiles(manifest), now()) == 0) return Outcome.RowGone
        }

        savePlace(libraryItemId, accountId)
        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.COMPLETED, null, now()) == 0) {
            return Outcome.RowGone
        }
        sweepOldNames(libraryItemId, manifest, dao, files)
        return Outcome.Complete
    }

    /**
     * beads_adagio-z79a: the server's place, read as the download finishes, so an offline open with no other place
     * starts there and the places it queues don't move the server back. Best-effort: no place read keeps the row's.
     */
    private suspend fun savePlace(libraryItemId: String, accountId: String) {
        val place = try {
            fetchPlace?.invoke()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        val seconds = if (place.isFinished == true) 0.0 else place.currentTime ?: return // finished: starts over, as online
        val at = place.lastUpdate ?: return // ponytail: untimed places (none seen from real servers) are skipped
        dao.setServerPlace(libraryItemId, accountId, placeUser, seconds, at)
    }

    private suspend fun fail(libraryItemId: String, accountId: String, cause: Throwable): Outcome {
        val error = cause.message ?: cause::class.simpleName
        if (dao.setDownloadStatus(libraryItemId, accountId, DownloadStatus.FAILED, error, now()) == 0) return Outcome.RowGone
        return Outcome.Failed(cause)
    }
}

/**
 * Deletes [accountId]'s copy of a book: files + cover + manifest row (files FIRST, then
 * the row — same crash-ordering rationale as [DownloadManager.delete]).
 * Shared by [AudiobookDownloadManager.delete] and tests.
 *
 * Also deletes each file's and the cover's deterministic name (beads_adagio-8no):
 * a cancel between `fetchFile` returning and the per-file upsert, or during the
 * cover fetch, leaves a file the row doesn't point at. Only this account's names
 * (beads_adagio-aqd3): another account's copy of the item, under the old shared
 * names or its own, stays.
 */
suspend fun removeAudiobookDownload(
    libraryItemId: String,
    accountId: String,
    dao: AudiobookDownloadDao,
    files: DownloadFileStore,
) {
    val row = dao.getById(libraryItemId, accountId) ?: return
    val unrecorded = row.manifestFiles().map { f ->
        runCatching { DownloadPaths.audiobookFileName(accountId, libraryItemId, f.ino, f.ext) }.getOrNull()
    } + runCatching { DownloadPaths.audiobookCoverFileName(accountId, libraryItemId) }.getOrNull()
    (row.manifestFiles().map { it.localPath } + row.coverPath + unrecorded)
        .filterNotNull()
        .forEach { files.delete(it) }
    sweepOldNames(libraryItemId, row.manifestFiles(), dao, files)
    dao.deleteById(libraryItemId, accountId)
}

/**
 * beads_adagio-grgw: a download running at the update to per-account names (aqd3) left a partial under the old name,
 * which no row records. Deletes [recordId]'s old file and cover names, each only when no row could own it: not a
 * path any row records (a download from before aqd3 keeps its old names), and not the name any row's download writes
 * now (an old name can read like another download's new one, and a file mid-download is not recorded yet).
 * Old names are never written any more, so nothing can start using one after the check.
 */
internal suspend fun sweepOldNames(
    recordId: String,
    manifest: List<AudiobookDownloadFile>,
    dao: AudiobookDownloadDao,
    files: DownloadFileStore,
) {
    val oldNames = manifest.map { f -> runCatching { DownloadPaths.oldAudiobookFileName(recordId, f.ino, f.ext) }.getOrNull() } +
        runCatching { DownloadPaths.oldAudiobookCoverFileName(recordId) }.getOrNull()
    val owned = dao.getAll().flatMap { row ->
        val rowFiles = row.manifestFiles()
        rowFiles.map { it.localPath } + row.coverPath +
            rowFiles.map { f -> runCatching { DownloadPaths.audiobookFileName(row.accountId, row.id, f.ino, f.ext) }.getOrNull() } +
            runCatching { DownloadPaths.audiobookCoverFileName(row.accountId, row.id) }.getOrNull()
    }.filterNotNull().mapNotNull(files::resolve).toSet()
    oldNames.filterNotNull()
        .filter { name -> files.resolve(name)?.let { it !in owned } == true }
        .forEach { files.delete(it) }
}
