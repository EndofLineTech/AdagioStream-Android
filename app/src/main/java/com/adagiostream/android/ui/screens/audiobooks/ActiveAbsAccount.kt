package com.adagiostream.android.ui.screens.audiobooks

import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountRepository
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApi
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfApiProvider
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The active Audiobookshelf account for a browse view model (beads_adagio-et6b, parity-lm8): keeps [api] and
 * [account] current, and runs [onSwitch] when the active account changes to a different one — after the old
 * account's loads, started through [launch], are cancelled so none of them lands on the new account's screen.
 * Same account (a token refresh, an edit) is not a switch. From no account the screens' first load runs as before.
 * The item already playing is the player's, not this, and keeps playing.
 */
internal class ActiveAbsAccount(
    private val scope: CoroutineScope,
    accountRepository: AccountRepository,
    apiProvider: AudiobookshelfApiProvider,
    private val onSwitch: () -> Unit,
) {
    private val _api = MutableStateFlow<AudiobookshelfApi?>(null)

    /** The active API, or null when no Audiobookshelf account is configured. */
    val api: StateFlow<AudiobookshelfApi?> = _api.asStateFlow()

    /** The account behind [api]. */
    var account: Account? = null
        private set

    private var work: CompletableJob = SupervisorJob(scope.coroutineContext[Job])

    init {
        scope.launch {
            accountRepository.accounts.collect { accounts ->
                val previousId = account?.id
                account = accounts.firstOrNull { it.isEnabled && it.type is AccountType.Audiobookshelf }
                _api.value = apiProvider.apiFrom(accounts)
                if (previousId != null && previousId != account?.id) {
                    work.cancel()
                    work = SupervisorJob(scope.coroutineContext[Job])
                    onSwitch()
                }
            }
        }
    }

    /** Launches account-bound work: cancelled when the account switches. */
    fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(work, block = block)
}
