package com.adagiostream.android.ui.screens.podcasts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.network.loadErrorMessage
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AbsLibrary
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiException
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import com.adagiostream.android.ui.screens.audiobooks.ActiveAbsAccount
import com.adagiostream.android.ui.screens.audiobooks.userMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * ViewModel for the Podcasts entry screen (beads_adagio-59p.2.1).
 *
 * Loads the server's libraries, keeps only podcast libraries (mediaType ==
 * "podcast"), and encodes the picker-vs-direct decision in [LibrariesState]
 * — same 0/1/N pattern as [com.adagiostream.android.ui.screens.audiobooks
 * .AudiobooksViewModel]:
 *
 *  - 0 podcast libraries → [LibrariesState.Empty]
 *  - 1 podcast library   → [LibrariesState.Single] — skip the picker
 *  - N podcast libraries → [LibrariesState.Picker]
 */
@HiltViewModel
class PodcastsViewModel @Inject constructor(
    accountRepository: AccountRepository,
    apiProvider: AudiobookshelfApiProvider,
) : ViewModel() {

    /** Picker-vs-direct-list decision states. */
    sealed class LibrariesState {
        data object Idle : LibrariesState()
        data object Loading : LibrariesState()
        data class Error(val message: String) : LibrariesState()

        /** The server has no podcast libraries (book-only servers included). */
        data object Empty : LibrariesState()

        /** Exactly one podcast library — skip the picker, show its shows. */
        data class Single(val library: AbsLibrary) : LibrariesState()

        /** Multiple podcast libraries — show the picker. */
        data class Picker(val libraries: List<AbsLibrary>) : LibrariesState()
    }

    private val active = ActiveAbsAccount(viewModelScope, accountRepository, apiProvider) {
        // Spinner, then the new account's libraries (beads_adagio-et6b).
        _librariesState.value = LibrariesState.Idle
        loadLibraries()
    }

    /** The active API, or null when no Audiobookshelf account is configured. */
    val api: StateFlow<AudiobookshelfApi?> = active.api

    private val _librariesState = MutableStateFlow<LibrariesState>(LibrariesState.Idle)
    val librariesState: StateFlow<LibrariesState> = _librariesState.asStateFlow()

    /**
     * Loads libraries and resolves the 0/1/N decision. No-ops without an API
     * (screen shows the no-account state) or while a load is in flight.
     */
    fun loadLibraries() {
        val api = active.api.value ?: return
        if (_librariesState.value is LibrariesState.Loading) return

        active.launch {
            _librariesState.value = LibrariesState.Loading
            try {
                val podcasts = api.getLibraries().filter { it.isPodcast }
                _librariesState.value = when {
                    podcasts.isEmpty() -> LibrariesState.Empty
                    podcasts.size == 1 -> LibrariesState.Single(podcasts.single())
                    else -> LibrariesState.Picker(podcasts)
                }
            } catch (e: CancellationException) {
                throw e // an account switch: the new account's load owns the state now
            } catch (e: AudiobookshelfApiException) {
                _librariesState.value = LibrariesState.Error(e.userMessage)
            } catch (e: Exception) {
                _librariesState.value = LibrariesState.Error(loadErrorMessage(e))
            }
        }
    }

    /** Resets to [LibrariesState.Idle] and reloads. */
    fun retry() {
        _librariesState.value = LibrariesState.Idle
        loadLibraries()
    }
}
