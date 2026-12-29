package com.adagiostream.android.ui.screens.audiobooks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.service.download.AudiobookDownloadActions
import com.adagiostream.android.service.library.db.AudiobookDownloadEntity
import com.adagiostream.android.service.player.AudiobookPlaybackLauncher
import com.adagiostream.android.ui.screens.music.DownloadUiState
import com.adagiostream.android.ui.screens.music.toUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for one audiobook's detail screen (beads_adagio-59p.1.4).
 *
 * Loads the expanded item (`GET /api/items/{id}?expanded=1&include=progress`)
 * so the header shows fresh progress and the chapter count. The Resume/Play
 * button routes through [AudiobookPlaybackLauncher], bound to the playback
 * engine's AudiobookPlaybackCoordinator.playAudiobook (59p.1.5).
 */
@HiltViewModel
class AudiobookDetailViewModel @Inject constructor(
    accountRepository: AccountRepository,
    private val apiProvider: AudiobookshelfApiProvider,
    private val playbackLauncher: AudiobookPlaybackLauncher,
    private val downloadActions: AudiobookDownloadActions,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /** The library item id (nav arg). */
    val itemId: String = savedStateHandle["itemId"] ?: ""

    /**
     * Download-button state, live from the offline manifest row (59p.1.6): the ABS account's own row only
     * (beads_adagio-aqd3), another account's copy is not this one's to play or delete.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val downloadState: StateFlow<DownloadUiState> =
        accountRepository.accounts
            .map { accounts -> accounts.firstOrNull { it.isEnabled && it.type is AccountType.Audiobookshelf }?.id }
            .distinctUntilChanged()
            // This row only, not the whole table on every write (beads_adagio-grgw).
            .flatMapLatest { accountId -> accountId?.let { downloadActions.observeBook(it, itemId) } ?: flowOf(null) }
            .map { it.toDownloadUiState() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DownloadUiState.NOT_DOWNLOADED)

    private val _api = MutableStateFlow<AudiobookshelfApi?>(null)
    val api: StateFlow<AudiobookshelfApi?> = _api.asStateFlow()

    private val _item = MutableStateFlow<AbsLibraryItem?>(null)
    val item: StateFlow<AbsLibraryItem?> = _item.asStateFlow()

    private val _itemState = MutableStateFlow<AbsLoadState>(AbsLoadState.Idle)
    val itemState: StateFlow<AbsLoadState> = _itemState.asStateFlow()

    /** The account behind [api] — the launcher plays through it. */
    private var absAccount: Account? = null

    init {
        viewModelScope.launch {
            accountRepository.accounts.collect { accounts ->
                absAccount = accounts.firstOrNull {
                    it.isEnabled && it.type is AccountType.Audiobookshelf
                }
                _api.value = apiProvider.apiFrom(accounts)
            }
        }
    }

    /** Loads the expanded item with fresh progress. */
    fun load() {
        val api = _api.value ?: return
        if (_itemState.value is AbsLoadState.Loading) return

        viewModelScope.launch {
            _itemState.value = AbsLoadState.Loading
            try {
                _item.value = api.getItem(itemId)
                _itemState.value = AbsLoadState.Loaded
            } catch (e: AudiobookshelfApiException) {
                _itemState.value = AbsLoadState.Error(e.userMessage)
            } catch (e: Exception) {
                _itemState.value = AbsLoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets to [AbsLoadState.Idle] and reloads. */
    fun retry() {
        _itemState.value = AbsLoadState.Idle
        load()
    }

    /**
     * Resume/Play tap → starts playback via the coordinator (59p.1.5).
     * `resumeOverride = null`: the session's `/play` response carries the
     * server resume position. No-ops until the item and account are loaded.
     */
    fun play() {
        val account = absAccount ?: return
        val item = _item.value ?: return
        playbackLauncher.play(account, item.id, null, item.userMediaProgress) // outlives this screen (beads_adagio-5bmp)
    }

    /** Download tap → queues the book for offline (59p.1.6). No-ops without an account. */
    fun download() {
        val account = absAccount ?: return
        val metadata = _item.value?.media?.metadata
        viewModelScope.launch {
            downloadActions.download(account, itemId, metadata?.title, metadata?.displayAuthor)
        }
    }

    /** Deletes this account's offline copy (also cancels its in-flight download). No-ops without an account. */
    fun deleteDownload() {
        val account = absAccount ?: return
        viewModelScope.launch { downloadActions.delete(account.id, itemId) }
    }
}

/** Manifest row → download-button state; a missing row reads as not downloaded. */
internal fun AudiobookDownloadEntity?.toDownloadUiState(): DownloadUiState =
    this?.status?.toUiState() ?: DownloadUiState.NOT_DOWNLOADED
