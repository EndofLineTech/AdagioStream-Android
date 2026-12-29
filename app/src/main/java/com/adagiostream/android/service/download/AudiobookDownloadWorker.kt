package com.adagiostream.android.service.download

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.audiobookshelf.placeUserOf
import com.adagiostream.android.service.library.db.AudiobookDownloadDao
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.persistence.PersistenceService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Queue-draining audiobook/episode download worker (beads_adagio-59p.1.6,
 * rearchitected as a single drainer in beads_adagio-250 — the ABS mirror of
 * [DownloadWorker]/beads_adagio-acq). ONE instance drains every QUEUED
 * `audiobook_downloads` row via [AudiobookDownloadQueue], holding a single
 * dataSync foreground notification for the whole batch.
 *
 * WorkManager survives process death; on re-run the persisted manifest lets
 * [AudiobookDownloader] skip files already on disk (file-granular resume).
 *
 * The API comes from the shared [AudiobookshelfApiProvider] (review B2): one
 * auth instance per account means a worker 401 and a foreground 401 coalesce
 * through the same refresh mutex instead of racing the rotating refresh
 * token, and the provider never persists a cleared pair — a background
 * definitive failure can't brick the account.
 *
 * ponytail: books download sequentially (the old design ran one worker per
 * book in parallel) — the trade for one coherent foreground notification,
 * same as the Navidrome drainer.
 */
class AudiobookDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AudiobookDownloadWorkerEntryPoint {
        fun persistenceService(): PersistenceService
        fun audiobookshelfApiProvider(): AudiobookshelfApiProvider
        fun okHttpClient(): OkHttpClient
        fun audiobookDownloadDao(): AudiobookDownloadDao
        fun fileStore(): DownloadFileStore
        fun audiobookDownloadQueue(): AudiobookDownloadQueue
        fun progressSyncQueue(): ABSProgressSyncQueue
    }

    companion object {
        private const val NOTIFICATION_ID = 4202
        private const val MAX_ATTEMPTS = 5
        private const val BUFFER_SIZE = 64 * 1024

        /** Legacy per-book request (pre-drainer): its input carries the item id. */
        internal fun isLegacyRequest(input: Data): Boolean =
            input.getString(AudiobookDownloadManager.KEY_ITEM_ID) != null

        /** Retry a pass with failures, bounded by [MAX_ATTEMPTS] per chain. */
        internal fun resultFor(anyFailed: Boolean, runAttemptCount: Int): Result = when {
            !anyFailed -> Result.success()
            runAttemptCount + 1 < MAX_ATTEMPTS -> Result.retry()
            else -> Result.failure()
        }

        /**
         * Drains the queue for the active ABS account (PR #48 review R3).
         * [loadAccountsOrEmpty][PersistenceService.loadAccountsOrEmpty] returns an empty
         * list on ANY error (Keystore/decrypt, I/O), so a null [activeId]/[api] is
         * not proof the account is gone: retry (bounded) WITHOUT draining, so
         * no row is re-queued or terminally failed. A row is marked terminal
         * only when the mismatch is certain — another account is active.
         */
        internal suspend fun drainActive(
            activeId: String?,
            api: AudiobookshelfApi?,
            queue: AudiobookDownloadQueue,
            dao: AudiobookDownloadDao,
            runAttemptCount: Int,
            notify: suspend (String) -> Unit,
            download: suspend (AudiobookDownloadEntity, AudiobookshelfApi, suspend (String) -> Unit) -> AudiobookDownloader.Outcome,
        ): Result {
            if (activeId == null || api == null) return resultFor(anyFailed = true, runAttemptCount)
            val anyFailed = queue.drain(notify) { row, progress ->
                if (row.accountId != activeId) {
                    failAccountUnavailable(dao, row)
                } else {
                    download(row, api, progress)
                }
            }
            return resultFor(anyFailed, runAttemptCount)
        }

        internal suspend fun copyBody(input: java.io.InputStream, dest: String, files: DownloadFileStore) {
            files.delete(dest)
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                // Delete-mid-download cancels this worker — stop writing at the next
                // chunk so a cancelled book can't resurrect files after cleanup.
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                coroutineContext.ensureActive() // cancelled during the blocking read (review L1)
                if (read > 0) files.append(dest, buffer, read)
            }
        }
    }

    override suspend fun doWork(): Result {
        // Legacy per-book request (pre-drainer, input carries the item id) that
        // survived an app update: running it would race the drainer on the same
        // row/files. Its row is still QUEUED/DOWNLOADING/FAILED, so hand it to
        // the drainer — this kick is the trigger that drains it.
        if (isLegacyRequest(inputData)) {
            AudiobookDownloadManager.kickDrainer(WorkManager.getInstance(applicationContext))
            return Result.success()
        }

        val deps = EntryPointAccessors.fromApplication(
            applicationContext,
            AudiobookDownloadWorkerEntryPoint::class.java,
        )
        val dao = deps.audiobookDownloadDao()

        // Resolve accounts from disk (survives process death). A row must belong
        // to the ACTIVE ABS account — the shared provider serves exactly that one.
        val accounts = deps.persistenceService().loadAccountsOrEmpty()
        val active = accounts.firstOrNull { it.isEnabled && it.type is AccountType.Audiobookshelf }
        val activeId = active?.id
        // B2: the SAME shared API instance the UI/coordinator use, so concurrent
        // 401s coalesce through one refresh mutex (no rotation race).
        val api = deps.audiobookshelfApiProvider().apiFrom(accounts)

        return drainActive(
            activeId = activeId,
            api = api,
            queue = deps.audiobookDownloadQueue(),
            dao = dao,
            runAttemptCount = runAttemptCount,
            notify = { setForeground(foregroundInfo(it)) },
        ) { row, activeApi, progress ->
            downloadRecord(deps, activeApi, active!!, row.id, progress) // drainActive: row.accountId == active.id
        }
    }

    private suspend fun downloadRecord(
        deps: AudiobookDownloadWorkerEntryPoint,
        api: AudiobookshelfApi,
        account: Account,
        recordId: String,
        progress: suspend (String) -> Unit,
    ): AudiobookDownloader.Outcome {
        // Episode: itemId is the SHOW's library-item id (the /play + /file URLs
        // use it); the manifest row is keyed by the composite record id.
        val (itemId, episodeId) = AudiobookDownloadManager.parseRecordId(recordId)
        val files = deps.fileStore()
        var fileCount = 0
        var fileDone = 0
        val downloader = AudiobookDownloader(
            dao = deps.audiobookDownloadDao(),
            files = files,
            fetchPlan = {
                val plan = if (episodeId != null) {
                    fetchEpisodePlan(api, itemId, episodeId, deps.persistenceService().deviceId())
                } else {
                    fetchPlan(api, itemId, deps.persistenceService().deviceId())
                }
                plan.also { fileCount = it.files.size }
            },
            fetchFile = { file, dest ->
                fileDone++
                progress("File $fileDone of ${maxOf(fileCount, fileDone)}")
                streamToStore(api, api.fileDownloadUrl(itemId, file.ino)?.toString(), dest, files)
            },
            fetchCover = { dest ->
                val coverUrl = api.coverUrl(itemId, width = 800)?.toString()
                    ?: throw IOException("no cover url")
                streamPlain(deps.okHttpClient(), coverUrl, dest, files)
            },
            fetchPlace = { api.getProgress(itemId, episodeId) }, // beads_adagio-z79a
            placeUser = placeUserOf(deps.progressSyncQueue().userOf(account)),
        )
        return downloader.download(recordId, account.id)
    }

    /**
     * Opens a playback session (files + global offsets, mirror of iOS: the
     * manifest comes from the session at download time), joins `audioTracks[]`
     * with the expanded item's `audioFiles[]` by index for the download `ino`,
     * then closes the session — it was opened purely for enumeration.
     */
    private suspend fun fetchPlan(
        api: AudiobookshelfApi,
        itemId: String,
        deviceId: String,
    ): AudiobookDownloader.Plan {
        val session = api.openPlaybackSession(itemId, deviceId = deviceId)
        session.id.takeIf { it.isNotEmpty() }?.let { api.closeSession(it) }
        val item = api.getItem(itemId)
        val inoByIndex = item.media?.audioFiles.orEmpty().associateBy({ it.index }, { it.ino })
        val files = session.audioTracks.orEmpty().mapNotNull { track ->
            val ino = inoByIndex[track.index]?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            AudiobookDownloadFile(
                index = track.index,
                ino = ino,
                startOffset = track.startOffset,
                duration = track.duration,
                ext = track.contentUrl.substringAfterLast('/').substringAfterLast('.', "").takeIf { it.length in 1..5 },
            )
        }
        return AudiobookDownloader.Plan(
            title = session.displayTitle ?: session.mediaMetadata?.title ?: "Audiobook",
            author = session.mediaMetadata?.displayAuthor,
            duration = session.duration,
            files = files,
            chapters = session.chapters.orEmpty(),
        )
    }

    /**
     * Episode plan (bead .2.3): a podcast episode is a single file. Open the
     * episode's play session for the file's global offset/duration, then read
     * the episode's `audioFile.ino` off the expanded show for the download URL.
     */
    private suspend fun fetchEpisodePlan(
        api: AudiobookshelfApi,
        showId: String,
        episodeId: String,
        deviceId: String,
    ): AudiobookDownloader.Plan {
        val session = api.openPlaybackSession(showId, episodeId = episodeId, deviceId = deviceId)
        session.id.takeIf { it.isNotEmpty() }?.let { api.closeSession(it) }
        val item = api.getItem(showId)
        val episode = item.media?.episodes?.firstOrNull { it.id == episodeId }
        val ino = episode?.audioFile?.ino?.takeIf { it.isNotEmpty() }
        val track = session.audioTracks.orEmpty().firstOrNull()
        val files = if (ino != null) {
            listOf(
                AudiobookDownloadFile(
                    index = track?.index ?: 0,
                    ino = ino,
                    startOffset = track?.startOffset ?: 0.0,
                    duration = track?.duration ?: episode.duration ?: 0.0,
                    ext = track?.contentUrl?.substringAfterLast('/')?.substringAfterLast('.', "")?.takeIf { it.length in 1..5 },
                ),
            )
        } else {
            emptyList()
        }
        return AudiobookDownloader.Plan(
            title = episode?.title ?: session.displayTitle ?: "Episode",
            author = item.media?.metadata?.title ?: session.mediaMetadata?.title,
            duration = episode?.duration ?: session.duration,
            files = files,
            chapters = emptyList(), // podcast episode: single file, no chapters
        )
    }

    /** Streams an authed (Bearer, 401-refresh) GET to the file store. */
    private suspend fun streamToStore(
        api: AudiobookshelfApi,
        url: String?,
        dest: String,
        files: DownloadFileStore,
    ) {
        if (url == null) throw IOException("unresolvable download url")
        val response = api.auth.execute(Request.Builder().url(url).get().build())
        response.use { resp ->
            if (resp.code !in 200..299) throw IOException("HTTP ${resp.code}")
            copyBody(resp.body.byteStream(), dest, files)
        }
    }

    /** Streams a plain GET (token-in-query cover URL) to the file store. */
    private suspend fun streamPlain(client: OkHttpClient, url: String, dest: String, files: DownloadFileStore) {
        client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            if (resp.code !in 200..299) throw IOException("HTTP ${resp.code}")
            copyBody(resp.body.byteStream(), dest, files)
        }
    }

    private fun foregroundInfo(progressText: String): ForegroundInfo =
        downloadForegroundInfo(applicationContext, NOTIFICATION_ID, "Downloading audiobook", progressText)
}
