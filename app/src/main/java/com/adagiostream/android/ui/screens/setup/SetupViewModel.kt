package com.adagiostream.android.ui.screens.setup

import com.adagiostream.android.model.nameOrder
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.adagiostream.android.model.Account
import com.adagiostream.android.model.AccountType
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.persistence.PersistenceService
import com.adagiostream.android.util.DebugLogger
import com.adagiostream.android.util.UrlSanitizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

enum class SetupStep {
    WELCOME,
    CONNECTION_TYPE,
    ACCOUNT_DETAILS,
    GROUP_SELECTION,
}

data class SetupGroupItem(
    val name: String,
    val isEnabled: Boolean,
    val channelCount: Int,
)

@HiltViewModel
class SetupViewModel @Inject constructor(
    private val persistenceService: PersistenceService,
    private val accountManager: AccountManager,
) : ViewModel() {

    val hasExistingAccounts: Boolean
        get() = accountManager.accounts.value.isNotEmpty()

    val existingAccountCount: Int
        get() = accountManager.accounts.value.size

    private val _currentStep = MutableStateFlow(SetupStep.WELCOME)
    val currentStep: StateFlow<SetupStep> = _currentStep.asStateFlow()

    private val _isXtream = MutableStateFlow(false)
    val isXtream: StateFlow<Boolean> = _isXtream.asStateFlow()

    private val _name = MutableStateFlow("")
    val name: StateFlow<String> = _name.asStateFlow()

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username.asStateFlow()

    private val _password = MutableStateFlow("")
    val password: StateFlow<String> = _password.asStateFlow()

    private val _epgUrl = MutableStateFlow("")
    val epgUrl: StateFlow<String> = _epgUrl.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _canCancelSave = MutableStateFlow(false)
    /** True only while the pre-save check runs; once it passed, the save always finishes. */
    val canCancelSave: StateFlow<Boolean> = _canCancelSave.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _setupComplete = MutableStateFlow(false)
    val setupComplete: StateFlow<Boolean> = _setupComplete.asStateFlow()

    private val _addedGroupCount = MutableStateFlow(0)
    val addedGroupCount: StateFlow<Int> = _addedGroupCount.asStateFlow()

    init {
        // Not a first run: the user has accounts, they just can't be read. Live says so.
        viewModelScope.launch {
            if (accountManager.storedAccountsUnreadable()) _setupComplete.value = true
        }
    }

    /** As in Group Management: null greys out Enable All, empty greys out Disable All (iOS). */
    val enabledGroupNames: StateFlow<Set<String>?> = accountManager.enabledGroupNames

    val groupItems: StateFlow<List<SetupGroupItem>> = combine(
        accountManager.allGroupNames,
        accountManager.channels,
        accountManager.groups,
    ) { allGroups, channels, _ ->
        val channelCounts = channels.groupBy { it.group }.mapValues { it.value.size }
        allGroups.map { name ->
            SetupGroupItem(
                name = name,
                isEnabled = accountManager.isGroupEnabled(name),
                channelCount = channelCounts[name] ?: 0,
            )
        }.sortedWith(compareBy(nameOrder()) { it.name }) // as iOS WelcomeSetupView
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun setIsXtream(value: Boolean) { _isXtream.value = value }
    fun setName(value: String) { _name.value = value }
    fun setUrl(value: String) { _url.value = value }
    fun setUsername(value: String) { _username.value = value }
    fun setPassword(value: String) { _password.value = value }
    fun setEpgUrl(value: String) { _epgUrl.value = value }

    fun selectConnectionTypeAndAdvance(isXtream: Boolean) {
        _isXtream.value = isXtream
        _currentStep.value = SetupStep.ACCOUNT_DETAILS
    }

    /** The welcome step's button, "Add New Account" once there is one: the next save adds. */
    fun goToConnectionType() {
        addedAccountId = null
        _currentStep.value = SetupStep.CONNECTION_TYPE
    }

    fun goToAccountDetails() {
        _currentStep.value = SetupStep.ACCOUNT_DETAILS
    }

    fun goBack() {
        cancelSave()
        _currentStep.value = when (_currentStep.value) {
            SetupStep.WELCOME -> SetupStep.WELCOME
            SetupStep.CONNECTION_TYPE -> SetupStep.WELCOME
            SetupStep.ACCOUNT_DETAILS -> SetupStep.CONNECTION_TYPE
            SetupStep.GROUP_SELECTION -> SetupStep.ACCOUNT_DETAILS
        }
    }

    fun isFormValid(): Boolean {
        if (_name.value.isBlank()) return false
        return if (_isXtream.value) {
            _url.value.isNotBlank() && _username.value.isNotBlank() && _password.value.isNotBlank()
        } else {
            _url.value.isNotBlank()
        }
    }

    fun skip() {
        viewModelScope.launch {
            completeSetup()
        }
    }

    private var saveJob: kotlinx.coroutines.Job? = null

    /** The account this setup already added; saving again after Back updates it. */
    private var addedAccountId: String? = null

    /** Cancels the pre-save check; nothing is saved and the typed values stay. */
    fun cancelSave() {
        if (_canCancelSave.value) saveJob?.cancel()
    }

    fun saveAccount() {
        if (_isSaving.value) return
        if (!isFormValid()) {
            _errorMessage.value = "Please fill in all required fields"
            return
        }

        _isSaving.value = true
        _errorMessage.value = null

        saveJob = viewModelScope.launch {
            try {
                val type = if (_isXtream.value) {
                    AccountType.XtreamCodes(
                        host = _url.value.trim(),
                        username = _username.value.trim(),
                        password = _password.value.trim(),
                    )
                } else {
                    AccountType.M3U(
                        url = _url.value.trim(),
                        epgUrl = _epgUrl.value.trim().ifBlank { null },
                    )
                }

                val name = _name.value.trim()
                val existing = accountManager.accounts.value.find { it.id == addedAccountId }
                val account = existing?.copy(name = name, type = type)
                    ?: Account(id = UUID.randomUUID().toString(), name = name, type = type)

                // Load the channels and reject an empty list before saving (iOS parity).
                _canCancelSave.value = true
                accountManager.validateAccount(account)
                // Last chance: a cancel that arrived as the check passed still saves nothing.
                ensureActive()
                _canCancelSave.value = false

                withContext(NonCancellable) {
                    val groupCount = if (existing == null) {
                        addedAccountId = account.id
                        accountManager.addAccount(account, enableAllGroups = true).newGroupCount
                    } else {
                        accountManager.updateAccount(account)
                        // Another playlist starts with every group on, like the first save; another guide does not.
                        if (type.withoutGuide() != existing.type.withoutGuide()) accountManager.setAllGroupsEnabled(true)
                        accountManager.channels.value.filter { it.accountId == account.id }.distinctBy { it.group }.size
                    }
                    _addedGroupCount.value = groupCount

                    if (groupCount > 0) {
                        // Give the combine a moment to process the new data
                        withTimeoutOrNull(3000) {
                            groupItems.first { it.isNotEmpty() }
                        }
                        _currentStep.value = SetupStep.GROUP_SELECTION
                    } else {
                        // No groups found, skip to finish
                        completeSetup()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (e: Exception) {
                _errorMessage.value = UrlSanitizer.redact(e.message ?: "Failed to save account")
            } finally {
                _canCancelSave.value = false
                _isSaving.value = false
            }
        }
    }

    fun toggleGroupEnabled(groupName: String) {
        viewModelScope.launch {
            accountManager.toggleGroupEnabled(groupName)
        }
    }

    fun setAllGroupsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            accountManager.setAllGroupsEnabled(enabled)
        }
    }

    fun finishSetup() {
        viewModelScope.launch {
            completeSetup()
        }
    }

    private suspend fun completeSetup() {
        try {
            persistenceService.updateSettings { it.copy(setupCompleted = true) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Go on all the same, or there would be no way out of setup. It shows again at the next launch.
            DebugLogger.log("Setup completion could not be saved", DebugLogger.Category.GENERAL)
        }
        _setupComplete.value = true
    }
}

private fun AccountType.withoutGuide() = if (this is AccountType.M3U) copy(epgUrl = null) else this
