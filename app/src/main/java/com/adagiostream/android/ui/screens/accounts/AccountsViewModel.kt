package com.adagiostream.android.ui.screens.accounts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.service.account.AccountManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class AccountsViewModel @Inject constructor(
    private val accountManager: AccountManager,
) : ViewModel() {

    val accounts: StateFlow<List<Account>> = accountManager.accounts
    val accountsError: StateFlow<String?> = accountManager.accountsError
    val isLoading: StateFlow<Boolean> = accountManager.isLoading

    fun toggleAccountEnabled(accountId: String) {
        viewModelScope.launch {
            accountManager.toggleAccountEnabled(accountId)
        }
    }

    private val _pendingDelete = MutableStateFlow<Account?>(null)

    /** Account awaiting delete confirmation (beads_adagio-295); non-null shows the dialog. */
    val pendingDelete: StateFlow<Account?> = _pendingDelete.asStateFlow()

    fun requestDelete(account: Account) {
        _pendingDelete.value = account
    }

    fun cancelDelete() {
        _pendingDelete.value = null
    }

    fun confirmDelete() {
        val account = _pendingDelete.value ?: return
        _pendingDelete.value = null
        viewModelScope.launch {
            accountManager.deleteAccount(account.id)
        }
    }

    fun reload() {
        viewModelScope.launch {
            accountManager.loadAllChannels()
        }
    }
}
