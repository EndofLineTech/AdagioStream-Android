package com.adagiostream.android.service.download

import com.adagiostream.android.service.library.db.DownloadDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production [DownloadLocator] (baw.6.3).
 *
 * Keeps an in-memory snapshot of completed-download paths updated from a Room
 * Flow, so the synchronous [MusicPlaybackCoordinator] play path can answer
 * "is this track downloaded?" without suspending on a DB query.
 */
@Singleton
class RoomDownloadLocator @Inject constructor(
    downloadDao: DownloadDao,
    private val fileStore: DownloadFileStore,
) : DownloadLocator {

    private val snapshot = ConcurrentHashMap<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        scope.launch {
            downloadDao.observeCompleted().collect { rows ->
                // Resolve + containment-check + existence here on IO, not on the
                // play path: a missing file (or the wrong root) must fall back to
                // streaming, never open a dead file:// URI (ir7.9).
                val resolved = rows.mapNotNull { row ->
                    row.localPath?.takeIf(fileStore::exists)?.let(fileStore::resolve)?.let { row.id to it }
                }
                snapshot.clear()
                snapshot.putAll(resolved)
            }
        }
    }

    override fun localPathFor(trackId: String): String? = snapshot[trackId]
}
