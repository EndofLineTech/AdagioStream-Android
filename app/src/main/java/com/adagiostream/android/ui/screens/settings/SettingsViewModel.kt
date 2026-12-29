package com.adagiostream.android.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.BuildConfig
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.model.AppSettings
import com.adagiostream.android.model.AppearanceMode
import com.adagiostream.android.model.ArtworkDisplayMode
import com.adagiostream.android.model.AutoSourceOrder
import com.adagiostream.android.model.CarResume
import com.adagiostream.android.model.CarResumeStation
import com.adagiostream.android.model.Channel
import com.adagiostream.android.model.ChannelGroup
import com.adagiostream.android.model.PlaybackState
import com.adagiostream.android.model.SXMMetadataSource
import com.adagiostream.android.model.SortMode
import com.adagiostream.android.model.ChannelGroupingMode
import com.adagiostream.android.model.TextSizeMode
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.ABSProgressSyncQueue
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.download.AudiobookDownloadManager
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeEndBehavior
import com.adagiostream.android.service.audiobookshelf.PodcastEpisodeOrder
import com.adagiostream.android.service.download.DownloadManager
import com.adagiostream.android.service.library.MusicLibraryRepository
import com.adagiostream.android.service.metadata.ESPNScoreService
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.service.persistence.AccountStorageException
import com.adagiostream.android.service.persistence.StoredDataUnreadableException
import com.adagiostream.android.service.persistence.exportedFavoriteName
import com.adagiostream.android.service.persistence.favoriteId
import com.adagiostream.android.service.player.VLCPlayerWrapper
import com.adagiostream.android.service.playlist.CustomPlaylistManager
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.format.DateTimeFormatter
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val persistenceService: PersistenceService,
    private val accountManager: AccountManager,
    private val vlcPlayerWrapper: VLCPlayerWrapper,
    private val espnScoreService: ESPNScoreService,
    private val downloadManager: DownloadManager,
    private val musicLibraryRepository: MusicLibraryRepository,
    private val progressQueue: ABSProgressSyncQueue,
    private val books: AudiobookPlaybackCoordinator,
    private val audiobookDownloads: AudiobookDownloadManager,
    private val imageLoader: coil3.ImageLoader,
) : ViewModel() {

    private val _settings = MutableStateFlow(persistenceService.loadSettingsSync())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    /** [_settings] as last loaded or handed to [save]: what differs from it is what the user changed. */
    private var unchanged = _settings.value
    private val diffJson = Json { encodeDefaults = true }

    private val _settingsSaveError = MutableStateFlow<String?>(null)
    val settingsSaveError: StateFlow<String?> = _settingsSaveError.asStateFlow()

    val accountCount: StateFlow<Int> = accountManager.accounts
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /** Whether a Subsonic/Navidrome account is configured (baw.7.1) — gates the
     * Android Auto browse-order setting, which is meaningless without one. */
    val hasSubsonicAccount: StateFlow<Boolean> = accountManager.accounts
        .map { accounts -> accounts.any { it.isEnabled && it.type is AccountType.Subsonic } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Whether an Audiobookshelf account is configured (beads_adagio-59p.2.1)
     * — gates the podcast episode-order setting, meaningless without one. */
    val hasAudiobookshelfAccount: StateFlow<Boolean> = accountManager.accounts
        .map { accounts -> accounts.any { it.isEnabled && it.type is AccountType.Audiobookshelf } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val channelCount: StateFlow<Int> = accountManager.channels
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val rawChannelGroupInventory = accountManager.rawChannelGroupInventory
    val sxmChannelGroups = accountManager.sxmChannelGroups
    val sxmSelectionSaveError = accountManager.sxmSelectionSaveError


    val bitrateKbps: StateFlow<Float> = vlcPlayerWrapper.bitrateKbps
    val playbackState: StateFlow<PlaybackState> = vlcPlayerWrapper.playbackState

    /** As iOS (Accounts & Channels, startup stream): the Favorites list, so hidden groups' favourites are left out (parity-ex5). */
    val favoriteChannels: StateFlow<List<Channel>> = accountManager.favorites
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val favoritesCount: StateFlow<Int> = favoriteChannels
        .map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private val _debugLogSize = MutableStateFlow(DebugLogger.logFileSize())
    val debugLogSize: StateFlow<String> = _debugLogSize.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = persistenceService.loadSettings()
            _settings.value = loaded // the buffer comes clamped from PersistenceService
            unchanged = _settings.value
            DebugLogger.isEnabled = loaded.debugLoggingEnabled
            if (loaded.espnPollingIntervalSeconds == 0) {
                espnScoreService.setPollingEnabled(false)
            } else {
                espnScoreService.livePollIntervalMs = loaded.espnPollingIntervalSeconds * 1000L
            }
        }
    }

    init {
        // beads_adagio-fgnl: the stored ones are renamed by AccountManager; not a change of the user's to save.
        viewModelScope.launch {
            accountManager.renamedChannelIds.collect { ids ->
                if (ids.isEmpty()) return@collect
                fun AppSettings.renamed() = copy(
                    startupStreamID = startupStreamID?.let { ids[it] ?: it },
                    carResumeStation = carResumeStation?.let { it.copy(id = ids[it.id] ?: it.id) },
                )
                _settings.value = _settings.value.renamed()
                unchanged = unchanged.renamed()
            }
        }
    }

    fun reloadSettings() {
        viewModelScope.launch {
            _settings.value = persistenceService.loadSettings()
            unchanged = _settings.value
        }
    }

    fun retrySettingsSave() {
        save()
    }

    fun clearSettingsSaveError() {
        _settingsSaveError.value = null
    }

    fun updateBufferDuration(seconds: Int) {
        val clamped = seconds.coerceIn(AppSettings.BUFFER_SECONDS)
        _settings.value = _settings.value.copy(bufferDurationSeconds = clamped)
        vlcPlayerWrapper.updateBufferDuration(clamped)
        save()
    }

    /** Applies the next time a station starts. */
    fun updateSaveAudioWhenPaused(enabled: Boolean) {
        _settings.value = _settings.value.copy(saveAudioWhenPaused = enabled)
        vlcPlayerWrapper.saveAudioWhenPaused = enabled
        save()
    }

    fun updateAppearanceMode(mode: AppearanceMode) {
        _settings.value = _settings.value.copy(appearanceMode = mode)
        save()
    }

    fun updateTextSizeMode(mode: TextSizeMode) {
        _settings.value = _settings.value.copy(textSizeMode = mode)
        save()
    }

    fun updateArtworkDisplayMode(mode: ArtworkDisplayMode) {
        _settings.value = _settings.value.copy(artworkDisplayMode = mode)
        save()
    }

    fun updateSortMode(mode: SortMode) {
        _settings.value = _settings.value.copy(sortMode = mode)
        accountManager.updateSortMode(mode)
        save()
    }

    fun updateGroupSortMode(mode: SortMode) {
        _settings.value = _settings.value.copy(groupSortMode = mode)
        accountManager.updateGroupSortMode(mode)
        save()
    }

    fun updateSortPrefixes(prefixes: List<String>) {
        _settings.value = _settings.value.copy(sortPrefixes = prefixes)
        accountManager.updateSortPrefixes(prefixes)
        save()
    }

    /** Switch SXM metadata source (beads_adagio-59p.3.1); re-matches and resumes the live channel. */
    fun updateSxmMetadataSource(source: SXMMetadataSource) {
        if (_settings.value.sxmMetadataSource == source) return
        _settings.value = _settings.value.copy(sxmMetadataSource = source)
        save()
        // Pass the source directly — save() persists async, so reading it back
        // from disk here could race and re-match against the old source.
        accountManager.sxmSourceChanged(source)
    }

    fun updateSxmChannelGroups(groupNames: Set<String>) {
        viewModelScope.launch {
            accountManager.updateSxmChannelGroups(groupNames)
        }
    }

    fun toggleSxmChannelGroup(groupName: String) {
        accountManager.requestToggleSxmChannelGroup(groupName)
    }

    fun clearSxmSelectionSaveError() {
        accountManager.clearSxmSelectionSaveError()
    }

    fun retrySxmSelectionMigration() {
        accountManager.retrySxmSelectionMigration()
    }

    fun retrySxmChannelGroupInventory() {
        viewModelScope.launch {
            accountManager.retrySxmChannelGroupInventory()
        }
    }

    /** SXM now-playing poll interval (beads_adagio-59p.3.2); restarts an active poll. */
    fun updateSxmPollInterval(seconds: Int) {
        _settings.value = _settings.value.copy(sxmPollIntervalSeconds = seconds)
        accountManager.sxmPollIntervalSeconds = seconds
        accountManager.sxmPollIntervalChanged()
        save()
    }

    /** Whether a live ESPN game outranks SXM track metadata (beads_adagio-59p.3.3). */
    fun updatePreferLiveScores(enabled: Boolean) {
        _settings.value = _settings.value.copy(preferLiveScoresOverMetadata = enabled)
        save()
    }

    fun updateEspnPollingInterval(seconds: Int) {
        _settings.value = _settings.value.copy(espnPollingIntervalSeconds = seconds)
        accountManager.espnPollingIntervalSeconds = seconds
        if (seconds == 0) {
            espnScoreService.setPollingEnabled(false)
        } else {
            espnScoreService.livePollIntervalMs = seconds * 1000L
            espnScoreService.setPollingEnabled(true)
        }
        save()
    }

    fun updateChannelGroupingMode(mode: ChannelGroupingMode) {
        _settings.value = _settings.value.copy(channelGroupingMode = mode)
        accountManager.updateGroupingMode(mode)
        save()
    }

    fun updateDebugLogging(enabled: Boolean) {
        _settings.value = _settings.value.copy(debugLoggingEnabled = enabled)
        DebugLogger.isEnabled = enabled
        save()
    }

    /**
     * Marks the one-time "We Reorganized" tip as seen (beads_adagio-15x.4) so
     * [MainScreen] stops showing it after the next settings reload.
     */
    fun markTabReorgTipSeen() {
        _settings.value = _settings.value.copy(hasSeenTabReorgTip = true)
        save()
    }

    /** Android Auto browse-root section order (baw.7.1), Subsonic-only setting. */
    fun updateAutoSourceOrder(order: AutoSourceOrder) {
        _settings.value = _settings.value.copy(autoSourceOrder = order)
        save()
    }

    /** Podcast episode list order (beads_adagio-59p.2.1), ABS-only setting. */
    fun updatePodcastEpisodeSortOrder(order: PodcastEpisodeOrder) {
        _settings.value = _settings.value.copy(podcastEpisodeSortOrder = order)
        save()
    }

    /** Podcast episode end behavior (beads_adagio-59p.2.2), ABS-only setting. */
    fun updatePodcastEpisodeEndBehavior(behavior: PodcastEpisodeEndBehavior) {
        _settings.value = _settings.value.copy(podcastEpisodeEndBehavior = behavior)
        save()
    }

    /** Auto-delete a downloaded episode after it finishes (beads_adagio-59p.2.3), ABS-only. */
    fun updateAutoDeleteEpisodeAfterPlayed(enabled: Boolean) {
        _settings.value = _settings.value.copy(autoDeleteEpisodeAfterPlayed = enabled)
        save()
    }

    /**
     * Toggles Offline Mode (baw.12): the Music tab shows only downloaded
     * tracks and fires no network browse/search requests.
     */
    fun updateOfflineMode(enabled: Boolean) {
        _settings.value = _settings.value.copy(offlineMode = enabled)
        save()
    }

    fun clearDebugLogs() {
        DebugLogger.clearLogs()
        _debugLogSize.value = DebugLogger.logFileSize()
    }

    fun refreshDebugLogSize() {
        _debugLogSize.value = DebugLogger.logFileSize()
    }

    fun updateStartupStream(channelId: String?) {
        _settings.value = _settings.value.copy(startupStreamID = channelId)
        save()
    }

    /** Android Auto's On Reconnect (parity-t68.14). */
    fun updateCarResume(mode: CarResume) {
        _settings.value = _settings.value.copy(carResume = mode)
        save()
    }

    fun updateCarResumeStation(channel: Channel?) {
        _settings.value = _settings.value.copy(carResumeStation = channel?.let { CarResumeStation(it.id, it.name) })
        save()
    }

    /** What the station picker lists: the groups of the Channels tab. */
    val stationGroups: StateFlow<List<ChannelGroup>> = accountManager.groupsWithCustom

    val channels: StateFlow<List<Channel>> = accountManager.channels
    val accountsRetrying: StateFlow<Boolean> = accountManager.accountsRetrying

    fun reloadChannels() {
        viewModelScope.launch {
            accountManager.loadAllChannels()
        }
    }

    // Here, not in the screen, which a rotation recreates: it must not start again after Stop.
    private var hasAttemptedStartupStream = false

    fun playStartupStream() {
        if (hasAttemptedStartupStream) return
        val streamId = _settings.value.startupStreamID?.let(accountManager::channelId) ?: return
        val channel = accountManager.channels.value.find { it.id == streamId }
        // beads_adagio-6xcy: its account may be the one being retried; the one attempt waits for it.
        if (channel == null && accountManager.accountsRetrying.value) return
        hasAttemptedStartupStream = true
        if (channel == null) return
        vlcPlayerWrapper.playStartupStation(channel, accountManager.listWithoutTap(channel))
    }

    fun clearAllFavorites() {
        viewModelScope.launch {
            accountManager.clearAllFavorites()
        }
    }

    private val _isExporting = MutableStateFlow(false)
    val isExporting: StateFlow<Boolean> = _isExporting.asStateFlow()

    private val _exportJson = MutableStateFlow<String?>(null)
    val exportJson: StateFlow<String?> = _exportJson.asStateFlow()

    fun clearExportJson() {
        _exportJson.value = null
    }

    private val _exportError = MutableStateFlow<String?>(null)
    /** Why there is no export: one without what can't be read would look complete. */
    val exportError: StateFlow<String?> = _exportError.asStateFlow()

    fun clearExportError() {
        _exportError.value = null
    }

    private val _dataDeleted = MutableStateFlow(false)
    val dataDeleted: StateFlow<Boolean> = _dataDeleted.asStateFlow()

    private val _deleteError = MutableStateFlow<String?>(null)
    val deleteError: StateFlow<String?> = _deleteError.asStateFlow()

    fun clearDeleteError() {
        _deleteError.value = null
    }

    fun clearDataDeleted() {
        _dataDeleted.value = false
    }

    /**
     * A channel's name for the export: the name its channel had, and before tkxx a shared stream could be named with
     * its address, login included (p1bk, iOS 879a exportableChannelName), and a share's default name is its host.
     * Any address or host shape (`://`, `@`, [hostShape]) exports as "Shared Stream", as a host can hold a per-user
     * token (63ba). The saved name is not changed.
     * ponytail: a login typed into a name with no address shape can't be told apart; needs the stream address saved with it.
     */
    private fun exportedChannelName(name: String): String =
        if ("://" in name || '@' in name || hostShape.matches(name.trim())) SHARED_STREAM else name

    /**
     * A group name for the export: By Provider groups are account names, By Source ones `account — group`
     * (AccountManager.groupKey), each account name as [exportedAccountName]; else [exportedChannelName]. As iOS
     * DataExportService.exportedGroupName.
     */
    private fun exportedGroupName(name: String, accounts: List<Account>): String {
        accounts.firstOrNull { it.name == name }?.let { return exportedAccountName(it) }
        // The longest, as one account's name can start another's.
        val source = accounts.filter { name.startsWith(it.name + SOURCE_SEPARATOR) }.maxByOrNull { it.name.length }
            ?: return exportedChannelName(name).let { whole ->
                // A leftover "X — G" of a deleted or renamed account: X scrubbed as a channel name (host, login).
                if (whole != name || SOURCE_SEPARATOR !in name) whole
                else exportedChannelName(name.substringBefore(SOURCE_SEPARATOR)) + SOURCE_SEPARATOR +
                    exportedChannelName(name.substringAfter(SOURCE_SEPARATOR))
            }
        return exportedAccountName(source) + SOURCE_SEPARATOR + exportedChannelName(name.drop(source.name.length + SOURCE_SEPARATOR.length))
    }

    /** A favourite for the export: its channel's name and its account's [exportedAccountName], never an ID or address. */
    private fun exportedFavoriteOf(entry: String, channels: Map<String, Channel>, accounts: Map<String, Account>): JsonObject {
        val channel = channels[favoriteId(entry)]
        val lines = entry.split('\n')
        val name = when {
            channel != null -> channel.name
            // Not loaded, as an account that is off may not be: named from what finds it again (AccountManager.channelFinder).
            lines.size >= 5 && !entry.startsWith('\u0000') -> lines[4]
            '\n' in entry && !entry.startsWith('\u0000') -> "(channel from a disabled account)"
            else -> exportedFavoriteName(entry)
        }
        val account = accounts[channel?.accountId ?: favoriteId(entry).substringBefore(':')]
        return buildJsonObject {
            put("channelName", JsonPrimitive(exportedChannelName(name)))
            account?.let { put("accountName", JsonPrimitive(exportedAccountName(it))) }
        }
    }

    fun exportMyData() {
        _isExporting.value = true
        _exportError.value = null
        viewModelScope.launch {
            try {
                val prettyJson = Json {
                    prettyPrint = true
                    encodeDefaults = true
                }
                accountManager.storedAccountsProblem()?.let { _exportError.value = it; return@launch }
                val accounts = accountManager.accounts.value
                val stored = persistenceService.loadForExport()
                // From the file, as on iOS: also those of accounts that are off or failed to load.
                // By channel ID since beads_adagio-bxtw, from the loaded channels; one of an account that is off is named from its
                // stored finder (parity-0l4). Exported as channel and
                // account name only (parity-a41): no ID, no host, so never a login or a token in a host.
                val byId = accountManager.channelsOfEveryAccount.associateBy { it.id }
                val accountsById = accounts.associateBy { it.id }
                val favorites = stored.favorites.map { exportedFavoriteOf(it, byId, accountsById) }
                val lovedTracks = stored.lovedTracks
                // Read from the file, so not renamed by CustomPlaylistManager's read yet (t1vs).
                val playlists = CustomPlaylistManager.withoutLoginNames(stored.playlists)
                // Without AccountManager's own entries, which start with a NUL and are not group names. Group names
                // as [exportedGroupName]; the open groups are UI state, left out (63ba).
                fun groups(names: Collection<String>) = names.map { exportedGroupName(it, accounts) }
                val settings = stored.settings.let { saved ->
                    saved.copy(
                        enabledGroups = saved.enabledGroups?.filterNot { it.startsWith('\u0000') }?.let(::groups)?.toSet(),
                        favoriteGroupOrder = groups(saved.favoriteGroupOrder).distinct(),
                        sxmChannelGroups = saved.sxmChannelGroups?.let(::groups)?.toSet(),
                        // Q1 (beads_adagio-fgnl, as iOS #98): an old M3U ID that could not be moved is left out.
                        startupStreamID = saved.startupStreamID?.takeUnless(::isOldM3UId),
                        carResumeStation = saved.carResumeStation?.takeUnless { isOldM3UId(it.id) }
                            ?.let { it.copy(name = exportedChannelName(it.name)) },
                    )
                }

                val export = buildJsonObject {
                    put("exportDate", JsonPrimitive(DateTimeFormatter.ISO_INSTANT.format(Instant.now())))
                    put("appVersion", JsonPrimitive(BuildConfig.VERSION_NAME))
                    put("appBuild", JsonPrimitive(BuildConfig.VERSION_CODE))

                    put("accounts", buildJsonArray {
                        accounts.forEach { account ->
                            add(buildJsonObject {
                                put("id", JsonPrimitive(account.id))
                                put("name", JsonPrimitive(exportedAccountName(account)))
                                put("isEnabled", JsonPrimitive(account.isEnabled))
                                // No address, user name, password or token (63ba, parity-59e): nothing imports the
                                // export, and any host can hold a per-user token.
                                put("type", JsonPrimitive(when (account.type) {
                                    is AccountType.M3U -> "m3u"
                                    is AccountType.XtreamCodes -> "xtream"
                                    is AccountType.Subsonic -> "subsonic"
                                    is AccountType.Audiobookshelf -> "audiobookshelf"
                                }))
                            })
                        }
                    })

                    put("favorites", JsonArray(favorites))

                    // iOS's key names (savedSongs, savedAt); on screen they are loved songs. No artwork address (63ba).
                    put("savedSongs", buildJsonArray {
                        lovedTracks.forEach { song ->
                            add(buildJsonObject {
                                put("artist", JsonPrimitive(song.artist))
                                put("title", JsonPrimitive(song.title))
                                put("album", JsonPrimitive(song.album))
                                put("channelName", JsonPrimitive(exportedChannelName(song.channelName)))
                                put("savedAt", JsonPrimitive(song.lovedAt))
                            })
                        }
                    })
                    // Field by field, without stream and logo addresses (63ba): their hosts can hold a per-user token.
                    // CustomPlaylistManager.exportAsM3U stays raw on purpose: it is a working playlist the user
                    // chooses to share.
                    put("customPlaylists", buildJsonArray {
                        playlists.forEach { p ->
                            add(buildJsonObject {
                                put("id", JsonPrimitive(p.id))
                                put("name", JsonPrimitive(exportedChannelName(p.name)))
                                put("createdAt", JsonPrimitive(p.createdAt))
                                put("updatedAt", JsonPrimitive(p.updatedAt))
                                put("groups", buildJsonArray {
                                    p.groups.forEach { g ->
                                        add(buildJsonObject {
                                            put("id", JsonPrimitive(g.id))
                                            put("name", JsonPrimitive(exportedGroupName(g.name, accounts)))
                                            put("entries", buildJsonArray {
                                                g.entries.forEach { e -> add(buildJsonObject {
                                                    put("id", JsonPrimitive(e.id))
                                                    put("name", JsonPrimitive(exportedChannelName(UrlSanitizer.redact(e.name))))
                                                    put("sourceChannelID", JsonPrimitive(e.sourceChannelID?.takeUnless(::isOldM3UId)))
                                                }) }
                                            })
                                        })
                                    }
                                })
                            })
                        }
                    })

                    put("favoriteGroups", buildJsonArray {
                        settings.favoriteGroupOrder.forEach { add(JsonPrimitive(it)) }
                    })

                    put("enabledGroups", if (settings.enabledGroups != null) {
                        buildJsonArray {
                            settings.enabledGroups.forEach { add(JsonPrimitive(it)) }
                        }
                    } else {
                        JsonPrimitive("all")
                    })

                    put("settings", prettyJson.encodeToJsonElement(settings))
                }

                _exportJson.value = prettyJson.encodeToString(JsonObject.serializer(), export)
            } catch (e: StoredDataUnreadableException) {
                _exportError.value = e.message
            } catch (e: AccountStorageException) {
                // Unknown or unreadable accounts: fixed text for the user.
                _exportError.value = e.message
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Without the cause, which can quote an address.
                _exportError.value = "Your data could not be exported. Try again."
            } finally {
                _isExporting.value = false
            }
        }
    }

    fun deleteAllData() {
        viewModelScope.launch {
            _deleteError.value = null
            // The book first: it reads its last place now, before the queue is deleted, which then refuses it.
            // Left to the player's stop, that is read later on another thread (beads_adagio-wewf).
            books.stop()
            vlcPlayerWrapper.stop()
            // While the accounts are there; best-effort, the places are deleted either way (beads_adagio-awjr).
            try {
                books.sendQueuedPlaces(accountManager.accounts.value)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
            }
            // E6: also clear the Navidrome cache DB + downloaded files (delete-all path).
            val steps = listOf<suspend () -> Unit>(
                // Before the cache folder is emptied under it: Coil keeps its own list of what it has (beads_adagio-ycic).
                { withContext(Dispatchers.IO) { imageLoader.memoryCache?.clear(); imageLoader.diskCache?.clear() } },
                // Music, books and episodes (parity-t68.37), their work stopped before the account manager empties
                // their folders with what no row names.
                audiobookDownloads::deleteAll,
                downloadManager::deleteAll,
                accountManager::deleteAllData,
                musicLibraryRepository::clearLibraryCache,
                { withContext(Dispatchers.IO) { progressQueue.deleteAll() } },
                books::deletePlaces,
            )
            // Each one, also when another fails.
            val failed = steps.count { step ->
                try {
                    step()
                    false
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    true
                }
            }
            DebugLogger.clearLogs()
            if (failed == 0) {
                _dataDeleted.value = true
            } else {
                _deleteError.value = "Some of your data could not be deleted. Try again."
            }
        }
    }

    /**
     * Writes only what the user changed since the last call, on the settings as stored by then: the rest of
     * [_settings] can be older than what other parts of the app stored, or defaults when reading them failed.
     */
    private fun save() {
        val before = unchanged
        val old = diffJson.encodeToJsonElement(before).jsonObject
        val changes = diffJson.encodeToJsonElement(_settings.value).jsonObject.filter { (key, value) -> old[key] != value }
        unchanged = _settings.value
        viewModelScope.launch {
            try {
                persistenceService.updateSettings { stored ->
                    diffJson.decodeFromJsonElement(JsonObject(diffJson.encodeToJsonElement(stored).jsonObject + changes))
                }
                _settingsSaveError.value = null
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                unchanged = before // written with the next change or retry
                _settingsSaveError.value = "Could not save settings. The existing settings file was not changed."
            }
        }
    }

    companion object {
        /**
         * beads_adagio-fgnl, Q1: an M3U channel ID from before the login-free scheme, a UUID v3 of name and stream
         * address that hashes the login, once its account prefix is removed; with its `#n`. As iOS isOldM3UID.
         */
        internal fun isOldM3UId(saved: String): Boolean = oldM3UId.matches(saved.substringAfter(':'))

        private val oldM3UId = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-3[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}(#[0-9]+)?""")

        /**
         * An account's display name for the export (63ba, parity-59e): its type's default when it is empty or holds, ignoring
         * case, `://`, `@`, its user name or password, or a part of its address (host, path or query piece of 3+ characters),
         * or is shaped like a host ([hostShape], `example.tv`). Also the storage screen's account label (beads_adagio-0q85).
         * ponytail: a name that merely shares a 3+ letter word with the address gets the default too; safe side.
         */
        internal fun exportedAccountName(account: Account): String {
            val (addresses, logins, default) = when (val type = account.type) {
                is AccountType.M3U -> Triple(listOfNotNull(type.url, type.epgUrl), emptyList(), "M3U")
                is AccountType.XtreamCodes -> Triple(listOf(type.host), listOf(type.username, type.password), "Xtream Codes")
                is AccountType.Subsonic -> Triple(listOf(type.host), listOf(type.username, type.password), "Navidrome")
                is AccountType.Audiobookshelf -> Triple(listOf(type.host), listOfNotNull(type.username), "Audiobookshelf")
            }
            val tokens = addresses.flatMap { it.split(addressSeparators) }.filter { it.length >= 3 } + logins.filter { it.isNotEmpty() }
            val pieces = listOf("://", "@") + tokens + tokens.map(CustomPlaylistManager::decoded)
            val name = account.name.trim()
            val holdsLogin = pieces.any { name.contains(it, ignoreCase = true) } || hostShape.matches(name)
            return if (name.isEmpty() || holdsLogin) default else name
        }
    }
}

internal fun carResumeStationLabel(station: CarResumeStation?, channels: List<Channel>): String =
    if (station == null) "Choose\u2026" else channels.find { it.id == station.id }?.name ?: station.name

/** The picker's groups with the channels whose name has [query] in it. */
internal fun stationSearch(groups: List<ChannelGroup>, query: String): List<ChannelGroup> =
    if (query.isBlank()) groups
    else groups.map { group -> group.copy(channels = group.channels.filter { it.name.contains(query.trim(), ignoreCase = true) }) }
        .filter { it.channels.isNotEmpty() }

/** What the export calls a channel whose name is an address, as a share with no host is named (defaultStreamName). */
private const val SHARED_STREAM = "Shared Stream"
private const val SOURCE_SEPARATOR = " \u2014 "

/** A name shaped like a host, IPs included: `example.tv`, `10.0.0.5:8000` (63ba). */
private val hostShape = Regex("""^[a-z0-9-]+(\.[a-z0-9-]+)+(:\d+)?$""", RegexOption.IGNORE_CASE)

/** What splits an address into the pieces [SettingsViewModel]'s export looks for in an account's name. */
private val addressSeparators = Regex("[/?&=#:@;]")
