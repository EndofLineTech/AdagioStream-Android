package com.adagiostream.android.ui.screens.audiobooks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AbsLibraryItem
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ViewModel for one library's book list + the Continue Listening shelf
 * (beads_adagio-59p.1.4).
 *
 * Books come from `GET /api/libraries/{id}/items` sorted server-side by
 * title. The shelf comes from `GET /api/me/items-in-progress`, filtered by
 * [continueListeningBooks] (books only, started, not finished) — best-effort
 * like the iOS port: a shelf failure leaves it empty and never blocks the
 * book list.
 */
@HiltViewModel
class AudiobookListViewModel @Inject constructor(
    accountRepository: AccountRepository,
    apiProvider: AudiobookshelfApiProvider,
    private val playback: AudiobookPlaybackCoordinator,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {

    /** The library whose books this screen shows: the nav arg, or the new account's after a switch. */
    var libraryId: String = savedStateHandle["libraryId"] ?: ""
        private set

    /** Set by an account switch: the next load checks [libraryId] is the new account's. */
    private var checkLibrary = false

    private val active = ActiveAbsAccount(viewModelScope, accountRepository, apiProvider) {
        // Spinner, no old rows to tap, then the new account's books (beads_adagio-et6b).
        _books.value = emptyList()
        _continueListening.value = emptyList()
        _booksState.value = AbsLoadState.Idle
        checkLibrary = true
        load()
    }
    val api: StateFlow<AudiobookshelfApi?> = active.api

    private val _books = MutableStateFlow<List<AbsLibraryItem>>(emptyList())
    val books: StateFlow<List<AbsLibraryItem>> = _books.asStateFlow()

    private val _booksState = MutableStateFlow<AbsLoadState>(AbsLoadState.Idle)
    val booksState: StateFlow<AbsLoadState> = _booksState.asStateFlow()

    private val _continueListening = MutableStateFlow<List<AbsLibraryItem>>(emptyList())

    /** Started-and-unfinished books, server order (most recent first). */
    val continueListening: StateFlow<List<AbsLibraryItem>> = _continueListening.asStateFlow()

    /** Loads the book list and (best-effort) the Continue Listening shelf. */
    fun load() {
        val api = active.api.value ?: return
        if (_booksState.value is AbsLoadState.Loading) return

        active.launch {
            _booksState.value = AbsLoadState.Loading
            playback.sendAllQueuedPlaces() // first, so the list and the shelf show them sent (beads_adagio-xgsk)
            // The shelf is intentionally SERVER-WIDE (items-in-progress spans all
            // libraries), matching iOS's merged-library Continue Listening shelf.
            launch {
                _continueListening.value = try {
                    continueListeningBooks(api.getItemsInProgress())
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList() // Best-effort: shelf failure never blocks the list.
                }
            }
            try {
                if (checkLibrary) {
                    // The old account's library may not be on this server: keep it if it is, else its first book library.
                    val books = api.getLibraries().filter { it.isBook }
                    val library = books.firstOrNull { it.id == libraryId } ?: books.firstOrNull()
                    if (library == null) {
                        _books.value = emptyList()
                        _booksState.value = AbsLoadState.Empty
                        return@launch
                    }
                    libraryId = library.id
                    checkLibrary = false
                }
                val items = api.getLibraryItems(libraryId)
                _books.value = items
                _booksState.value = if (items.isEmpty()) AbsLoadState.Empty else AbsLoadState.Loaded
            } catch (e: CancellationException) {
                throw e // an account switch: the new account's load owns the state now
            } catch (e: AudiobookshelfApiException) {
                _booksState.value = AbsLoadState.Error(e.userMessage)
            } catch (e: Exception) {
                _booksState.value = AbsLoadState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets to [AbsLoadState.Idle] and reloads. */
    fun retry() {
        _booksState.value = AbsLoadState.Idle
        load()
    }
}
